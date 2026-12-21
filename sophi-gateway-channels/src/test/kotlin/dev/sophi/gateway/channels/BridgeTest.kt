package dev.sophi.gateway.channels

import dev.sophi.gateway.GatewayIn
import dev.sophi.gateway.GatewayOut
import dev.sophi.gateway.chat.ActionRow
import dev.sophi.gateway.chat.Button
import dev.sophi.gateway.chat.ChatEvent
import dev.sophi.gateway.chat.ChatPort
import dev.sophi.gateway.chat.ChatStatus
import dev.sophi.gateway.chat.OutgoingMessage
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

private class BarePort : ChatPort {
    override val service = "bare"
    override val status = MutableStateFlow<ChatStatus>(ChatStatus.Offline(null))
    override val events = MutableSharedFlow<ChatEvent>(extraBufferCapacity = 64)
    val sent = CopyOnWriteArrayList<Pair<String, OutgoingMessage>>()
    val answers = CopyOnWriteArrayList<OutgoingMessage>()
    override fun start() { status.value = ChatStatus.Connected("bot", "1") }
    override fun stop() {}
    override suspend fun openDm(userId: String) = userId
    override suspend fun send(channelId: String, message: OutgoingMessage): String { sent += channelId to message; return "m${sent.size}" }
    override suspend fun edit(channelId: String, messageId: String, message: OutgoingMessage) {}
    override suspend fun answerInteraction(id: String, token: String, message: OutgoingMessage) { answers += message }
    override suspend fun fetch(url: String, maxBytes: Long, to: Path): Result<Path> = runCatching { Files.createDirectories(to.parent); Files.writeString(to, "x"); to }
}

class BridgeTest : FunSpec({
    test("a message and a click built here are what the chat gateway reads") {
        val rig = GatewayRig({ BarePort() })
        val port = rig.port as BarePort
        port.events.emit(messageCreate("1", "chat-9", "u9", "ana", "123456"))
        eventually { rig.state.pairing != null }
        rig.state.pairing!!.dmChannelId shouldBe "chat-9"

        port.events.emit(messageCreate("2", "chat-9", "u9", "ana", "hello"))
        eventually { rig.host.received.isNotEmpty() }
        (rig.host.received.single() as GatewayIn.Message).text shouldBe "hello"

        port.events.emit(messageCreate("3", "chat-9", "u9", "ana", "look", Attachment("p", "image/jpeg", 10)))
        eventually { rig.host.received.size == 2 }
        (rig.host.received[1] as GatewayIn.Message).photoPath shouldBe rig.dir.resolve("inbox/3.jpg").toString()

        rig.host.out.emit(GatewayOut.Permission("k1", "s1", "Chat", "Run ls", canAnswer = true, tainted = false, createdAtMs = System.currentTimeMillis()))
        eventually { port.sent.any { it.second.components.isNotEmpty() } }
        val card = OutgoingMessage("asks", listOf(ActionRow(listOf(Button(3, "Allow", "p:k1:allow")))))
        port.events.emit(interactionCreate("cb1", "tok", "u9", card, "p:k1:allow"))
        eventually { rig.host.received.size == 3 }
        (rig.host.received[2] as GatewayIn.AnswerPermission).allow shouldBe true
        eventually { port.answers.isNotEmpty() }
    }

    test("plain text drops Markdown bold") {
        plainText("**SoPhi asks** · Chat") shouldBe "SoPhi asks · Chat"
    }
})
