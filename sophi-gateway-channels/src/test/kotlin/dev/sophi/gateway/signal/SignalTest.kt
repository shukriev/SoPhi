package dev.sophi.gateway.signal

import dev.sophi.gateway.GatewayIn
import dev.sophi.gateway.GatewayOut
import dev.sophi.gateway.GatewayResult
import dev.sophi.gateway.channels.GatewayRig
import dev.sophi.gateway.channels.eventually
import dev.sophi.gateway.channels.voiceNotHeard
import dev.sophi.gateway.discord.ActionRow
import dev.sophi.gateway.discord.Button
import dev.sophi.gateway.discord.DiscordStatus
import dev.sophi.gateway.discord.OutgoingMessage
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

private fun j(s: String) = Json.parseToJsonElement(s).jsonObject
private fun envelope(text: String, extra: String = "") =
    """{"sourceNumber":"+111","sourceUuid":"uu-1","sourceName":"Ana","timestamp":100,"dataMessage":{"timestamp":100,"message":"$text"$extra}}"""
private val permission = OutgoingMessage("SoPhi asks · Chat\nRun ls", listOf(ActionRow(listOf(Button(3, "Allow", "p:k:allow"), Button(4, "Deny", "p:k:deny")))))

class SignalMessagesTest : FunSpec({
    test("host and port, with signal-cli's usual port when none is given") {
        signalAddress("127.0.0.1:7583") shouldBe ("127.0.0.1" to 7583)
        signalAddress("localhost") shouldBe ("localhost" to 7583)
        signalAddress("host:notaport").shouldBeNull()
    }

    test("a direct message becomes a DM; group and sync messages are ignored") {
        val d = (signalInbound(j(envelope("hi")), { null }) as SignalIn.Event).dispatch
        d.data["channel_id"]!!.jsonPrimitive.content shouldBe "+111"
        d.data["content"]!!.jsonPrimitive.content shouldBe "hi"
        signalInbound(j(envelope("hi", ""","groupInfo":{"groupId":"g"}""")), { null }).shouldBeNull()
        signalInbound(j("""{"sourceNumber":"+111","timestamp":1,"syncMessage":{}}"""), { null }).shouldBeNull()
    }

    test("reactions, stickers, deletes and empty messages are ignored") {
        signalInbound(j("""{"sourceNumber":"+111","timestamp":100,"dataMessage":{"timestamp":100,"message":null,"expiresInSeconds":3600}}"""), { null }).shouldBeNull()
        signalInbound(j(envelope("", ""","reaction":{"emoji":"👍","targetSentTimestamp":5}""")), { null }).shouldBeNull()
        signalInbound(j(envelope("", ""","sticker":{"packId":"p","stickerId":1}""")), { null }).shouldBeNull()
        signalInbound(j(envelope("", ""","remoteDelete":{"timestamp":5}""")), { null }).shouldBeNull()
        signalInbound(j(envelope("  ")), { null }).shouldBeNull()
    }

    test("a photo is fetched through signal-cli; a voice note gets a plain answer") {
        val p = (signalInbound(j(envelope("menu", ""","attachments":[{"contentType":"image/jpeg","id":"A1","size":5}]""")), { null }) as SignalIn.Event)
        p.dispatch.data.toString() shouldContain "signal:+111|A1"
        signalInbound(j(envelope("", ""","attachments":[{"contentType":"audio/aac","id":"A2","size":5}]""")), { null }) shouldBe
            SignalIn.Say("+111", voiceNotHeard("Signal"))
    }

    test("cards list their answers as letters") {
        signalText(permission) shouldBe "SoPhi asks · Chat\nRun ls\n\nReply with a letter: A: Allow · B: Deny"
        val q = OutgoingMessage("Which?", listOf(ActionRow(listOf(Button(2, "A  Tea", "q:k:0"), Button(2, "B  Coffee", "q:k:1")))))
        signalText(q) shouldBe "Which?\n\nReply with a letter: A: Tea · B: Coffee"
        signalText(OutgoingMessage("**hi**")) shouldBe "hi"
    }

    test("a typed letter or label answers the newest open card; other text is a message") {
        matchReply(" b ", permission) shouldBe "p:k:deny"
        matchReply("allow", permission) shouldBe "p:k:allow"
        matchReply("C", permission).shouldBeNull()
        matchReply("allow it please", permission).shouldBeNull()
        val d = (signalInbound(j(envelope("A")), { "500" to permission }) as SignalIn.Event).dispatch
        d.type shouldBe "INTERACTION_CREATE"
        d.data["token"]!!.jsonPrimitive.content shouldBe "+111:500"
        d.data["data"]!!.jsonObject["custom_id"]!!.jsonPrimitive.content shouldBe "p:k:allow"
    }
})

/** A signal-cli `daemon --tcp` stand-in: newline-delimited JSON-RPC, one client. */
private class FakeDaemon : AutoCloseable {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    val address = "127.0.0.1:${server.localPort}"
    val requests = CopyOnWriteArrayList<JsonObject>()
    @Volatile private var out: PrintWriter? = null
    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                out = PrintWriter(s.getOutputStream(), true)
                thread(isDaemon = true) {
                    val reader = BufferedReader(s.getInputStream().reader())
                    while (true) {
                        val r = j(reader.readLine() ?: break)
                        requests += r
                        val id = r["id"]!!.jsonPrimitive.content
                        val result = when (r["method"]!!.jsonPrimitive.content) {
                            "send" -> """{"timestamp":${500 + requests.size}}"""
                            "getAttachment" -> """{"data":"${Base64.getEncoder().encodeToString("PIC".toByteArray())}"}"""
                            else -> "{}"
                        }
                        out!!.println("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
                    }
                }
            }
        }
    }
    fun receive(envelope: String) = out!!.println("""{"jsonrpc":"2.0","method":"receive","params":{"envelope":$envelope,"account":"+999"}}""")
    fun sent() = requests.filter { it["method"]!!.jsonPrimitive.content == "send" }.map { it["params"]!!.jsonObject }
    override fun close() = server.close()
}

class SignalClientTest : FunSpec({
    test("pairs, takes a message and a photo, and a typed letter answers a card, all through the gateway") {
        FakeDaemon().use { daemon ->
            val rig = GatewayRig({ SignalClient({ daemon.address }, it) }, { (it as SignalClient)::fetch })
            withTimeout(5_000) { rig.port.status.first { it is DiscordStatus.Connected } }
            daemon.receive(envelope("123456"))
            eventually { rig.state.pairing != null }
            daemon.receive(envelope("hello"))
            daemon.receive(envelope("look", ""","attachments":[{"contentType":"image/jpeg","id":"A1","size":3}]"""))
            eventually { rig.host.received.size == 2 }
            (rig.host.received[0] as GatewayIn.Message).text shouldBe "hello"
            Files.readString(Path.of((rig.host.received[1] as GatewayIn.Message).photoPath!!)) shouldBe "PIC"

            rig.host.result = { if (it is GatewayIn.AnswerPermission) GatewayResult.Answered(true) else GatewayResult.Sent("s1") }
            rig.host.out.emit(GatewayOut.Permission("k1", "s1", "Chat", "Run ls", canAnswer = true, tainted = false, createdAtMs = System.currentTimeMillis()))
            eventually { daemon.sent().any { it.toString().contains("Reply with a letter") } }
            daemon.sent().last()["recipient"].toString() shouldBe """["+111"]"""
            daemon.receive(envelope("a"))
            eventually { rig.host.received.size == 3 }
            (rig.host.received[2] as GatewayIn.AnswerPermission).allow shouldBe true
            eventually { daemon.sent().any { it["message"]!!.jsonPrimitive.content.startsWith("Allowed from your phone") } }
            // The card is closed: the same letter is now just a message.
            daemon.receive(envelope("a"))
            eventually { rig.host.received.size == 4 }
            rig.host.received[3].shouldBeInstanceOf<GatewayIn.Message>()
            rig.gateway.stop()
        }
    }

    test("no signal-cli running says how to start it") {
        val free = ServerSocket(0).use { it.localPort }
        val c = SignalClient({ "127.0.0.1:$free" }, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        c.start()
        withTimeout(5_000) { c.status.first { it is DiscordStatus.Offline && it.reason != null } }
            .shouldBeInstanceOf<DiscordStatus.Offline>().reason shouldBe signalNotRunning("127.0.0.1:$free")
        c.stop()
    }
})
