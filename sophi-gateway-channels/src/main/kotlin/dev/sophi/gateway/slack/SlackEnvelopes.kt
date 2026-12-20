package dev.sophi.gateway.slack

import dev.sophi.gateway.channels.Attachment
import dev.sophi.gateway.channels.interactionCreate
import dev.sophi.gateway.channels.messageCreate
import dev.sophi.gateway.channels.obj
import dev.sophi.gateway.channels.str
import dev.sophi.gateway.channels.voiceNotHeard
import dev.sophi.gateway.discord.ActionRow
import dev.sophi.gateway.discord.Button
import dev.sophi.gateway.discord.DiscordAction
import dev.sophi.gateway.discord.OutgoingMessage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The app-level token opens the socket; the bot token sends and reads. */
data class SlackTokens(val app: String, val bot: String)

/** Both tokens kept as one secret, separated by whitespace, in either order. */
fun slackTokens(raw: String?): SlackTokens? {
    val parts = raw?.split(Regex("\\s+")).orEmpty()
    return SlackTokens(parts.firstOrNull { it.startsWith("xapp-") } ?: return null, parts.firstOrNull { it.startsWith("xoxb-") } ?: return null)
}

sealed interface SlackIn {
    data class Event(val dispatch: DiscordAction.Dispatch) : SlackIn
    /** SoPhi answers this itself; the gateway never sees it. */
    data class Say(val channelId: String, val text: String) : SlackIn
}

private val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

/** A Socket Mode envelope as the Discord gateway reads it; null for anything but a person's DM or a click in one. */
fun slackInbound(envelope: JsonObject, botUserId: String?): SlackIn? {
    val payload = envelope.obj("payload") ?: return null
    return when (envelope.str("type")) {
        "events_api" -> {
            val e = payload.obj("event") ?: return null
            if (e.str("type") != "message" || e.str("channel_type") != "im" || e["bot_id"] != null) return null
            if (e.str("subtype").let { it != null && it != "file_share" }) return null
            val user = e.str("user")?.takeIf { it != botUserId } ?: return null
            val channel = e.str("channel") ?: return null
            val file = (e["files"] as? JsonArray)?.firstOrNull() as? JsonObject
            val mime = file?.str("mimetype").orEmpty()
            val attachment = when {
                file == null -> null
                mime.startsWith("audio/") || mime.startsWith("video/") || file.str("subtype")?.startsWith("slack_") == true ->
                    return SlackIn.Say(channel, voiceNotHeard("Slack"))
                mime in IMAGE_TYPES -> Attachment(file.str("url_private_download").orEmpty(), mime, (file["size"] as? JsonPrimitive)?.longOrNull ?: 0L)
                else -> Attachment("", "application/octet-stream", 0)
            }
            // ts is only unique within a channel, and the gateway names inbox files after the id.
            SlackIn.Event(messageCreate("$channel-${e.str("ts") ?: return null}", channel, user, user, e.str("text").orEmpty(), attachment))
        }
        "interactive" -> {
            if (payload.str("type") != "block_actions") return null
            val container = payload.obj("container") ?: return null
            val channel = container.str("channel_id")?.takeIf { it.startsWith("D") } ?: return null
            val action = (payload["actions"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
            val message = payload.obj("message")
            val card = OutgoingMessage(unescape(message?.str("text").orEmpty()), buttonRows(message))
            SlackIn.Event(interactionCreate(envelope.str("envelope_id").orEmpty(), "$channel|${container.str("message_ts")}",
                payload.obj("user")?.str("id") ?: return null, card, action.str("action_id") ?: return null))
        }
        else -> null
    }
}

private fun buttonRows(message: JsonObject?): List<ActionRow> =
    (message?.get("blocks") as? JsonArray).orEmpty().filterIsInstance<JsonObject>().filter { it.str("type") == "actions" }.map { block ->
        ActionRow((block["elements"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map {
            Button(2, it.obj("text")?.str("text").orEmpty(), it.str("action_id").orEmpty())
        })
    }

/** Slack's mrkdwn: its three escapes, and Markdown's **bold** as *bold*. */
fun mrkdwn(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("**", "*")

private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

/** chat.postMessage / chat.update body. `blocks` is always there, so an update without buttons removes them. */
fun slackMessage(channel: String, m: OutgoingMessage) = buildJsonObject {
    put("channel", channel)
    put("text", mrkdwn(m.content))
    putJsonArray("blocks") {
        if (m.components.isNotEmpty()) {
            add(buildJsonObject { put("type", "section"); putJsonObject("text") { put("type", "mrkdwn"); put("text", mrkdwn(m.content)) } })
            m.components.forEach { row ->
                add(buildJsonObject {
                    put("type", "actions")
                    put("elements", buildJsonArray {
                        row.components.forEach { b ->
                            add(buildJsonObject {
                                put("type", "button")
                                putJsonObject("text") { put("type", "plain_text"); put("text", b.label.take(75)) }
                                put("action_id", b.customId)
                                when (b.style) { 3 -> put("style", "primary"); 4 -> put("style", "danger") }
                            })
                        }
                    })
                })
            }
        }
    }
}
