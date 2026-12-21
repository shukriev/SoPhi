package dev.sophi.schedule.notify

import dev.sophi.core.credentials.CredentialStore
import dev.sophi.core.tools.sanitizeTerminalText
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

const val ALERT_DISCORD_SECRET = "alert-discord-webhook"
const val ALERT_TELEGRAM_SECRET = "alert-telegram-token"
const val ALERT_DISCORD_ENV = "SOPHI_ALERT_DISCORD_WEBHOOK"
const val ALERT_TELEGRAM_ENV = "SOPHI_ALERT_TELEGRAM_TOKEN"

private const val DISCORD_MAX = 2000
private const val TELEGRAM_MAX = 4096

private val client: HttpClient by lazy {
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
}

/** POSTs [json] and returns the status code. Only the caller's wrapper keeps the URL (a secret) out of what it throws. */
fun postJson(url: String, json: String): Int {
    val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)).build()
    return client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode()
}

/** The Keychain first, then the env var; a store that throws counts as absent; blank is absent. */
fun alertSecret(name: String, envVar: String, store: CredentialStore?, getenv: (String) -> String? = System::getenv): () -> String? = {
    (runCatching { store?.get(name) }.getOrNull()?.takeIf { it.isNotBlank() }) ?: getenv(envVar)?.takeIf { it.isNotBlank() }
}

private val FENCE_ONE_LINE = Regex("""^\s*<tool_data\b[^>]*>(.*)</\s*tool_data\s*>\s*$""", RegexOption.IGNORE_CASE)
private val FENCE_OPEN = Regex("""^\s*<tool_data\b[^>]*>\s*$""")
private val FENCE_CLOSE = Regex("""^\s*</\s*tool_data\s*>\s*$""", RegexOption.IGNORE_CASE)

/** Title + body as plain text: untrusted text sanitized, tool_data fences turned into `> ` quoted lines, cut so its UTF-16 length is at most [max] (the unit Discord's and Telegram's limits are checked in), never splitting a surrogate pair. */
private fun message(task: ScheduledTask, run: RunRecord, max: Int): String {
    var inFence = false
    val text = NotificationText.forTaskRun(task, run).let { (t, b) -> "$t\n$b" }.lines().map { sanitizeTerminalText(it) }.mapNotNull { line ->
        when {
            FENCE_ONE_LINE.matches(line) -> "> " + FENCE_ONE_LINE.matchEntire(line)!!.groupValues[1].trim()
            FENCE_OPEN.matches(line) -> { inFence = true; null }
            FENCE_CLOSE.matches(line) -> { inFence = false; null }
            inFence -> "> $line"
            else -> line
        }
    }.joinToString("\n")
    if (text.length <= max) return text
    val cut = if (Character.isHighSurrogate(text[max - 1])) max - 1 else max
    return text.substring(0, cut)
}

/** Runs [send] so that nothing it throws or returns can carry the secret into a message. */
private fun deliver(channel: String, secret: String?, send: () -> Int) {
    if (secret == null) throw IllegalStateException("$channel not configured")
    val code = try { send() } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw e
    } catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e
    } catch (e: Exception) { throw IllegalStateException("$channel send failed: ${e::class.simpleName}") }
    if (code !in 200..299) throw IllegalStateException("$channel answered $code")
}

private fun obj(vararg p: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(mapOf(*p)).toString()

class DiscordWebhookNotifier(
    private val url: () -> String?,
    private val send: (url: String, json: String) -> Int = ::postJson
) : Notifier {
    override fun notify(task: ScheduledTask, run: RunRecord) {
        val u = url()
        deliver("discord", u) {
            // allowed_mentions.parse = [] : @everyone, @here and user mentions in the evidence notify no one
            send(u!!, obj("content" to JsonPrimitive(message(task, run, DISCORD_MAX)), "allowed_mentions" to JsonObject(mapOf("parse" to JsonArray(emptyList())))))
        }
    }
    override fun toString() = "DiscordWebhookNotifier"
}

class TelegramNotifier(
    private val token: () -> String?,
    private val chatId: String,
    private val send: (url: String, json: String) -> Int = ::postJson
) : Notifier {
    override fun notify(task: ScheduledTask, run: RunRecord) {
        val t = token()
        // no parse_mode: plain text, so markup in the evidence can't break the request
        deliver("telegram", t) {
            send("https://api.telegram.org/bot$t/sendMessage", obj("chat_id" to JsonPrimitive(chatId), "text" to JsonPrimitive(message(task, run, TELEGRAM_MAX))))
        }
    }
    override fun toString() = "TelegramNotifier"
}
