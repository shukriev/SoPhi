package dev.sophi.schedule.tools

import com.sun.net.httpserver.HttpServer
import dev.sophi.core.tools.RiskLevel
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldNotBeNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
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

    test("an http threshold breach prints the number like a command check does") {
        val s = serve { reply(it, 200, "ok") }
        try {
            read(probe(CheckProbeTool(), http(s.url(), ""","alert_when":">= 0""""))).detail shouldEndWith "(breached >= 0)"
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
        // macOS times out on a bound-but-not-listening socket, so holding the port isn't possible; instead pick a free
        // port and confirm it refuses right now, so the window for another process to take it is microseconds.
        fun refusedPort(): Int = (1..20).firstNotNullOf {
            val p = ServerSocket(0).use { s -> s.localPort }
            p.takeIf { runCatching { Socket("127.0.0.1", p).close() }.exceptionOrNull() is ConnectException }
        }
        val out = probe(CheckProbeTool(), http("http://127.0.0.1:${refusedPort()}/"))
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
        // 4 ERRORs before the last 1000 lines, 8 inside them
        val lines = (1..1200).map { i -> if (i <= 4 || i in 1001..1008) "ERROR line $i" else "ok line $i" }
        val f = log("a.log", lines.joinToString("\n", postfix = "\n").toByteArray())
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

    test("a mismatched call is judged by the field of its kind") {
        val t = CheckProbeTool()
        val mixed = """{"kind":"log","url":"http://allowed/","file":"/etc/passwd","pattern":"x"}"""
        t.permissionSubjects(mixed)!!.map { it.text } shouldBe listOf("/etc/passwd")
        t.permissionSubjects("""{"kind":"log","url":"http://allowed/","pattern":"x"}""") shouldBe null
        t.permissionSubjects("""{"kind":"http","file":"/etc/passwd"}""") shouldBe null
        // execute ignores the url of a log call: no url is fetched, the missing file is the error
        probe(t, mixed.replace("/etc/passwd", "${dir.path}/none.log")) shouldStartWith "Error: cannot read"
    }

    test("a body aborted mid-stream is a BAD reading") {
        val s = serve { it.sendResponseHeaders(200, 100_000); it.responseBody.write("x".toByteArray()); it.responseBody.flush(); it.close() }
        try {
            val r = read(probe(CheckProbeTool(), http(s.url(), ""","contains":"never""""))).also { }
            r.state shouldBe CheckState.BAD
            r.detail shouldStartWith "request failed: "
        } finally { s.stop(0) }
    }

    test("a 20 MB log without newlines is scanned partially") {
        val f = java.io.File(dir, "big.log").apply { outputStream().use { o -> val c = ByteArray(1 shl 20) { 'a'.code.toByte() }; repeat(20) { o.write(c) } } }.path
        val r = read(probe(CheckProbeTool(), logJson(f, ""","last_lines":2000000000""")))
        r.detail shouldContain "partial"
        r.state shouldBe CheckState.OK
    }

    test("a complete small log is not partial") {
        read(probe(CheckProbeTool(), logJson(log("e.log", "ERROR\n".toByteArray())))).detail shouldNotContain "partial"
    }

    test("link-local addresses are refused, localhost is not") {
        probe(CheckProbeTool(), http("http://169.254.169.254/latest/meta-data/")) shouldBe "Error: link-local addresses are not allowed"
        probe(CheckProbeTool(), http("http://[fe80::1]/")) shouldBe "Error: link-local addresses are not allowed"
        val s = serve { reply(it, 200, "ok") }
        try { read(probe(CheckProbeTool(), http(s.url()))).state shouldBe CheckState.OK } finally { s.stop(0) }
    }

    test("an absolute log path is allowed") {
        read(probe(CheckProbeTool(), logJson(log("f.log", "ok\n".toByteArray())))).value shouldBe 0.0
    }

    test("a file scheme is an Error") {
        probe(CheckProbeTool(), http("file:///etc/passwd")) shouldStartWith "Error: "
    }

    test("an unknown host reads unknown host, not connection refused") {
        read(probe(CheckProbeTool(), http("http://no-such-host.invalid/"))).detail shouldBe "unknown host"
    }

    test("an interrupt is restored and read as BAD interrupted") {
        val s = serve { Thread.sleep(5_000); reply(it, 200, "late") }
        try {
            var out = ""; var flag = false
            val th = Thread { out = CheckProbeTool().probeBlocking(http(s.url())); flag = Thread.currentThread().isInterrupted }
            th.start(); Thread.sleep(500); th.interrupt(); th.join(4_000)
            read(out).detail shouldBe "interrupted"
            flag shouldBe true
        } finally { s.stop(0) }
    }
})
