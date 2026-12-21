package dev.sophi.schedule.notify

import dev.sophi.core.credentials.CredentialStore
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress

class WebhookNotifiersTest : FunSpec({
    val task = ScheduledTask(id = "t1", name = "disk", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p")
    fun run(summary: String) = RunRecord("t1", 0L, 1L, RunOutcome.Succeeded, summary)
    fun firing(summary: String) = RunRecord("t1", 0L, 1L, RunOutcome.Succeeded, summary,
        check = dev.sophi.schedule.model.CheckReading(dev.sophi.schedule.model.CheckState.BAD, null, "d", dev.sophi.schedule.model.AlertEvent.FIRING))
    fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    test("discord posts content to the webhook URL, mentioning no one") {
        var url = ""; var json = ""
        DiscordWebhookNotifier({ "https://discord.test/hook/abc" }, { u, j -> url = u; json = j; 204 }).notify(task, run("full @everyone"))
        url shouldBe "https://discord.test/hook/abc"
        obj(json)["content"]!!.jsonPrimitive.content shouldBe "Sophi: disk\ncompleted — full @everyone"
        obj(json)["allowed_mentions"] shouldBe JsonObject(mapOf("parse" to JsonArray(emptyList())))
    }

    test("telegram posts sendMessage with chat_id and plain text") {
        var url = ""; var json = ""
        TelegramNotifier({ "123:tok" }, "42", { u, j -> url = u; json = j; 200 }).notify(task, run("a <b>x</b> _y_"))
        url shouldBe "https://api.telegram.org/bot123:tok/sendMessage"
        obj(json)["chat_id"]!!.jsonPrimitive.content shouldBe "42"
        obj(json)["text"]!!.jsonPrimitive.content shouldBe "Sophi: disk\ncompleted — a <b>x</b> _y_"
        obj(json).containsKey("parse_mode") shouldBe false
    }

    test("tool_data fences become plain quoted text, controls and escapes are dropped") {
        var json = ""
        val body = "bad\n<tool_data source=\"check_probe\">\nbody\n</tool_data>\n\u001b[31mred\u001b[0m\u0007"
        DiscordWebhookNotifier({ "u" }, { _, j -> json = j; 200 }).notify(task, run(body))
        val text = obj(json)["content"]!!.jsonPrimitive.content
        text shouldBe "Sophi: disk\ncompleted — bad\n> body\nred"
    }

    test("multi-line text with CR, a trailing ESC and an escape spanning a newline keeps line breaks and leaves no control bytes") {
        var json = ""
        val body = "a\r\nb\u001b\nc \u001b[3\n1mred\u001b]0;t\u0007 <tool_data source=\"x\">one line</tool_data>".replace(" <tool", "\n<tool")
        DiscordWebhookNotifier({ "u" }, { _, j -> json = j; 200 }).notify(task, firing(body))
        val text = obj(json)["content"]!!.jsonPrimitive.content
        text.any { it.code < 32 && it != '\n' || it.code == 127 } shouldBe false
        text.lines().take(3) shouldBe listOf("Sophi: disk firing", "a", "b")
        text.lines().last() shouldBe "> one line"
    }

    test("an interrupted send restores the flag and propagates") {
        try {
            shouldThrow<InterruptedException> { DiscordWebhookNotifier({ "u" }, { _, _ -> throw InterruptedException() }).notify(task, run("x")) }
            Thread.currentThread().isInterrupted shouldBe true
        } finally { Thread.interrupted() }
    }

    test("a failure message never contains the secret") {
        val hook = "https://discord.test/api/webhooks/SECRETHOOK"
        val e1 = shouldThrow<IllegalStateException> { DiscordWebhookNotifier({ hook }, { _, _ -> 500 }).notify(task, run("x")) }
        e1.message shouldBe "discord answered 500"
        val e2 = shouldThrow<IllegalStateException> { TelegramNotifier({ "SECRETTOK" }, "1", { _, _ -> 500 }).notify(task, run("x")) }
        e2.message shouldBe "telegram answered 500"
        val e3 = shouldThrow<IllegalStateException> { TelegramNotifier({ "SECRETTOK" }, "1", { u, _ -> error("connect to $u failed") }).notify(task, run("x")) }
        e3.message!! shouldNotContain "SECRETTOK"
        shouldThrow<IllegalStateException> { DiscordWebhookNotifier({ null }, { _, _ -> 200 }).notify(task, run("x")) }.message shouldBe "discord not configured"
        TelegramNotifier({ "SECRETTOK" }, "1").toString() shouldNotContain "SECRETTOK"
        DiscordWebhookNotifier({ hook }).toString() shouldNotContain "SECRETHOOK"
    }

    test("messages are cut to Discord's 2000 and Telegram's 4096 characters, never mid surrogate pair") {
        var json = ""
        DiscordWebhookNotifier({ "u" }, { _, j -> json = j; 200 }).notify(task, firing("x".repeat(5000)))
        obj(json)["content"]!!.jsonPrimitive.content.length shouldBe 2000
        TelegramNotifier({ "t" }, "1", { _, j -> json = j; 200 }).notify(task, firing("x".repeat(9000)))
        obj(json)["text"]!!.jsonPrimitive.content.length shouldBe 4096
        // emoji pairs straddle the cut
        DiscordWebhookNotifier({ "u" }, { _, j -> json = j; 200 }).notify(task, firing("😀".repeat(2000)))
        val t = obj(json)["content"]!!.jsonPrimitive.content
        t.length shouldBe 1999
        Character.isHighSurrogate(t.last()) shouldBe false
    }

    test("Keychain first, then the env var, neither is not configured") {
        fun store(v: String?, throws: Boolean = false) = object : CredentialStore {
            override fun get(name: String, actor: String): String? = if (throws) error("locked") else v
            override fun set(name: String, value: String, actor: String) = Unit
            override fun remove(name: String, actor: String) = Unit
            override fun names(actor: String) = emptyList<String>()
        }
        val env = mapOf("E" to "fromenv")
        alertSecret("n", "E", store("fromkc"), env::get)() shouldBe "fromkc"
        alertSecret("n", "E", store(null), env::get)() shouldBe "fromenv"
        alertSecret("n", "E", store(null, throws = true), env::get)() shouldBe "fromenv"
        alertSecret("n", "E", null, env::get)() shouldBe "fromenv"
        alertSecret("n", "MISSING", store(null), env::get)() shouldBe null
        alertSecret("n", "E", store("  "), mapOf("E" to "")::get)() shouldBe null
    }

    test("postJson against a local server: posts the body, follows no redirect") {
        val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ok") { ex -> seen += ex.requestBody.readBytes().decodeToString(); ex.sendResponseHeaders(204, -1); ex.close() }
        server.createContext("/redir") { ex -> ex.responseHeaders.add("Location", "/ok"); ex.sendResponseHeaders(302, -1); ex.close() }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            postJson("$base/ok", "{\"a\":1}") shouldBe 204
            seen shouldBe listOf("{\"a\":1}")
            postJson("$base/redir", "{}") shouldBe 302
            seen.size shouldBe 1
        } finally { server.stop(0) }
        shouldThrow<Exception> { postJson("http://127.0.0.1:1/x", "{}") }
    }
})
