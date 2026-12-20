package dev.sophi.gateway.channels

import dev.sophi.gateway.discord.DiscordAction
import dev.sophi.gateway.discord.OutgoingMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

/**
 * Telegram, Slack and Signal are transports under [dev.sophi.gateway.discord.DiscordGateway]: each client is a
 * [dev.sophi.gateway.discord.DiscordPort] that turns its service's updates into the two events the gateway reads,
 * so pairing, the allow-list and the permission model are the very code Discord runs.
 */
internal val channelJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

private const val VOICE_FLAG = 1 shl 13

/** [url] is the client's own handle, resolved by its `fetch`. */
data class Attachment(val url: String, val contentType: String, val size: Long, val seconds: Double = 0.0, val voice: Boolean = false)

fun messageCreate(id: String, channelId: String, userId: String, userName: String, content: String, attachment: Attachment? = null) =
    DiscordAction.Dispatch("MESSAGE_CREATE", buildJsonObject {
        put("id", id)
        put("channel_id", channelId)
        put("content", content)
        putJsonObject("author") { put("id", userId); put("username", userName) }
        if (attachment?.voice == true) put("flags", VOICE_FLAG)
        put("attachments", buildJsonArray {
            if (attachment != null) add(buildJsonObject {
                put("url", attachment.url); put("content_type", attachment.contentType)
                put("size", attachment.size); put("duration_secs", attachment.seconds)
            })
        })
    })

/** A button click; [message] is the card as it stands, [token] whatever the client needs to edit it. */
fun interactionCreate(id: String, token: String, userId: String, message: OutgoingMessage, customId: String) =
    DiscordAction.Dispatch("INTERACTION_CREATE", buildJsonObject {
        put("type", 3)
        put("id", id)
        put("token", token)
        putJsonObject("user") { put("id", userId) }
        put("message", channelJson.encodeToJsonElement(OutgoingMessage.serializer(), message))
        putJsonObject("data") { put("custom_id", customId) }
    })

/** For services shown without a Markdown parse mode: nothing the model writes can break the message. */
fun plainText(s: String): String = s.replace("**", "")

fun voiceNotHeard(service: String) = "SoPhi can't hear voice clips from $service yet. Type it, please."

/** [request]'s body saved to [to], stopping past [maxBytes] (the partial file is removed). */
suspend fun fetchTo(http: HttpClient, request: HttpRequest, maxBytes: Long, to: Path): Result<Path> = withContext(Dispatchers.IO) {
    runCatching {
        val response = http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { body ->
            if (response.statusCode() != 200) throw IOException("download answered ${response.statusCode()}")
            to.parent?.let { Files.createDirectories(it) }
            Files.newOutputStream(to).use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = body.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("too large")
                    out.write(buf, 0, n)
                }
            }
        }
        to
    }.onFailure { Files.deleteIfExists(to) }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
