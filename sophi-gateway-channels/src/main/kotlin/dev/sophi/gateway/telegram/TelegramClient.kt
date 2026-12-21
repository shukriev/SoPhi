package dev.sophi.gateway.telegram

import dev.sophi.gateway.channels.channelJson
import dev.sophi.gateway.channels.fetchTo
import dev.sophi.gateway.channels.str
import dev.sophi.gateway.chat.ChatEvent
import dev.sophi.gateway.chat.ChatPort
import dev.sophi.gateway.chat.ChatStatus
import dev.sophi.gateway.chat.OutgoingMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import kotlin.coroutines.coroutineContext

const val TELEGRAM_BAD_TOKEN = "Telegram didn't accept this token."
const val TELEGRAM_CONFLICT = "Another program is reading this bot's messages (or it has a webhook). Stop it, then connect again."
private const val MAX_BACKOFF_MS = 60_000L

class TelegramError(val code: Int, message: String) : IOException(message)

/**
 * The user's own Telegram bot through the Bot API, by long polling: an outgoing connection only, no public URL.
 * Only private chats reach the gateway. [api] and [pollSeconds] are for tests.
 */
class TelegramClient(
    private val tokenProvider: () -> String?,
    private val scope: CoroutineScope,
    private val http: HttpClient = HttpClient.newHttpClient(),
    private val api: String = "https://api.telegram.org",
    private val pollSeconds: Int = 50,
) : ChatPort {
    override val service = "telegram"
    private val _status = MutableStateFlow<ChatStatus>(ChatStatus.Offline(null))
    override val status: StateFlow<ChatStatus> = _status
    private val _events = MutableSharedFlow<ChatEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<ChatEvent> = _events
    private val aliases = Aliases()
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
        _status.value = ChatStatus.Offline(null)
    }

    private suspend fun run() {
        var backoff = 1_000L
        var offset = 0L
        while (coroutineContext.isActive) {
            if (tokenProvider() == null) { _status.value = ChatStatus.Offline(null); return }
            try {
                if (_status.value !is ChatStatus.Connected) {
                    _status.value = ChatStatus.Connecting
                    val me = call("getMe", buildJsonObject { }).jsonObject
                    _status.value = ChatStatus.Connected(me.str("username").orEmpty(), me.str("id").orEmpty())
                }
                val updates = call("getUpdates", buildJsonObject {
                    put("offset", offset); put("timeout", pollSeconds)
                    put("allowed_updates", buildJsonArray { add(JsonPrimitive("message")); add(JsonPrimitive("callback_query")) })
                }, Duration.ofSeconds(pollSeconds + 20L)) as JsonArray
                for (u in updates.filterIsInstance<JsonObject>()) {
                    offset = maxOf(offset, ((u["update_id"] as? JsonPrimitive)?.longOrNull ?: 0L) + 1)
                    telegramDispatch(u, aliases)?.let { _events.emit(it) }
                }
                backoff = 1_000L
            } catch (e: CancellationException) {
                throw e
            } catch (e: TelegramError) {
                when (e.code) {
                    401, 404 -> { _status.value = ChatStatus.Offline(TELEGRAM_BAD_TOKEN); return }
                    409 -> { _status.value = ChatStatus.Offline(TELEGRAM_CONFLICT); return }
                }
                backoff = retry(backoff)
            } catch (e: Exception) {
                backoff = retry(backoff)
            }
        }
    }

    private suspend fun retry(backoff: Long): Long {
        _status.value = ChatStatus.Connecting
        delay(backoff)
        return (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
    }

    override suspend fun openDm(userId: String): String = userId   // a private chat's id is the user's

    override suspend fun send(channelId: String, message: OutgoingMessage): String =
        (call("sendMessage", telegramMessage(channelId, message, aliases)) as JsonObject).str("message_id")!!

    override suspend fun edit(channelId: String, messageId: String, message: OutgoingMessage) {
        val body = JsonObject(telegramMessage(channelId, message, aliases) + ("message_id" to JsonPrimitive(messageId.toLong())))
        try { call("editMessageText", body) } catch (e: TelegramError) { if ("not modified" !in e.message.orEmpty()) throw e }
    }

    /** [token] is "chatId:messageId", as [telegramDispatch] wrote it. */
    override suspend fun answerInteraction(id: String, token: String, message: OutgoingMessage) {
        runCatching { call("answerCallbackQuery", buildJsonObject { put("callback_query_id", id) }) }
        edit(token.substringBefore(':'), token.substringAfter(':'), message)
    }

    /** The gateway's download for this client: only "tg:<file id>" handles, from Telegram's own file host. */
    override suspend fun fetch(url: String, maxBytes: Long, to: Path): Result<Path> = runCatching {
        require(url.startsWith("tg:") && url != "tg:none") { "not a Telegram file" }
        val file = call("getFile", buildJsonObject { put("file_id", url.removePrefix("tg:")) }) as JsonObject
        if (((file["file_size"] as? JsonPrimitive)?.longOrNull ?: 0L) > maxBytes) throw IOException("too large")
        val path = file.str("file_path") ?: throw IOException("Telegram has no file for that")
        val request = HttpRequest.newBuilder(URI("$api/file/bot${token()}/$path")).timeout(Duration.ofSeconds(60)).GET().build()
        fetchTo(http, request, maxBytes, to).getOrThrow()
    }

    private fun token() = tokenProvider() ?: throw IOException("no Telegram token")

    private suspend fun call(method: String, body: JsonObject, timeout: Duration = Duration.ofSeconds(30)): JsonElement = withContext(Dispatchers.IO) {
        val request = HttpRequest.newBuilder(URI("$api/bot${token()}/$method"))
            .header("Content-Type", "application/json").timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build()
        // Async, so stopping mid-poll cancels the request instead of waiting out the long poll.
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        val reply = runCatching { channelJson.parseToJsonElement(response.body()).jsonObject }.getOrNull()
        if (reply == null || (reply["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            // Never the URL: it holds the token.
            throw TelegramError(response.statusCode(), reply?.str("description") ?: "Telegram answered ${response.statusCode()}")
        }
        reply["result"]!!
    }
}
