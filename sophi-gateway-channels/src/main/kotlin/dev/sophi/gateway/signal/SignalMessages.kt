package dev.sophi.gateway.signal

import dev.sophi.gateway.channels.Attachment
import dev.sophi.gateway.channels.interactionCreate
import dev.sophi.gateway.channels.messageCreate
import dev.sophi.gateway.channels.obj
import dev.sophi.gateway.channels.plainText
import dev.sophi.gateway.channels.str
import dev.sophi.gateway.channels.voiceNotHeard
import dev.sophi.gateway.discord.DiscordAction
import dev.sophi.gateway.discord.OutgoingMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

const val SIGNAL_CLI_PORT = 7583

fun signalNotRunning(address: String) =
    "Can't reach signal-cli at $address. Start it with: signal-cli -a <your number> daemon --tcp $address"

/** "host:port" or "host"; null when the port isn't a number. */
fun signalAddress(raw: String): Pair<String, Int>? {
    val host = raw.substringBeforeLast(':').ifBlank { "127.0.0.1" }
    if (':' !in raw) return raw.trim() to SIGNAL_CLI_PORT
    return host.trim() to (raw.substringAfterLast(':').trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null)
}

sealed interface SignalIn {
    data class Event(val dispatch: DiscordAction.Dispatch) : SignalIn
    /** SoPhi answers this itself; the gateway never sees it. */
    data class Say(val recipient: String, val text: String) : SignalIn
}

private val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

/**
 * A signal-cli `receive` envelope as the Discord gateway reads it; null for groups, sync, receipts and anything with no text or attachment.
 * [openCard] is the sender's newest card still waiting (its timestamp and message): a typed answer to it is a click.
 */
fun signalInbound(envelope: JsonObject, openCard: (String) -> Pair<String, OutgoingMessage>?): SignalIn? {
    val data = envelope.obj("dataMessage") ?: return null
    if (data["groupInfo"] != null || data["groupV2"] != null) return null
    // Reactions, stickers, deletes and timer changes are dataMessages too; none is something to answer.
    if (listOf("reaction", "sticker", "remoteDelete").any { data[it] != null }) return null
    val source = envelope.str("sourceNumber") ?: envelope.str("sourceUuid") ?: envelope.str("source") ?: return null
    val text = data.str("message").orEmpty()
    val timestamp = (envelope["timestamp"] as? JsonPrimitive)?.longOrNull?.toString() ?: return null
    val file = (data["attachments"] as? JsonArray)?.firstOrNull() as? JsonObject
    val type = file?.str("contentType").orEmpty()
    val attachment = when {
        file == null -> null
        type.startsWith("audio/") -> return SignalIn.Say(source, voiceNotHeard("Signal"))
        type in IMAGE_TYPES -> Attachment("signal:$source|${file.str("id")}", type, (file["size"] as? JsonPrimitive)?.longOrNull ?: 0L)
        else -> Attachment("", "application/octet-stream", 0)
    }
    if (attachment == null && text.isBlank()) return null
    if (attachment == null) openCard(source)?.let { (ts, card) ->
        matchReply(text, card)?.let { return SignalIn.Event(interactionCreate(timestamp, "$source:$ts", source, card, it)) }
    }
    val name = envelope.str("sourceName") ?: source
    return SignalIn.Event(messageCreate(timestamp, source, source, name, text, attachment))
}

private fun choices(m: OutgoingMessage) = m.components.flatMap { it.components }
    .mapIndexed { i, b -> Triple("${'A' + i}", b.label.removePrefix("${'A' + i}  "), b.customId) }

/** Signal has no buttons: a card says which letter to reply. */
fun signalText(m: OutgoingMessage): String {
    val c = choices(m)
    val body = plainText(m.content)
    return if (c.isEmpty()) body else body + "\n\nReply with a letter: " + c.joinToString(" · ") { "${it.first}: ${it.second}" }
}

/** The button a reply of just its letter or its label stands for. */
fun matchReply(text: String, card: OutgoingMessage): String? {
    val t = text.trim()
    return choices(card).firstOrNull { t.equals(it.first, ignoreCase = true) || t.equals(it.second, ignoreCase = true) }?.third
}
