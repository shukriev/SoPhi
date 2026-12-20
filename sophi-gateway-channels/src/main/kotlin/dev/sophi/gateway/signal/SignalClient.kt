package dev.sophi.gateway.signal

import dev.sophi.gateway.channels.channelJson
import dev.sophi.gateway.channels.obj
import dev.sophi.gateway.channels.str
import dev.sophi.gateway.discord.DiscordAction
import dev.sophi.gateway.discord.DiscordPort
import dev.sophi.gateway.discord.DiscordStatus
import dev.sophi.gateway.discord.OutgoingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.Writer
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

private const val MAX_BACKOFF_MS = 60_000L

/**
 * Signal through signal-cli, which the user installs and runs themselves (`signal-cli -a <number> daemon --tcp`):
 * SoPhi only talks JSON-RPC to it over a local socket, never bundles or links it (it is GPL).
 * [addressProvider] gives "host:port" (null: not set up). Only direct messages reach the gateway.
 */
class SignalClient(
    private val addressProvider: () -> String?,
    private val scope: CoroutineScope,
) : DiscordPort {
    private val _status = MutableStateFlow<DiscordStatus>(DiscordStatus.Offline(null))
    override val status: StateFlow<DiscordStatus> = _status
    private val _events = MutableSharedFlow<DiscordAction.Dispatch>(extraBufferCapacity = 256)
    override val events: SharedFlow<DiscordAction.Dispatch> = _events
    private var job: Job? = null
    @Volatile private var writer: Writer? = null
    /** Closed by [stop]: the blocking read doesn't see a cancel. */
    @Volatile private var socket: Socket? = null
    private val ids = AtomicLong()
    private val calls = ConcurrentHashMap<Long, CompletableDeferred<JsonObject>>()
    /** recipient → cards still waiting for a typed letter, oldest first (timestamp, message). */
    private val openCards = ConcurrentHashMap<String, List<Pair<String, OutgoingMessage>>>()

    @Synchronized
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { run() }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
        runCatching { socket?.close() }
        _status.value = DiscordStatus.Offline(null)
    }

    private suspend fun run() {
        var backoff = 1_000L
        var everConnected = false
        while (coroutineContext.isActive) {
            val raw = addressProvider() ?: run { _status.value = DiscordStatus.Offline(null); return }
            val (host, port) = signalAddress(raw) ?: run { _status.value = DiscordStatus.Offline(signalNotRunning(raw)); return }
            _status.value = DiscordStatus.Connecting
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), 10_000)
            } catch (e: IOException) {
                socket.close()
                // First try: tell the user; after a drop, signal-cli may just be restarting.
                if (!everConnected) { _status.value = DiscordStatus.Offline(signalNotRunning("$host:$port")); return }
                delay(backoff); backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }
            everConnected = true
            backoff = 1_000L
            try {
                socket.use { s ->
                    this.socket = s
                    if (!coroutineContext.isActive) return
                    writer = s.getOutputStream().writer()
                    _status.value = DiscordStatus.Connected("signal-cli", "$host:$port")
                    s.getInputStream().bufferedReader().lineSequence().forEach { line -> onLine(line) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                writer = null
                calls.values.forEach { it.completeExceptionally(IOException("signal-cli went away")) }
                calls.clear()
            }
            _status.value = DiscordStatus.Connecting
            delay(backoff)
        }
    }

    private suspend fun onLine(line: String) {
        val msg = runCatching { channelJson.parseToJsonElement(line).jsonObject }.getOrNull() ?: return
        msg.str("id")?.toLongOrNull()?.let { calls.remove(it)?.complete(msg); return }
        if (msg.str("method") != "receive") return
        val envelope = msg.obj("params")?.obj("envelope") ?: return
        when (val i = signalInbound(envelope) { openCards[it]?.lastOrNull() }) {
            is SignalIn.Event -> _events.emit(i.dispatch)
            is SignalIn.Say -> scope.launch { runCatching { say(i.recipient, i.text) } }
            null -> Unit
        }
    }

    private suspend fun request(method: String, params: JsonObject): JsonElement {
        val id = ids.incrementAndGet()
        val answer = CompletableDeferred<JsonObject>()
        calls[id] = answer
        val line = buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) }.toString()
        withContext(Dispatchers.IO) {
            val w = writer ?: throw IOException("signal-cli isn't connected")
            synchronized(w) { w.write(line + "\n"); w.flush() }
        }
        val reply = try { withTimeout(60_000) { answer.await() } } finally { calls.remove(id) }
        reply.obj("error")?.let { throw IOException("signal-cli: ${it.str("message")}") }
        return reply["result"] ?: JsonObject(emptyMap())
    }

    private suspend fun say(recipient: String, text: String): String {
        val result = request("send", buildJsonObject {
            put("recipient", buildJsonArray { add(JsonPrimitive(recipient)) }); put("message", text)
        })
        return (result as? JsonObject)?.str("timestamp") ?: throw IOException("signal-cli sent no timestamp")
    }

    override suspend fun openDm(userId: String): String = userId

    override suspend fun send(channelId: String, message: OutgoingMessage): String =
        say(channelId, signalText(message)).also { ts ->
            if (message.components.isNotEmpty()) openCards.merge(channelId, listOf(ts to message)) { a, b -> a + b }
        }

    /**
     * Signal can't be relied on to edit across its apps, so the line the gateway adds to a card goes out as a
     * new message. A card still carrying its buttons is unchanged: nothing is sent, and it stays open.
     */
    override suspend fun edit(channelId: String, messageId: String, message: OutgoingMessage) {
        if (message.components.isNotEmpty()) return
        openCards.computeIfPresent(channelId) { _, cards -> cards.filter { it.first != messageId }.ifEmpty { null } }
        say(channelId, signalText(OutgoingMessage(message.content.substringAfterLast('\n'))))
    }

    /** [token] is "recipient:timestamp", as [signalInbound] wrote it. */
    override suspend fun answerInteraction(id: String, token: String, message: OutgoingMessage) =
        edit(token.substringBeforeLast(':'), token.substringAfterLast(':'), message)

    /** The gateway's download for this client: "signal:<sender>|<attachment id>", read from signal-cli. */
    suspend fun fetch(url: String, maxBytes: Long, to: Path): Result<Path> = runCatching {
        require(url.startsWith("signal:") && '|' in url) { "not a Signal attachment" }
        val (sender, id) = url.removePrefix("signal:").split('|', limit = 2)
        val data = (request("getAttachment", buildJsonObject { put("id", id); put("recipient", sender) }) as? JsonObject)?.str("data")
            ?: throw IOException("signal-cli has no such attachment")
        if (data.length / 4L * 3 > maxBytes + 3) throw IOException("too large")
        withContext(Dispatchers.IO) {
            to.parent?.let { Files.createDirectories(it) }
            Files.write(to, Base64.getDecoder().decode(data))
        }
        to
    }
}
