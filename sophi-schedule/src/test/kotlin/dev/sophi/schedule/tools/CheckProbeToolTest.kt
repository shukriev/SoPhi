package dev.sophi.schedule.tools

import com.sun.net.httpserver.HttpServer
import dev.sophi.core.tools.RiskLevel
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldNotBeNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Duration
import kotlin.system.measureTimeMillis

class CheckProbeToolTest : FunSpec({
    fun serve(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> try { handler(ex) } catch (_: Exception) { } finally { runCatching { ex.close() } } }
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            start()
        }
    fun HttpServer.url() = "http://127.0.0.1:${address.port}/"
    fun reply(ex: com.sun.net.httpserver.HttpExchange, code: Int, body: String) {
        val b = body.toByteArray(); ex.sendResponseHeaders(code, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    fun probe(tool: CheckProbeTool, json: String): String = runBlocking { tool.execute(json) }
    fun read(s: String): CheckReading = Json.decodeFromString(s)
    fun http(url: String, extra: String = "") = """{"kind":"http","url":"$url"$extra}"""

    test("200 under the latency cap is OK with status and time in the detail") {
        val s = serve { reply(it, 200, "fine") }
        try {
            val r = read(probe(CheckProbeTool(), http(s.url())))
            r.state shouldBe CheckState.OK
            r.detail shouldMatch Regex("""HTTP 200 in \d+ms""")
            r.value.shouldNotBeNull()
            r.event shouldBe null
        } finally { s.stop(0) }
    }

    test("503 is BAD with the body as evidence") {
        val s = serve { reply(it, 503, "connection refused: postgres:5432") }
        try {
            val r = read(probe(CheckProbeTool(), http(s.url())))
            r.state shouldBe CheckState.BAD
            r.detail shouldStartWith "HTTP 503 in"
            r.detail shouldEndWith "(expected 2xx)"
            r.evidence shouldBe "connection refused: postgres:5432"
        } finally { s.stop(0) }
    }

    test("a redirect is a reading, not followed") {
        val s = serve { it.responseHeaders.add("Location", "/elsewhere"); it.sendResponseHeaders(302, -1) }
        try {
            val r = read(probe(CheckProbeTool(), http(s.url())))
            r.state shouldBe CheckState.BAD
            r.detail shouldStartWith "HTTP 302"
        } finally { s.stop(0) }
    }

    test("slower than max_latency_ms is BAD") {
        val s = serve { Thread.sleep(300); reply(it, 200, "ok") }
        try {
            read(probe(CheckProbeTool(), http(s.url(), ""","max_latency_ms":50"""))).state shouldBe CheckState.BAD
        } finally { s.stop(0) }
    }

    test("a missing contains string is BAD, a present one is OK") {
        val s = serve { reply(it, 200, "status: healthy") }
        try {
            read(probe(CheckProbeTool(), http(s.url(), ""","contains":"degraded""""))).state shouldBe CheckState.BAD
            read(probe(CheckProbeTool(), http(s.url(), ""","contains":"healthy""""))).state shouldBe CheckState.OK
        } finally { s.stop(0) }
    }

    test("connection refused is a BAD reading, not an error") {
        val port = ServerSocket(0).use { it.localPort }
        val out = probe(CheckProbeTool(), http("http://127.0.0.1:$port/"))
        out shouldNotStartWith "Error: "
        val r = read(out)
        r.state shouldBe CheckState.BAD
        r.detail shouldBe "connection refused"
    }

    test("a hanging endpoint times out as BAD within the cap") {
        val s = serve { Thread.sleep(5_000); reply(it, 200, "late") }
        try {
            val tool = CheckProbeTool(requestTimeout = Duration.ofSeconds(1))
            var out = ""
            measureTimeMillis { out = probe(tool, http(s.url())) } shouldBeLessThanOrEqualTo 3_000L
            val r = read(out)
            r.state shouldBe CheckState.BAD
            r.detail shouldBe "timeout"
        } finally { s.stop(0) }
    }

    test("a body that stalls after the headers also times out") {
        val s = serve { it.sendResponseHeaders(200, 0); it.responseBody.write("x".toByteArray()); it.responseBody.flush(); Thread.sleep(5_000) }
        try {
            val tool = CheckProbeTool(requestTimeout = Duration.ofSeconds(1))
            var out = ""
            measureTimeMillis { out = probe(tool, http(s.url(), ""","contains":"never-there"""")) } shouldBeLessThanOrEqualTo 3_000L
            read(out).detail shouldBe "timeout"
        } finally { s.stop(0) }
    }

    test("a huge body reads at most the evidence cap") {
        val s = serve {
            it.sendResponseHeaders(200, 0)
            val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
            it.responseBody.use { o -> repeat(800) { o.write(chunk) } } // 50 MB
        }
        try {
            var out = ""
            measureTimeMillis { out = probe(CheckProbeTool(), http(s.url())) } shouldBeLessThanOrEqualTo 5_000L
            val r = read(out)
            r.state shouldBe CheckState.OK
            (r.evidence?.length ?: 0) shouldBeLessThanOrEqualTo EVIDENCE_CAP
        } finally { s.stop(0) }
    }

    test("alert_when applies to the latency of an http check") {
        val s = serve { reply(it, 200, "ok") }
        try {
            read(probe(CheckProbeTool(), http(s.url(), ""","alert_when":">= 0""""))).state shouldBe CheckState.BAD
        } finally { s.stop(0) }
    }

    val dir = tempdir()
    fun log(name: String, bytes: ByteArray) = java.io.File(dir, name).apply { writeBytes(bytes) }.path
    fun logJson(file: String, extra: String = "") = """{"kind":"log","file":"$file","pattern":"ERROR"$extra}"""

    test("counts matching lines in the last N lines") {
        val lines = (1..1200).map { i -> if (i <= 4 || i in 1001..1008) "ERROR line $i" else "ok line $i" }
        // 4 ERRORs before the last 1000 lines (1..200), 8 inside
        val f = log("a.log", (lines.take(200).map { "ok" }.let { l -> l.toMutableList().also { m -> repeat(4) { m[it] = "ERROR early" } } } + lines.drop(200)).joinToString("\n", postfix = "\n").toByteArray())
        val r = read(probe(CheckProbeTool(), logJson(f, ""","alert_when":"> 5"""")))
        r.value shouldBe 8.0
        r.state shouldBe CheckState.BAD
        r.evidence.shouldNotBeNull().lines().size shouldBe 8
        read(probe(CheckProbeTool(), logJson(f, ""","alert_when":"> 10""""))).state shouldBe CheckState.OK
        read(probe(CheckProbeTool(), logJson(f))).state shouldBe CheckState.BAD // default > 0
    }

    test("a log with invalid UTF-8 still counts") {
        val f = log("b.log", "ok\nbad \u0000".toByteArray() + byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + " ERROR here\nfine\n".toByteArray())
        read(probe(CheckProbeTool(), logJson(f))).value shouldBe 1.0
    }

    test("an empty log reads 0") {
        val r = read(probe(CheckProbeTool(), logJson(log("c.log", ByteArray(0)))))
        r.value shouldBe 0.0
        r.state shouldBe CheckState.OK
    }

    test("a missing log or a bad regex is an Error result") {
        probe(CheckProbeTool(), logJson("${dir.path}/nope.log")) shouldStartWith "Error: "
        val f = log("d.log", "x\n".toByteArray())
        probe(CheckProbeTool(), """{"kind":"log","file":"$f","pattern":"ERROR["}""") shouldStartWith "Error: "
    }

    test("shape: SAFE, no effects, subjects are the url or file") {
        val t = CheckProbeTool()
        t.name shouldBe CHECK_PROBE
        t.riskLevel("{}") shouldBe RiskLevel.SAFE
        t.effects("{}") shouldBe emptySet()
        t.permissionSubjects(http("http://h/x"))!!.map { it.text } shouldBe listOf("http://h/x")
        t.permissionSubjects(logJson("/v/l.log"))!!.map { it.text } shouldBe listOf("/v/l.log")
    }
})
