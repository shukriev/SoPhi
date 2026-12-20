package dev.sophi.schedule.engine

import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.Collections
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class WebhookServerTest : FunSpec({
    fun sign(secret: String, body: String) = "sha256=" + Mac.getInstance("HmacSHA256")
        .apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        .doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }

    class Setup(val server: WebhookServer, val task: ScheduledTask, val secret: String,
                val launched: MutableList<Pair<String, String>>, val logs: MutableList<String>) {
        val client: HttpClient = HttpClient.newHttpClient()
        fun post(path: String, body: String, headers: Map<String, String> = emptyMap(), method: String = "POST"): Int {
            val b = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.port}$path"))
                .method(method, HttpRequest.BodyPublishers.ofString(body))
            headers.forEach { (k, v) -> b.header(k, v) }
            return client.send(b.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
        }
    }

    fun setup(maxPerHour: Int = 30, maxBody: Int = 1000, block: Setup.() -> Unit) {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val task = store.add(ScheduledTask(name = "gh", trigger = Trigger.Webhook("tok1"), mode = TaskMode.Recurring, prompt = "p"))
        store.add(ScheduledTask(name = "off", trigger = Trigger.Webhook("tok2"), mode = TaskMode.Recurring, prompt = "p", enabled = false))
        val secrets = WebhookSecrets(home.resolve("webhooks"))
        val launched = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val server = WebhookServer(store, secrets, WebhookRateLimit(maxPerHour), port = 0, maxBodyBytes = maxBody,
            log = { logs += it }, launch = { id, body -> launched += id to body })
        server.start()
        try { Setup(server, task, secrets.secretFor(task.id), launched, logs).block() } finally { server.stop() }
    }

    test("a GitHub-signed POST to the task's path is accepted and starts a run with the body") {
        setup {
            val body = """{"action":"opened"}"""
            post("/hooks/tok1", body, mapOf(GITHUB_SIGNATURE_HEADER to sign(secret, body))) shouldBe 202
            post("/hooks/tok1", body, mapOf(SOPHI_SIGNATURE_HEADER to sign(secret, body))) shouldBe 202
            launched shouldBe listOf(task.id to body, task.id to body)
        }
    }

    test("unsigned and bad-signature requests are rejected and logged without the body or signature") {
        setup {
            post("/hooks/tok1", "secret-body") shouldBe 401
            val bad = sign("wrong", "secret-body")
            post("/hooks/tok1", "secret-body", mapOf(GITHUB_SIGNATURE_HEADER to bad)) shouldBe 401
            launched.shouldBeEmpty()
            logs.size shouldBe 2
            logs.joinToString() shouldContain task.id
            logs.joinToString() shouldContain "signature"
            logs.joinToString() shouldNotContain "secret-body"
            logs.joinToString() shouldNotContain bad.removePrefix("sha256=")
        }
    }

    test("unknown or paused paths are 404, other methods 405, oversize bodies 413") {
        setup(maxBody = 10) {
            post("/hooks/nope", "x", mapOf(GITHUB_SIGNATURE_HEADER to sign(secret, "x"))) shouldBe 404
            post("/hooks/tok2", "x") shouldBe 404
            post("/hooks/tok1", "", method = "GET") shouldBe 405
            val big = "x".repeat(11)
            post("/hooks/tok1", big, mapOf(GITHUB_SIGNATURE_HEADER to sign(secret, big))) shouldBe 413
            launched.shouldBeEmpty()
            logs.size shouldBe 4
        }
    }

    test("past the per-task rate limit a signed call gets 429") {
        setup(maxPerHour = 1) {
            val h = mapOf(GITHUB_SIGNATURE_HEADER to sign(secret, "a"))
            post("/hooks/tok1", "a", h) shouldBe 202
            post("/hooks/tok1", "a", h) shouldBe 429
            launched.size shouldBe 1
            logs.joinToString() shouldContain "rate limit"
        }
    }

    test("it listens on 127.0.0.1 by default") {
        setup { server.address.address.isLoopbackAddress shouldBe true }
    }
})
