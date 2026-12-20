package dev.sophi.gateway.telegram

import dev.sophi.gateway.channels.Attachment
import dev.sophi.gateway.channels.interactionCreate
import dev.sophi.gateway.channels.messageCreate
import dev.sophi.gateway.channels.obj
import dev.sophi.gateway.channels.plainText
import dev.sophi.gateway.channels.str
import dev.sophi.gateway.discord.ActionRow
import dev.sophi.gateway.discord.Button
import dev.sophi.gateway.discord.DiscordAction
import dev.sophi.gateway.discord.OutgoingMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
/** Kinds of message SoPhi can't take; they get the gateway's "text, voice messages and photos" line. */
private val OTHER_CONTENT = listOf("sticker", "video", "video_note", "audio", "document", "animation", "location", "contact", "poll")

/** A Telegram update as the Discord gateway reads it; null for what SoPhi ignores (groups, bots, edits). */
fun telegramDispatch(update: JsonObject, aliases: Aliases = Aliases()): DiscordAction.Dispatch? {
    update.obj("callback_query")?.let { cb ->
        val message = cb.obj("message") ?: return null
        val chat = message.obj("chat") ?: return null
        if (chat.str("type") != "private") return null
        val chatId = chat.str("id") ?: return null
        val card = OutgoingMessage(message.str("text").orEmpty(), keyboardRows(message, aliases))
        return interactionCreate(cb.str("id") ?: return null, "$chatId:${message.str("message_id")}",
            cb.obj("from")?.str("id") ?: return null, card, aliases.resolve(cb.str("data") ?: return null))
    }
    val m = update.obj("message") ?: return null
    val chat = m.obj("chat") ?: return null
    val from = m.obj("from") ?: return null
    if (chat.str("type") != "private" || (from["is_bot"] as? JsonPrimitive)?.booleanOrNull == true) return null
    val name = from.str("username") ?: from.str("first_name").orEmpty()
    val text = m.str("text") ?: m.str("caption").orEmpty()
    val voice = m.obj("voice")
    val photo = (m["photo"] as? JsonArray)?.lastOrNull() as? JsonObject
    val document = m.obj("document")?.takeIf { it.str("mime_type") in IMAGE_TYPES }
    val attachment = when {
        voice != null -> Attachment("tg:${voice.str("file_id")}", "audio/ogg", voice.long("file_size"), voice.long("duration").toDouble(), voice = true)
        photo != null -> Attachment("tg:${photo.str("file_id")}", "image/jpeg", photo.long("file_size"))
        document != null -> Attachment("tg:${document.str("file_id")}", document.str("mime_type")!!, document.long("file_size"))
        OTHER_CONTENT.any { it in m } -> Attachment("tg:none", "application/octet-stream", 0)
        else -> null
    }
    val chatId = chat.str("id") ?: return null
    // message_id is only unique within a chat, and the gateway names inbox files after the id.
    return messageCreate("$chatId-${m.str("message_id") ?: return null}", chatId, from.str("id") ?: return null, name, text, attachment)
}

/** sendMessage / editMessageText's body: plain text (no parse mode) and the buttons as an inline keyboard. */
fun telegramMessage(chatId: String, m: OutgoingMessage, aliases: Aliases) = buildJsonObject {
    put("chat_id", chatId)
    put("text", plainText(m.content))
    if (m.components.isNotEmpty()) putJsonObject("reply_markup") {
        putJsonArray("inline_keyboard") {
            m.components.forEach { row ->
                add(buildJsonArray { row.components.forEach { b -> add(buildJsonObject { put("text", b.label); put("callback_data", aliases.short(b.customId)) }) } })
            }
        }
    }
}

private fun keyboardRows(message: JsonObject, aliases: Aliases): List<ActionRow> =
    ((message.obj("reply_markup")?.get("inline_keyboard")) as? JsonArray).orEmpty().mapNotNull { row ->
        (row as? JsonArray)?.filterIsInstance<JsonObject>()?.map { Button(2, it.str("text").orEmpty(), aliases.resolve(it.str("callback_data").orEmpty())) }
            ?.let(::ActionRow)
    }

private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

/** Telegram's callback_data holds at most 64 bytes: longer button ids go out as "~n" and are looked up on the click. */
class Aliases {
    private val ids = ConcurrentHashMap<String, String>()
    private val next = AtomicLong()
    // ponytail: aliases live in memory, so a long-keyed card clicked after a restart reads as unknown; persist if keys grow long.
    fun short(id: String): String = if (id.toByteArray().size <= 64) id else "~${next.incrementAndGet()}".also { ids[it] = id }
    fun resolve(data: String): String = ids[data] ?: data
}
