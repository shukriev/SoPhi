package dev.sophi.gateway.slack

import dev.sophi.gateway.channels.channelJson
import dev.sophi.gateway.channels.fetchTo
import dev.sophi.gateway.channels.obj
import dev.sophi.gateway.channels.str
import dev.sophi.gateway.discord.DiscordAction
import dev.sophi.gateway.discord.DiscordPort
import dev.sophi.gateway.discord.DiscordStatus
import dev.sophi.gateway.discord.OutgoingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletionStage
import kotlin.coroutines.coroutineContext

const val SLACK_BAD_TOKENS = "Slack didn't accept these tokens."
const val SLACK_NEEDS_BOTH = "Slack needs both tokens: the app-level token (xapp-…) and the bot token (xoxb-…)."
private val AUTH_ERRORS = setOf("invalid_auth", "not_authed", "account_inactive", "token_revoked", "token_expired", "not_allowed_token_type", "missing_scope")
private const val MAX_BACKOFF_MS = 60_000L

class SlackError(val error: String) : IOException("Slack said $error")

/**
 * The user's own Slack app through Socket Mode: SoPhi opens the socket, so there is no public URL.
 * Only DMs with the app reach the gateway. [api] and [filesBase] are for tests.
 */
class SlackClient(
    private val tokenProvider: () -> String?,
    private val scope: CoroutineScope,
    private val http: HttpClient = HttpClient.newHttpClient(),
    private val api: String = "https://slack.com/api",
    private val filesBase: String = "https://files.slack.com/",
) : DiscordPort {
    private val _status = MutableStateFlow<DiscordStatus>(DiscordStatus.Offline(null))
    override val status: StateFlow<DiscordStatus> = _status
    private val _events = MutableSharedFlow<DiscordAction.Dispatch>(extraBufferCapacity = 256)
    override val events: SharedFlow<DiscordAction.Dispatch> = _events
    private var job: Job? = null

    @Synchronized
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { run() }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
        _status.value = DiscordStatus.Offline(null)
    }

    private suspend fun run() {
        var backoff = 1_000L
        while (coroutineContext.isActive) {
            val raw = tokenProvider() ?: run { _status.value = DiscordStatus.Offline(null); return }
            val tokens = slackTokens(raw) ?: run { _status.value = DiscordStatus.Offline(SLACK_NEEDS_BOTH); return }
            _status.value = DiscordStatus.Connecting
            try {
                val me = web("auth.test", tokens.bot, buildJsonObject { })
                val url = web("apps.connections.open", tokens.app, buildJsonObject { }).str("url") ?: throw IOException("no socket url")
                if (connectOnce(url, me)) backoff = 1_000L
            } catch (e: CancellationException) {
                throw e
            } catch (e: SlackError) {
                if (e.error in AUTH_ERRORS) { _status.value = DiscordStatus.Offline(SLACK_BAD_TOKENS); return }
            } catch (_: Exception) {
            }
            _status.value = DiscordStatus.Connecting
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    /** One socket until Slack closes it or asks for a new one; true if it got as far as hello. */
    private suspend fun connectOnce(url: String, me: JsonObject): Boolean {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val listener = object : WebSocket.Listener {
            private val text = StringBuilder()
            override fun onText(ws: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                text.append(data)
                if (last) { incoming.trySend(text.toString()); text.setLength(0) }
                ws.request(1)
                return null
            }
            override fun onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? { incoming.close(); return null }
            override fun onError(ws: WebSocket, error: Throwable) { incoming.close() }
        }
        val ws = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(20)).buildAsync(URI(url), listener).await()
        var hello = false
        try {
            for (text in incoming) {
                val envelope = runCatching { channelJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: continue
                envelope.str("envelope_id")?.let { ws.sendText(buildJsonObject { put("envelope_id", it) }.toString(), true).await() }
                when (envelope.str("type")) {
                    "hello" -> { hello = true; _status.value = DiscordStatus.Connected(me.str("user").orEmpty(), me.str("team_id").orEmpty()) }
                    "disconnect" -> return hello
                    else -> when (val i = slackInbound(envelope, me.str("user_id"))) {
                        is SlackIn.Event -> _events.emit(i.dispatch)
                        is SlackIn.Say -> runCatching { send(i.channelId, OutgoingMessage(i.text)) }
                        null -> Unit
                    }
                }
            }
            return hello
        } finally {
            ws.abort()
        }
    }

    override suspend fun openDm(userId: String): String =
        web("conversations.open", bot(), buildJsonObject { put("users", userId) }).obj("channel")?.str("id") ?: throw IOException("no DM")

    override suspend fun send(channelId: String, message: OutgoingMessage): String =
        web("chat.postMessage", bot(), slackMessage(channelId, message)).str("ts") ?: throw IOException("Slack sent no ts")

    override suspend fun edit(channelId: String, messageId: String, message: OutgoingMessage) {
        web("chat.update", bot(), JsonObject(slackMessage(channelId, message) + ("ts" to JsonPrimitive(messageId))))
    }

    /** The envelope was acked on arrival; [token] is "channel|ts", as [slackInbound] wrote it. */
    override suspend fun answerInteraction(id: String, token: String, message: OutgoingMessage) =
        edit(token.substringBefore('|'), token.substringAfter('|'), message)

    /** The gateway's download for this client: only Slack's file host, with the bot token. */
    suspend fun fetch(url: String, maxBytes: Long, to: Path): Result<Path> = runCatching {
        require(url.startsWith(filesBase)) { "not a Slack file" }
        val request = HttpRequest.newBuilder(URI(url)).header("Authorization", "Bearer ${bot()}").timeout(Duration.ofSeconds(60)).GET().build()
        fetchTo(http, request, maxBytes, to).getOrThrow()
    }

    private fun bot() = slackTokens(tokenProvider())?.bot ?: throw IOException("no Slack bot token")

    private suspend fun web(method: String, token: String, body: JsonObject): JsonObject = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder(URI("$api/$method"))
            .header("Authorization", "Bearer $token").header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(30)).POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        val reply = runCatching { channelJson.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            ?: throw IOException("Slack answered ${response.statusCode()}")
        if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull != true) throw SlackError(reply.str("error") ?: "an error")
        reply
    }
}
