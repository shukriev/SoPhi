package dev.sophi.artifacts.server

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files

private const val EXPECTED_VIEWER_CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; " +
    "connect-src 'self'; frame-src 'self'; base-uri 'none'; form-action 'none'"
private const val EXPECTED_PAGE_CSP = "sandbox allow-scripts; default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
    "img-src data: blob:; font-src data:; media-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none'"

private val client: HttpClient = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()

fun get(url: String, vararg headers: Pair<String, String>): HttpResponse<String> {
    val b = HttpRequest.newBuilder(URI.create(url))
    headers.forEach { (k, v) -> b.header(k, v) }
    return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
}

fun post(url: String, body: String, origin: String?, type: String = "application/json"): HttpResponse<String> {
    val b = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", type)
    origin?.let { b.header("Origin", it) }
    return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
}

/** HttpClient won't send a foreign Host header, so write the request by hand. */
private fun statusWithHost(port: Int, path: String, host: String): Int =
    Socket("127.0.0.1", port).use { s ->
        s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray())
        s.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
    }

class ArtifactServerTest : FunSpec({
    val handles = mutableListOf<ServerHandle>()
    afterTest { handles.forEach { it.stop() }; handles.clear() }
    fun ensure(store: ArtifactStore) = ArtifactServer.ensure(store).also { handles += it }

    test("health needs the token and a local Host") {
        val h = ensure(ArtifactStore(tempdir().toPath()))
        val base = "http://127.0.0.1:${h.port}"
        get("$base/health?t=${h.token}").let { it.statusCode() shouldBe 200; it.body() shouldBe "sophi-artifacts" }
        get("$base/health").statusCode() shouldBe 403
        get("$base/health?t=wrong").statusCode() shouldBe 403
        statusWithHost(h.port, "/health?t=${h.token}", "evil.test") shouldBe 421
        statusWithHost(h.port, "/health?t=${h.token}", "localhost:${h.port}") shouldBe 200
        get("$base/health?t=${h.token}").headers().firstValue("X-Content-Type-Options").get() shouldBe "nosniff"
        get("$base/health?t=${h.token}").headers().firstValue("Referrer-Policy").get() shouldBe "no-referrer"
    }

    test("api serves the latest source and the version changes after a save") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "<p>one</p>", Author.SOPHI).id
        val h = ensure(store)
        val base = "http://127.0.0.1:${h.port}"
        get("$base/api/$id?t=${h.token}").body() shouldContain "<p>one</p>"
        get("$base/api/$id/v?t=${h.token}").body() shouldBe """{"latest":1}"""
        store.save(id, 1, "<p>two</p>", Author.YOU)
        get("$base/api/$id/v?t=${h.token}").body() shouldBe """{"latest":2}"""
        get("$base/api/$id?t=${h.token}").body() shouldContain "<p>two</p>"
        get("$base/api/$id?t=${h.token}").body() shouldContain "\"by\":\"you\""
        get("$base/api/art-00000000?t=${h.token}").statusCode() shouldBe 404
        get("$base/api/$id").statusCode() shouldBe 403
    }

    test("viewer and page carry their CSP; the page only loads in a frame") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "<p>one</p>", Author.SOPHI).id
        val h = ensure(store)
        h.url(id) shouldBe "http://127.0.0.1:${h.port}/a/$id?t=${h.token}"
        val viewer = get(h.url(id))
        viewer.statusCode() shouldBe 200
        viewer.headers().firstValue("Content-Security-Policy").get() shouldBe EXPECTED_VIEWER_CSP
        viewer.headers().firstValue("Content-Type").get() shouldContain "text/html"
        val page = get("http://127.0.0.1:${h.port}/p/$id?t=${h.token}", "Sec-Fetch-Dest" to "iframe")
        page.statusCode() shouldBe 200
        page.body() shouldBe "<p>one</p>"
        page.headers().firstValue("Content-Security-Policy").get() shouldBe EXPECTED_PAGE_CSP
        get("http://127.0.0.1:${h.port}/p/$id?t=${h.token}").statusCode() shouldBe 403
        get("http://127.0.0.1:${h.port}/a/art-00000000?t=${h.token}").statusCode() shouldBe 404
    }

    test("static files outside the allow-list are 404") {
        val h = ensure(ArtifactStore(tempdir().toPath()))
        get("http://127.0.0.1:${h.port}/static/../server.json").statusCode() shouldBe 404
        statusWithHost(h.port, "/static/../server.json", "127.0.0.1:${h.port}") shouldBe 404
        get("http://127.0.0.1:${h.port}/static/nope.js").statusCode() shouldBe 404
    }

    test("a second ensure reuses the running server") {
        val store = ArtifactStore(tempdir().toPath())
        val first = ensure(store)
        first.owned shouldBe true
        Files.exists(store.root.resolve("server.json")) shouldBe true
        val second = ensure(store)
        second.port shouldBe first.port
        second.token shouldBe first.token
        second.owned shouldBe false
    }

    test("a server.json from a dead process is taken over") {
        val store = ArtifactStore(tempdir().toPath())
        Files.createDirectories(store.root)
        Files.writeString(store.root.resolve("server.json"), """{"port":1,"token":"old","pid":${Long.MAX_VALUE}}""")
        val h = ensure(store)
        h.owned shouldBe true
        h.token shouldNotBe "old"
        Files.readString(store.root.resolve("server.json")) shouldContain h.token
        h.stop()
        Files.exists(store.root.resolve("server.json")) shouldBe false
    }

    val flow = """{"type":"flowchart","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B"}],"edges":[{"from":"a","to":"b"}]}"""

    class Rig(val store: ArtifactStore, val h: ServerHandle) {
        val origin = "http://127.0.0.1:${h.port}"
        fun api(id: String, tail: String = "", t: String? = h.token) = "$origin/api/$id$tail" + (t?.let { "?t=$it" } ?: "")
    }
    fun rig(): Rig { val s = ArtifactStore(tempdir().toPath()); return Rig(s, ensure(s)) }

    test("a save from the page is by you") {
        val r = rig()
        val id = r.store.create(Kind.DIAGRAM, "F", "s1", flow, Author.SOPHI).id
        val res = post(r.api(id), """{"base":1,"source":${flow.replace("\"A\"", "\"Start\"")}}""", r.origin)
        res.statusCode() shouldBe 200
        res.body() shouldBe """{"latest":2}"""
        r.store.latest(id)!!.by shouldBe Author.YOU
        r.store.latest(id)!!.source shouldContain "Start"
        post(r.api(id), """{"base":1,"source":$flow}""", "http://localhost:${r.h.port}").let {
            it.statusCode() shouldBe 409
            it.body() shouldBe """{"latest":2}"""
        }
        post(r.api(id), """{"base":1,"source":{"type":"pie","nodes":[]}}""", r.origin).statusCode() shouldBe 409
    }

    test("an invalid source gives its problems") {
        val r = rig()
        val id = r.store.create(Kind.DIAGRAM, "F", "s1", flow, Author.SOPHI).id
        val res = post(r.api(id), """{"base":1,"source":{"type":"pie","nodes":[{"id":"a","label":"A"}]}}""", r.origin)
        res.statusCode() shouldBe 422
        res.body() shouldContain "\"problems\":[\"type \\\"pie\\\""
        r.store.get(id)!!.latest shouldBe 1
    }

    test("a POST needs the token, a local Origin and JSON") {
        val r = rig()
        val id = r.store.create(Kind.DIAGRAM, "F", "s1", flow, Author.SOPHI).id
        val body = """{"base":1,"source":$flow}"""
        post(r.api(id, t = null), body, r.origin).statusCode() shouldBe 403
        post(r.api(id), body, "http://evil.test").statusCode() shouldBe 403
        post(r.api(id), body, null).statusCode() shouldBe 403
        post(r.api(id), body, r.origin, "text/plain").statusCode() shouldBe 403
        post(r.api(id), "x".repeat(2 * 1024 * 1024), r.origin).statusCode() shouldBe 413
        r.store.get(id)!!.latest shouldBe 1
    }

    test("a page can't be saved from the viewer") {
        val r = rig()
        val id = r.store.create(Kind.PAGE, "P", "s1", "<p>x</p>", Author.SOPHI).id
        post(r.api(id), """{"base":1,"source":"<p>y</p>"}""", r.origin).statusCode() shouldBe 405
    }

    test("undo from the page, then nothing left to undo") {
        val r = rig()
        val id = r.store.create(Kind.DIAGRAM, "F", "s1", flow, Author.SOPHI).id
        r.store.save(id, 1, flow, Author.YOU)
        post(r.api(id, "/undo"), "{}", r.origin).let { it.statusCode() shouldBe 200; it.body() shouldBe """{"latest":3}""" }
        post(r.api(id, "/undo"), "{}", r.origin).let { it.statusCode() shouldBe 409; it.body() shouldBe """{"error":"nothing to undo"}""" }
    }

    test("an ask from the page is built by the server from the stored source") {
        val r = rig()
        val arch = """{"type":"flowchart","nodes":[{"id":"auth","label":"Auth"},{"id":"db","label":"DB"}],"edges":[{"from":"auth","to":"db"}]}"""
        val id = r.store.create(Kind.DIAGRAM, "Arch", "s1", arch, Author.SOPHI).id
        post(r.api(id, "/ask"), """{"verb":"split","itemId":"auth"}""", r.origin).let {
            it.statusCode() shouldBe 200
            it.body() shouldBe """{"open":false,"resume":"sophi --session s1"}"""
        }
        dev.sophi.artifacts.Asks(r.store.root).take("s1").single().let {
            it.text shouldBe "Split \"Auth\" into parts"
            it.artifactId shouldBe id
            it.title shouldBe "Arch"
        }
        dev.sophi.artifacts.Asks(r.store.root).open("s1")
        post(r.api(id, "/ask"), """{"verb":"explain","itemId":"db"}""", r.origin).body() shouldBe """{"open":true}"""
        post(r.api(id, "/ask"), """{"verb":"improve","itemId":"auth"}""", r.origin).statusCode() shouldBe 422
        post(r.api(id, "/ask"), """{"verb":"hack","itemId":"auth"}""", r.origin).statusCode() shouldBe 422
        post(r.api(id, "/ask"), """{"verb":"explain","itemId":"nope"}""", r.origin).statusCode() shouldBe 422
        post(r.api(id, "/ask"), """{"verb":"explain","itemId":"auth"}""", "http://evil.test").statusCode() shouldBe 403
    }

    test("asks about a slide") {
        val r = rig()
        val deck = """{"theme":"light","slides":[{"id":"s3","layout":"title","title":"Costs"}]}"""
        val id = r.store.create(Kind.DECK, "D", "s1", deck, Author.SOPHI).id
        post(r.api(id, "/ask"), """{"verb":"improve","itemId":"s3"}""", r.origin).statusCode() shouldBe 200
        post(r.api(id, "/ask"), """{"verb":"split","itemId":"s3"}""", r.origin).statusCode() shouldBe 422
        dev.sophi.artifacts.Asks(r.store.root).take("s1").single().text shouldBe "Improve slide \"Costs\""
    }

    fun postBytes(url: String, body: ByteArray, origin: String?, type: String): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI.create(url)).POST(HttpRequest.BodyPublishers.ofByteArray(body)).header("Content-Type", type)
        origin?.let { b.header("Origin", it) }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    test("an export from the page is saved in the export folder; a name clash adds (2)") {
        val store = ArtifactStore(tempdir().toPath())
        val out = tempdir().toPath()
        val h = ArtifactServer.ensure(store, exportDir = out).also { handles += it }
        val r = Rig(store, h)
        val id = store.create(Kind.DIAGRAM, "Auth: flow/v2", "s1", flow, Author.SOPHI).id
        val url = "${r.origin}/api/$id/export?format=svg&t=${h.token}"
        val svg = "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray()
        postBytes(url, svg, r.origin, "image/svg+xml").let { it.statusCode() shouldBe 200; it.body() shouldContain "Auth flow v2.svg" }
        postBytes(url, svg, r.origin, "image/svg+xml").statusCode() shouldBe 200
        Files.readAllBytes(out.resolve("Auth flow v2.svg")) shouldBe svg
        Files.exists(out.resolve("Auth flow v2 (2).svg")) shouldBe true
        val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        postBytes(url.replace("svg", "png"), png, r.origin, "image/png").statusCode() shouldBe 200
        Files.readAllBytes(out.resolve("Auth flow v2.png")) shouldBe png
    }

    test("an export needs the token, the origin and its own content type, and is at most 20 MiB") {
        val store = ArtifactStore(tempdir().toPath())
        val out = tempdir().toPath()
        val h = ArtifactServer.ensure(store, exportDir = out).also { handles += it }
        val r = Rig(store, h)
        val id = store.create(Kind.DIAGRAM, "F", "s1", flow, Author.SOPHI).id
        val url = "${r.origin}/api/$id/export?format=svg&t=${h.token}"
        postBytes(url.substringBefore("&t="), "<svg/>".toByteArray(), r.origin, "image/svg+xml").statusCode() shouldBe 403
        postBytes(url, "<svg/>".toByteArray(), "http://evil.test", "image/svg+xml").statusCode() shouldBe 403
        postBytes(url, "<svg/>".toByteArray(), r.origin, "text/plain").statusCode() shouldBe 403
        postBytes(url.replace("svg", "exe"), "x".toByteArray(), r.origin, "image/svg+xml").statusCode() shouldBe 400
        postBytes(url, ByteArray(MAX_EXPORT_BYTES + 1), r.origin, "image/svg+xml").statusCode() shouldBe 413
        Files.list(out).use { it.count() } shouldBe 0L
    }

    test("a PowerPoint export takes the page's diagram pictures as JSON") {
        val store = ArtifactStore(tempdir().toPath())
        val out = tempdir().toPath()
        val h = ArtifactServer.ensure(store, exportDir = out).also { handles += it }
        val r = Rig(store, h)
        val d = store.create(Kind.DIAGRAM, "F", "s1", flow, Author.SOPHI).id
        val deck = """{"theme":"light","slides":[{"id":"s1","layout":"diagram","title":"Arch","diagram":"$d"}]}"""
        val id = store.create(Kind.DECK, "Pitch", "s1", deck, Author.SOPHI).id
        val img = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(40, 20, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        val url = "${r.origin}/api/$id/export?format=pptx&t=${h.token}"
        val b64 = java.util.Base64.getEncoder().encodeToString(img)
        post(url, """{"pngs":{"$d":"$b64"}}""", r.origin).statusCode() shouldBe 200
        val ppt = Files.newInputStream(out.resolve("Pitch.pptx")).use { org.apache.poi.xslf.usermodel.XMLSlideShow(it) }
        ppt.slides[0].shapes.filterIsInstance<org.apache.poi.xslf.usermodel.XSLFPictureShape>().size shouldBe 1
        post(url, """{"pngs":{"$d":"bm90IGEgcG5n"}}""", r.origin).statusCode() shouldBe 422
        post(url, """{"pngs":{}}""", r.origin, "text/plain").statusCode() shouldBe 403
        val diagramUrl = "${r.origin}/api/$d/export?format=pptx&t=${h.token}"
        post(diagramUrl, """{"pngs":{}}""", r.origin).statusCode() shouldBe 400
    }

    test("a flow's runs: the latest run's step states, for the overlay") {
        val store = ArtifactStore(tempdir().toPath())
        val runs = tempdir().toPath()
        val h = ArtifactServer.ensure(store, runsDir = runs).also { handles += it }
        val r = Rig(store, h)
        val id = store.create(Kind.FLOW, "Morning", null, dev.sophi.artifacts.kinds.MORNING_CHECK, Author.SOPHI).id
        get(r.api(id, "/runs")).body() shouldBe """{"run":null}"""
        fun run(runId: String, flow: String, at: Long, status: String, steps: String) = Files.writeString(runs.resolve("$runId.json"),
            """{"id":"$runId","flowId":"$flow","version":1,"versionHash":"h","startedAtMs":$at,"status":"$status","tokens":[],"results":$steps,"stepsTaken":1}""")
        run("run-00000001", id, 1, "DONE", """{"look":{"status":"done"}}""")
        run("run-00000002", id, 2, "WAITING_FOR_YOU", """{"look":{"status":"done","result":"x"},"tell":{"status":"asked"}}""")
        run("run-00000003", "art-99999999", 3, "RUNNING", """{"look":{"status":"started"}}""")
        Files.writeString(runs.resolve("run-00000004.json.tmp"), "{")
        get(r.api(id, "/runs")).body() shouldBe """{"run":"run-00000002","status":"WAITING_FOR_YOU","steps":{"look":"done","tell":"asked"}}"""
        get(r.api(id, "/runs", t = null)).statusCode() shouldBe 403
        val d = store.create(Kind.DIAGRAM, "D", null, flow, Author.SOPHI).id
        get(r.api(d, "/runs")).statusCode() shouldBe 404
    }

    test("a flow exports as BPMN with the page's positions; other kinds don't") {
        val store = ArtifactStore(tempdir().toPath())
        val out = tempdir().toPath()
        val h = ArtifactServer.ensure(store, exportDir = out).also { handles += it }
        val r = Rig(store, h)
        val id = store.create(Kind.FLOW, "Morning", null, dev.sophi.artifacts.kinds.MORNING_CHECK, Author.SOPHI).id
        val url = "${r.origin}/api/$id/export?format=bpmn&t=${h.token}"
        post(url, """{"positions":{"look":{"x":1000,"y":2000,"w":100,"h":80}}}""", r.origin).statusCode() shouldBe 200
        val xml = Files.readString(out.resolve("Morning.bpmn"))
        xml shouldContain "<bpmn:definitions"
        xml shouldContain "x=\"1000\" y=\"2000\""
        post(url, """{}""", r.origin).statusCode() shouldBe 200 // no positions: laid out here
        val d = store.create(Kind.DIAGRAM, "D", null, flow, Author.SOPHI).id
        post("${r.origin}/api/$d/export?format=bpmn&t=${h.token}", "{}", r.origin).statusCode() shouldBe 400
    }

    test("a sheet exports as CSV and Excel from the page, made here from the saved sheet") {
        val store = ArtifactStore(tempdir().toPath())
        val out = tempdir().toPath()
        val h = ArtifactServer.ensure(store, exportDir = out).also { handles += it }
        val r = Rig(store, h)
        val id = store.create(Kind.SHEET, "Budget", "s1", """{"columns":[{"name":"A"}],"rows":[["=1+1"]]}""", Author.SOPHI).id
        post("${r.origin}/api/$id/export?format=csv&t=${h.token}", "{}", r.origin).statusCode() shouldBe 200
        Files.readString(out.resolve("Budget.csv")) shouldBe "\uFEFFA\r\n2\r\n"
        post("${r.origin}/api/$id/export?format=xlsx&t=${h.token}", "{}", r.origin).statusCode() shouldBe 200
        Files.exists(out.resolve("Budget.xlsx")) shouldBe true
        postBytes("${r.origin}/api/$id/export?format=svg&t=${h.token}", "<svg/>".toByteArray(), r.origin, "image/svg+xml").statusCode() shouldBe 400
        post("${r.origin}/api/$id/export?format=csv&t=${h.token}", "{}", r.origin, "text/plain").statusCode() shouldBe 403
    }
})
