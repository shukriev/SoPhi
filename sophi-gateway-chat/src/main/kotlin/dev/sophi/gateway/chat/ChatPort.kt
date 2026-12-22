package dev.sophi.gateway.chat

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

sealed interface ChatStatus {
    /** [reason] is set when the service refused SoPhi (a bad token); null when simply not started. */
    data class Offline(val reason: String?) : ChatStatus
    data object Connecting : ChatStatus
    /** [applicationId] is the service's id for the bot (Discord's invite link needs it). */
    data class Connected(val botName: String, val applicationId: String) : ChatStatus
}

/**
 * What the gateway reads from a service: [type] "MESSAGE_CREATE" or "INTERACTION_CREATE" (others are ignored),
 * [data] in Discord's field names, the shape every adapter writes.
 */
data class ChatEvent(val type: String, val data: JsonObject)

/** One chat service under [ChatGateway] (Discord, Telegram, Slack, Signal), so tests can stand in for it. */
interface ChatPort {
    /** Lowercase name, the prefix of the gateway ids it hands the host ("discord:<user id>"). */
    val service: String
    val status: StateFlow<ChatStatus>
    val events: SharedFlow<ChatEvent>
    fun start()
    fun stop()
    suspend fun openDm(userId: String): String
    /** The new message's id. */
    suspend fun send(channelId: String, message: OutgoingMessage): String
    suspend fun edit(channelId: String, messageId: String, message: OutgoingMessage)
    /** Edits the clicked message in place; the service wants it within seconds. */
    suspend fun answerInteraction(id: String, token: String, message: OutgoingMessage)
    /** An attachment [url] from one of this service's events saved to [to], refusing anything not its own or past [maxBytes]. */
    suspend fun fetch(url: String, maxBytes: Long, to: Path): Result<Path>
}
