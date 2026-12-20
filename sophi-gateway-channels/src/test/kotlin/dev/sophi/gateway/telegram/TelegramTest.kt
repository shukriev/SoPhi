package dev.sophi.gateway.telegram

import dev.sophi.gateway.GatewayIn
import dev.sophi.gateway.GatewayOut
import dev.sophi.gateway.GatewayResult
import dev.sophi.gateway.channels.FakeHttp
import dev.sophi.gateway.channels.GatewayRig
import dev.sophi.gateway.channels.eventually
import dev.sophi.gateway.channels.ok
import dev.sophi.gateway.discord.ActionRow
import dev.sophi.gateway.discord.Button
import dev.sophi.gateway.discord.DiscordStatus
import dev.sophi.gateway.discord.OutgoingMessage
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.createTempDirectory

private fun j(s: String) = Json.parseToJsonElement(s).jsonObject

class TelegramUpdatesTest : FunSpec({
    test("a private text message becomes a DM from its sender") {
        val d = telegramDispatch(j("""{"update_id":1,"message":{"message_id":7,"from":{"id":42,"is_bot":false,"first_name":"Ana","username":"ana"},
            "chat":{"id":42,"type":"private"},"text":"hi"}}"""))!!
        d.type shouldBe "MESSAGE_CREATE"
        d.data["channel_id"]!!.jsonPrimitive.content shouldBe "42"
        d.data["content"]!!.jsonPrimitive.content shouldBe "hi"
        d.data["author"]!!.jsonObject["id"]!!.jsonPrimitive.content shouldBe "42"
        // message_id is only unique within a chat; the gateway names inbox files after the id.
        d.data["id"]!!.jsonPrimitive.content shouldBe "42-7"
    }

    test("group messages and bots are ignored") {
        telegramDispatch(j("""{"update_id":1,"message":{"message_id":7,"from":{"id":42,"is_bot":false,"first_name":"A"},"chat":{"id":-5,"type":"group"},"text":"hi"}}""")).shouldBeNull()
        telegramDispatch(j("""{"update_id":1,"message":{"message_id":7,"from":{"id":42,"is_bot":true,"first_name":"A"},"chat":{"id":42,"type":"private"},"text":"hi"}}""")).shouldBeNull()
    }

    test("a voice note is a voice attachment, a photo takes its largest size and caption") {
        val v = telegramDispatch(j("""{"update_id":1,"message":{"message_id":7,"from":{"id":42,"first_name":"A"},"chat":{"id":42,"type":"private"},
            "voice":{"file_id":"F1","duration":3,"mime_type":"audio/ogg","file_size":900}}}"""))!!
        v.data["flags"]!!.jsonPrimitive.content shouldBe "8192"
        v.data.toString() shouldContain "tg:F1"
        val p = telegramDispatch(j("""{"update_id":1,"message":{"message_id":8,"from":{"id":42,"first_name":"A"},"chat":{"id":42,"type":"private"},"caption":"menu",
            "photo":[{"file_id":"S","file_size":10},{"file_id":"L","file_size":99}]}}"""))!!
        p.data.toString() shouldContain "tg:L"
        p.data.toString() shouldContain "image/jpeg"
        p.data["content"]!!.jsonPrimitive.content shouldBe "menu"
        val other = telegramDispatch(j("""{"update_id":1,"message":{"message_id":9,"from":{"id":42,"first_name":"A"},"chat":{"id":42,"type":"private"},"sticker":{"file_id":"X"}}}"""))!!
        other.data.toString() shouldContain "application/octet-stream"
    }

    test("a button press is a click on the card it sits on") {
        val d = telegramDispatch(j("""{"update_id":2,"callback_query":{"id":"cb","from":{"id":42,"first_name":"A"},"data":"p:k:allow",
            "message":{"message_id":5,"chat":{"id":42,"type":"private"},"text":"SoPhi asks","reply_markup":{"inline_keyboard":[[{"text":"Allow","callback_data":"p:k:allow"}]]}}}}"""))!!
        d.type shouldBe "INTERACTION_CREATE"
        d.data["token"]!!.jsonPrimitive.content shouldBe "42:5"
        d.data["data"]!!.jsonObject["custom_id"]!!.jsonPrimitive.content shouldBe "p:k:allow"
        d.data["message"].toString() shouldContain "Allow"
    }

    test("long button data is aliased under Telegram's 64 bytes and read back") {
        val aliases = Aliases()
        val long = "q:" + "k".repeat(80) + ":1"
        val short = aliases.short(long)
        (short.toByteArray().size <= 64) shouldBe true
        aliases.resolve(short) shouldBe long
        aliases.short("p:k:allow") shouldBe "p:k:allow"
    }

    test("an outgoing card has plain text and an inline keyboard") {
        val body = telegramMessage("42", OutgoingMessage("**SoPhi asks** · x", listOf(ActionRow(listOf(Button(3, "Allow", "p:k:allow"))))), Aliases())
        body["text"]!!.jsonPrimitive.content shouldBe "SoPhi asks · x"
        body.toString() shouldContain "\"callback_data\":\"p:k:allow\""
        telegramMessage("42", OutgoingMessage("hi"), Aliases()).toString() shouldNotContain "reply_markup"
    }
})

class TelegramClientTest : FunSpec({
    val updates = ConcurrentLinkedQueue<String>()
    fun server() = FakeHttp { path, _ ->
        when {
            path.endsWith("/getMe") -> ok("""{"ok":true,"result":{"id":9,"is_bot":true,"username":"sophi_bot"}}""")
            path.endsWith("/getUpdates") -> { Thread.sleep(30); ok("""{"ok":true,"result":[${updates.poll() ?: ""}]}""") }
            path.endsWith("/sendMessage") -> ok("""{"ok":true,"result":{"message_id":77}}""")
            path.endsWith("/getFile") -> ok("""{"ok":true,"result":{"file_id":"L","file_size":5,"file_path":"photos/a.jpg"}}""")
            path.endsWith("/photos/a.jpg") -> 200 to "IMAGE".toByteArray()
            else -> ok("""{"ok":true,"result":true}""")
        }
    }

    test("pairs, takes a message and a photo, and answers a permission card, all through the gateway") {
        server().use { api ->
            val rig = GatewayRig({ TelegramClient({ "T0K" }, it, api = api.base, pollSeconds = 0) }, { (it as TelegramClient)::fetch })
            withTimeout(5_000) { rig.port.status.first { it is DiscordStatus.Connected } }
            updates += """{"update_id":1,"message":{"message_id":1,"from":{"id":42,"first_name":"Ana"},"chat":{"id":42,"type":"private"},"text":"123 456"}}"""
            eventually { rig.state.pairing != null }
            updates += """{"update_id":2,"message":{"message_id":2,"from":{"id":42,"first_name":"Ana"},"chat":{"id":42,"type":"private"},"text":"hello"}}"""
            updates += """{"update_id":3,"message":{"message_id":3,"from":{"id":42,"first_name":"Ana"},"chat":{"id":42,"type":"private"},"photo":[{"file_id":"L","file_size":5}]}}"""
            eventually { rig.host.received.size == 2 }
            (rig.host.received[0] as GatewayIn.Message).text shouldBe "hello"
            Files.readString(java.nio.file.Path.of((rig.host.received[1] as GatewayIn.Message).photoPath!!)) shouldBe "IMAGE"
            api.calls.first { it.path.endsWith("/photos/a.jpg") }.path shouldBe "/file/botT0K/photos/a.jpg"

            rig.host.result = { if (it is GatewayIn.AnswerPermission) GatewayResult.Answered(true) else GatewayResult.Sent("s1") }
            rig.host.out.emit(GatewayOut.Permission("k1", "s1", "Chat", "Run ls", canAnswer = true, tainted = false, createdAtMs = System.currentTimeMillis()))
            eventually { api.calls.any { it.path.endsWith("/sendMessage") && it.body.contains("p:k1:allow") } }
            updates += """{"update_id":4,"callback_query":{"id":"cb","from":{"id":42,"first_name":"Ana"},"data":"p:k1:allow",
                "message":{"message_id":77,"chat":{"id":42,"type":"private"},"text":"SoPhi asks","reply_markup":{"inline_keyboard":[[{"text":"Allow","callback_data":"p:k1:allow"}]]}}}}"""
            eventually { rig.host.received.size == 3 }
            (rig.host.received[2] as GatewayIn.AnswerPermission).allow shouldBe true
            eventually { api.paths().any { it.endsWith("/answerCallbackQuery") } && api.calls.any { it.path.endsWith("/editMessageText") && it.body.contains("Allowed") } }
            rig.gateway.stop()
        }
    }

    test("a token Telegram refuses stops with a reason") {
        FakeHttp { _, _ -> 401 to """{"ok":false,"error_code":401,"description":"Unauthorized"}""".toByteArray() }.use { api ->
            val c = TelegramClient({ "bad" }, CoroutineScope(SupervisorJob() + Dispatchers.IO), api = api.base, pollSeconds = 0)
            c.start()
            val s = withTimeout(5_000) { c.status.first { it is DiscordStatus.Offline && it.reason != null } }
            s.shouldBeInstanceOf<DiscordStatus.Offline>().reason shouldBe "Telegram didn't accept this token."
            c.stop()
        }
    }

    test("fetch refuses anything but its own file handles") {
        FakeHttp { _, _ -> ok("{}") }.use { api ->
            val c = TelegramClient({ "T" }, CoroutineScope(SupervisorJob() + Dispatchers.IO), api = api.base)
            c.fetch("https://evil.example/x", 10, createTempDirectory("t").resolve("x")).isFailure shouldBe true
            api.calls.size shouldBe 0
        }
    }
})
