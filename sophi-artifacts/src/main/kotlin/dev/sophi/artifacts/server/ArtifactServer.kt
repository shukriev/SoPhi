package dev.sophi.artifacts.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Ask
import dev.sophi.artifacts.Asks
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.SaveResult
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Kinds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import dev.sophi.artifacts.export.downloadsDir
import dev.sophi.artifacts.export.fileBase
import dev.sophi.artifacts.export.freeFile
import dev.sophi.artifacts.export.toCsv
import dev.sophi.artifacts.export.Pos
import dev.sophi.artifacts.export.toBpmn
import dev.sophi.artifacts.export.toPptx
import dev.sophi.artifacts.export.toXlsx
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors

/** A running artifact server; [owned] when this process started it (only then does [stop] do anything). */
class ServerHandle internal constructor(
    val port: Int,
    val token: String,
    val owned: Boolean,
    private val onStop: () -> Unit = {},
) {
    fun url(id: String): String = "http://127.0.0.1:$port/a/$id?t=$token"
    fun stop() = onStop()
}

@Serializable
private data class ServerInfo(val port: Int, val token: String, val pid: Long)

const val VIEWER_CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; " +
    "connect-src 'self'; frame-src 'self'; base-uri 'none'; form-action 'none'"

/** The sandbox gives the page an opaque origin, apart from the viewer that holds the token. */
const val PAGE_CSP = "sandbox allow-scripts; default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
    "img-src data: blob:; font-src data:; media-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none'"

/** What Ask SoPhi puts in the composer for [verb] on item [itemId]; null for a verb that item doesn't take. */
internal fun askText(kind: Kind, source: String, verb: String, itemId: String): String? = when (kind) {
    Kind.DIAGRAM -> Kinds.diagram(source).nodes.firstOrNull { it.id == itemId }?.label?.let {
        when (verb) {
            "explain" -> "Explain \"$it\""
            "expand" -> "Expand \"$it\" into more detail"
            "split" -> "Split \"$it\" into parts"
            else -> null
        }
    }
    Kind.DECK -> Kinds.deck(source).slides.firstOrNull { it.id == itemId }?.let { it.title ?: it.quote ?: it.id }?.let {
        when (verb) {
            "explain" -> "Explain slide \"$it\""
            "improve" -> "Improve slide \"$it\""
            else -> null
        }
    }
    Kind.FLOW -> Kinds.flow(source).steps.firstOrNull { it.id == itemId }?.label?.let {
        when (verb) {
            "explain" -> "Explain the flow step \"$it\""
            "improve" -> "Improve the flow step \"$it\""
            else -> null
        }
    }
    Kind.PAGE, Kind.SHEET, Kind.CHART -> null
}

/** The biggest body a POST may carry. */
const val MAX_POST_BYTES = 1024 * 1024

/** The biggest file an export from the page may be. */
const val MAX_EXPORT_BYTES = 20 * 1024 * 1024

/** What the page may export, and the content type each comes as. */
private val EXPORT_TYPES = mapOf(
    "svg" to "image/svg+xml", "png" to "image/png", "pptx" to "application/json", "csv" to "application/json", "xlsx" to "application/json",
    "bpmn" to "application/json",
)

/** The exports each kind takes from the page. */
private val KIND_EXPORTS = mapOf(
    Kind.DIAGRAM to setOf("svg", "png"), Kind.CHART to setOf("svg", "png"), Kind.DECK to setOf("pptx"),
    Kind.SHEET to setOf("csv", "xlsx"), Kind.FLOW to setOf("bpmn"),
)

/** Where sophi-flows keeps runs (its RunStore.DEFAULT_ROOT); read here as plain JSON for the run overlay. */
val DEFAULT_RUNS_DIR: Path = Path.of(System.getProperty("user.home"), ".sophi", "flows", "runs")

private val PNG_MAGIC = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

/** Files under `artifacts/web/` the server hands out at `/static/<name>`; nothing else. */
val STATIC_FILES: Map<String, String> = mapOf(
    "viewer.css" to "text/css; charset=utf-8",
    "viewer.js" to "text/javascript; charset=utf-8",
    "diagram.js" to "text/javascript; charset=utf-8",
    "deck.js" to "text/javascript; charset=utf-8",
    "toolbar.js" to "text/javascript; charset=utf-8",
    "export.js" to "text/javascript; charset=utf-8",
    "edit-diagram.js" to "text/javascript; charset=utf-8",
    "edit-deck.js" to "text/javascript; charset=utf-8",
    "formula.js" to "text/javascript; charset=utf-8",
    "sheet.js" to "text/javascript; charset=utf-8",
    "edit-sheet.js" to "text/javascript; charset=utf-8",
    "chart.js" to "text/javascript; charset=utf-8",
    "flow.js" to "text/javascript; charset=utf-8",
    "edit-flow.js" to "text/javascript; charset=utf-8",
    "vendor/dagre.min.js" to "text/javascript; charset=utf-8",
)

/**
 * A small local server for the artifact viewer: 127.0.0.1, a random port, a random token in the URL. The first SoPhi
 * process that needs it starts it and writes `server.json`; others reuse it while that process is alive.
 */
object ArtifactServer {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    /** [exportDir]: where exports from the page are saved; only a server this call starts takes it. */
    fun ensure(
        store: ArtifactStore,
        pid: Long = ProcessHandle.current().pid(),
        exportDir: Path = downloadsDir(),
        runsDir: Path = DEFAULT_RUNS_DIR,
    ): ServerHandle =
        store.locked(store.root) {
            val file = store.root.resolve("server.json")
            val info = runCatching { json.decodeFromString(ServerInfo.serializer(), Files.readString(file)) }.getOrNull()
            if (info != null && alive(info.pid) && healthy(info)) {
                return@locked ServerHandle(info.port, info.token, owned = false)
            }
            start(store, pid, exportDir, runsDir)
        }

    private fun alive(pid: Long) = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun healthy(info: ServerInfo): Boolean = runCatching {
        val c = URI("http://127.0.0.1:${info.port}/health?t=${info.token}").toURL()
            .openConnection(Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = 500
        c.readTimeout = 500
        try {
            c.responseCode == 200 && c.inputStream.readBytes().decodeToString() == "sophi-artifacts"
        } finally {
            c.disconnect()
        }
    }.getOrDefault(false)

    private fun start(store: ArtifactStore, pid: Long, exportDir: Path, runsDir: Path): ServerHandle {
        val token = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r, "sophi-artifacts-http").apply { isDaemon = true } }
        val port = server.address.port
        server.createContext("/") { ex -> ex.use { Routes(store, port, token, exportDir, runsDir).handle(it) } }
        // HttpServer's dispatcher thread inherits daemon-ness from the thread that starts it: start it from a daemon
        // thread so an open server never keeps the CLI from exiting.
        Thread { server.start() }.apply { isDaemon = true; start(); join() }

        val file = store.root.resolve("server.json")
        writeOwnerOnly(file, json.encodeToString(ServerInfo.serializer(), ServerInfo(port, token, pid)))
        val cleanup = {
            runCatching { if (Files.readString(file).contains(token)) Files.deleteIfExists(file) }
            Unit
        }
        val hook = Thread(cleanup)
        Runtime.getRuntime().addShutdownHook(hook)
        return ServerHandle(port, token, owned = true) {
            server.stop(0)
            cleanup()
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
}

/**
 * Writes [text] to [file] readable by its owner only: created 0600 on POSIX (macOS, Linux). On Windows the file sits in
 * the user profile, whose ACL already keeps other users out.
 */
internal fun writeOwnerOnly(file: Path, text: String, posix: Boolean = "posix" in file.fileSystem.supportedFileAttributeViews()) {
    if (posix) {
        Files.deleteIfExists(file)
        Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }
    Files.writeString(file, text)
}

private class Routes(
    private val store: ArtifactStore,
    private val port: Int,
    private val token: String,
    private val exportDir: Path,
    private val runsDir: Path,
) {
    private val id = "(art-[0-9a-f]{8})"
    private val viewer = Regex("^/a/$id$")
    private val api = Regex("^/api/$id$")
    private val apiVersion = Regex("^/api/$id/v$")
    private val apiRuns = Regex("^/api/$id/runs$")
    private val page = Regex("^/p/$id$")
    private val postRoute = Regex("^/api/$id(|/undo|/ask|/export)$")

    fun handle(ex: HttpExchange) {
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
        ex.responseHeaders.add("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.add("Cache-Control", "no-store")
        val host = ex.requestHeaders.getFirst("Host")
        if (host != "127.0.0.1:$port" && host != "localhost:$port") return send(ex, 421, "wrong host")
        val path = ex.requestURI.rawPath
        if (ex.requestMethod == "POST") return post(ex, path)
        if (ex.requestMethod != "GET") return send(ex, 405, "GET and POST only")

        if (path.startsWith("/static/")) {
            val name = path.removePrefix("/static/")
            val type = STATIC_FILES[name] ?: return send(ex, 404, "not found")
            val bytes = resource(name) ?: return send(ex, 404, "not found")
            return send(ex, 200, bytes, type)
        }

        val known = listOf(viewer, api, apiVersion, apiRuns, page).firstNotNullOfOrNull { it.matchEntire(path) }
        if (path != "/health" && known == null) return send(ex, 404, "not found")
        if (!tokenOk(ex)) return send(ex, 403, "forbidden")
        if (path == "/health") return send(ex, 200, "sophi-artifacts")

        val artifactId = known!!.groupValues[1]
        val meta = store.get(artifactId) ?: return send(ex, 404, "not found")
        when {
            viewer.matches(path) -> {
                ex.responseHeaders.add("Content-Security-Policy", VIEWER_CSP)
                send(ex, 200, resource("viewer.html") ?: return send(ex, 500, "viewer missing"), "text/html; charset=utf-8")
            }
            apiVersion.matches(path) -> send(ex, 200, """{"latest":${meta.latest}}""", "application/json")
            apiRuns.matches(path) -> {
                if (meta.kind != Kind.FLOW) return send(ex, 404, "not found")
                send(ex, 200, latestRun(artifactId).toString(), "application/json")
            }
            api.matches(path) -> {
                val v = store.latest(artifactId) ?: return send(ex, 404, "not found")
                val body = buildJsonObject {
                    put("meta", Json.encodeToJsonElement(dev.sophi.artifacts.ArtifactMeta.serializer(), meta))
                    put("version", v.n)
                    put("by", v.by.name.lowercase())
                    put("source", v.source)
                }
                send(ex, 200, body.toString(), "application/json")
            }
            else -> { // page
                if (meta.kind != Kind.PAGE) return send(ex, 404, "not found")
                if (ex.requestHeaders.getFirst("Sec-Fetch-Dest") != "iframe") return send(ex, 403, "frames only")
                val v = store.latest(artifactId) ?: return send(ex, 404, "not found")
                ex.responseHeaders.add("Content-Security-Policy", PAGE_CSP)
                send(ex, 200, v.source, "text/html; charset=utf-8")
            }
        }
    }

    /**
     * Saves from the page. Besides the token, a POST must come from the viewer's own origin as JSON: a form or a
     * fetch on another site can't send both, so another web page can't write here (CSRF).
     */
    private fun post(ex: HttpExchange, path: String) {
        val m = postRoute.matchEntire(path) ?: return send(ex, 404, "not found")
        if (!tokenOk(ex)) return send(ex, 403, "forbidden")
        val origin = ex.requestHeaders.getFirst("Origin")
        if (origin != "http://127.0.0.1:$port" && origin != "http://localhost:$port") return send(ex, 403, "wrong origin")
        if (m.groupValues[2] == "/export") return export(ex, m.groupValues[1])
        if (ex.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()?.lowercase() != "application/json") {
            return send(ex, 403, "JSON only")
        }
        val bytes = ex.requestBody.readNBytes(MAX_POST_BYTES + 1)
        if (bytes.size > MAX_POST_BYTES) {
            // Read the rest away (only a token holder gets here), so the client sees the 413 rather than a broken pipe.
            ex.requestBody.transferTo(java.io.OutputStream.nullOutputStream())
            return send(ex, 413, "too large")
        }
        val artifactId = m.groupValues[1]
        val meta = store.get(artifactId) ?: return send(ex, 404, "not found")
        if (meta.kind == Kind.PAGE) return send(ex, 405, "pages are read-only")
        val body = runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
            ?: return send(ex, 400, "bad JSON")
        when (m.groupValues[2]) {
            "/ask" -> ask(ex, meta, body)
            "/undo" -> {
                val v = try { store.undo(artifactId) } catch (_: IllegalStateException) {
                    return send(ex, 409, """{"error":"nothing to undo"}""", "application/json")
                }
                send(ex, 200, """{"latest":${v.n}}""", "application/json")
            }
            else -> {
                val base = (body["base"] as? JsonPrimitive)?.intOrNull ?: return send(ex, 400, "base is required")
                val source = body["source"] ?: return send(ex, 400, "source is required")
                // A stale base reloads the page whatever the edit, so say that first.
                if (base != meta.latest) return send(ex, 409, """{"latest":${meta.latest}}""", "application/json")
                when (val c = Kinds.check(meta.kind, source, store::find) { store.get(it)?.kind == Kind.DIAGRAM }) {
                    is Checked.Invalid -> send(ex, 422, buildJsonObject {
                        put("problems", JsonArray(c.problems.map { JsonPrimitive(it) }))
                    }.toString(), "application/json")
                    is Checked.Ok -> when (val r = store.save(artifactId, base, c.canonical, Author.YOU)) {
                        is SaveResult.Saved -> send(ex, 200, """{"latest":${r.n}}""", "application/json")
                        is SaveResult.Conflict -> send(ex, 409, """{"latest":${r.latest}}""", "application/json")
                    }
                }
            }
        }
    }

    /**
     * Saves a file the page made (SVG, PNG) in the export folder, never over an existing file. Each format has its own
     * content type, which a form or a plain cross-site fetch can't send.
     */
    private fun export(ex: HttpExchange, artifactId: String) {
        val format = query(ex, "format")
        val type = EXPORT_TYPES[format] ?: return send(ex, 400, "format must be one of ${EXPORT_TYPES.keys.joinToString()}")
        if (ex.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()?.lowercase() != type) return send(ex, 403, "$type only")
        val bytes = ex.requestBody.readNBytes(MAX_EXPORT_BYTES + 1)
        if (bytes.size > MAX_EXPORT_BYTES) {
            ex.requestBody.transferTo(java.io.OutputStream.nullOutputStream())
            return send(ex, 413, "too large")
        }
        val meta = store.get(artifactId) ?: return send(ex, 404, "not found")
        if (format !in KIND_EXPORTS[meta.kind].orEmpty()) return send(ex, 400, "a ${meta.kind.wire} doesn't export as $format")
        val file = if (format == "pptx") {
            pptx(ex, meta, bytes) ?: return
        } else if (format == "bpmn") {
            bpmn(ex, meta, bytes) ?: return
        } else if (meta.kind == Kind.SHEET) {
            // Made here from the saved sheet; the page sends nothing but the ask.
            val sheet = Kinds.sheet(store.latest(meta.id)?.source ?: return send(ex, 404, "not found"))
            if (format == "csv") saveExport(meta, "csv") { Files.write(it, toCsv(sheet), StandardOpenOption.CREATE_NEW) }
            else saveExport(meta, "xlsx") { target ->
                val tmp = Files.createTempFile(exportDir, ".sophi-", ".xlsx")
                try { toXlsx(sheet, tmp); Files.move(tmp, target) } finally { Files.deleteIfExists(tmp) }
            }
        } else {
            saveExport(meta, format!!) { Files.write(it, bytes, StandardOpenOption.CREATE_NEW) }
        }
        send(ex, 200, buildJsonObject { put("saved", file.toString()) }.toString(), "application/json")
    }

    /** A deck as PowerPoint, with `{"pngs": {"<diagram id>": "<base64 PNG>"}}` from the page for its diagram slides. */
    private fun pptx(ex: HttpExchange, meta: ArtifactMeta, body: ByteArray): Path? {
        fun problem(text: String): Path? {
            send(ex, 422, buildJsonObject { put("problems", JsonArray(listOf(JsonPrimitive(text)))) }.toString(), "application/json")
            return null
        }
        val deck = Kinds.deck(store.latest(meta.id)?.source ?: return problem("not found"))
        val pngs = runCatching { Json.parseToJsonElement(body.decodeToString()).jsonObject["pngs"]?.jsonObject.orEmpty() }
            .getOrElse { return problem("bad JSON") }
            .mapValues { (id, v) ->
                val png = runCatching { Base64.getDecoder().decode((v as JsonPrimitive).content) }.getOrNull()
                if (png == null || !png.copyOf(4).contentEquals(PNG_MAGIC)) return problem("the picture for $id is not a PNG")
                png
            }
        val ids = deck.slides.flatMap { listOfNotNull(it.diagram, it.chart) }.toSet()
        val diagrams = deck.slides.mapNotNull { it.diagram }.toSet().mapNotNull { id -> store.latest(id)?.let { id to Kinds.diagram(it.source) } }.toMap()
        return saveExport(meta, "pptx") { target ->
            val tmp = Files.createTempFile(exportDir, ".sophi-", ".pptx")
            try {
                toPptx(deck, pngs.filterKeys { it in ids }, tmp, diagrams)
                Files.move(tmp, target)
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
    }

    /** A flow as BPMN, drawn where the page shows its steps: `{"positions": {"<step>": {"x","y","w","h"}}}`, or laid out here. */
    private fun bpmn(ex: HttpExchange, meta: ArtifactMeta, body: ByteArray): Path? {
        val flow = Kinds.flow(store.latest(meta.id)?.source ?: return null.also { send(ex, 404, "not found") })
        val positions = runCatching {
            Json.parseToJsonElement(body.decodeToString()).jsonObject["positions"]?.jsonObject?.mapValues { (_, v) ->
                val o = v.jsonObject
                fun n(k: String) = (o[k] as JsonPrimitive).content.toDouble()
                Pos(n("x"), n("y"), n("w"), n("h"))
            }
        }.getOrElse {
            send(ex, 422, buildJsonObject { put("problems", JsonArray(listOf(JsonPrimitive("bad positions")))) }.toString(), "application/json")
            return null
        }
        val xml = toBpmn(flow, positions)
        return saveExport(meta, "bpmn") { Files.writeString(it, xml, StandardOpenOption.CREATE_NEW) }
    }

    /** The newest run of flow [flowId]: `{"run", "status", "steps": {"<step>": "<state>"}}`, or `{"run": null}`. */
    private fun latestRun(flowId: String): JsonObject {
        val runs = if (Files.isDirectory(runsDir)) Files.list(runsDir).use { s -> s.filter { it.fileName.toString().matches(Regex("^run-[0-9a-f]{8}\\.json$")) }.toList() } else emptyList()
        val latest = runs.mapNotNull { f -> runCatching { Json.parseToJsonElement(Files.readString(f)).jsonObject }.getOrNull() }
            .filter { (it["flowId"] as? JsonPrimitive)?.content == flowId }
            .maxByOrNull { (it["startedAtMs"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0 }
            ?: return buildJsonObject { put("run", kotlinx.serialization.json.JsonNull) }
        return buildJsonObject {
            put("run", latest["id"]!!)
            put("status", latest["status"]!!)
            put("steps", buildJsonObject {
                latest["results"]?.jsonObject?.forEach { (step, o) -> (o.jsonObject["status"] as? JsonPrimitive)?.let { put(step, it) } }
            })
        }
    }

    /** Writes into a free name in the export folder; a name taken meanwhile tries the next one. */
    private fun saveExport(meta: ArtifactMeta, ext: String, write: (Path) -> Unit): Path {
        Files.createDirectories(exportDir)
        while (true) {
            val file = freeFile(exportDir, fileBase(meta.title, meta.id), ext)
            try { write(file); return file } catch (_: FileAlreadyExistsException) { }
        }
    }

    private fun query(ex: HttpExchange, key: String): String? =
        ex.requestURI.rawQuery?.split('&')?.firstOrNull { it.startsWith("$key=") }?.removePrefix("$key=")

    /** The page names a verb and an item; the text is built here from the stored source, never by page code. */
    private fun ask(ex: HttpExchange, meta: ArtifactMeta, body: JsonObject) {
        fun problem(text: String) = send(ex, 422, buildJsonObject { put("problems", JsonArray(listOf(JsonPrimitive(text)))) }.toString(), "application/json")
        val verb = (body["verb"] as? JsonPrimitive)?.content ?: return problem("verb is required")
        val itemId = (body["itemId"] as? JsonPrimitive)?.content ?: return problem("itemId is required")
        val source = store.latest(meta.id)?.source ?: return send(ex, 404, "not found")
        val text = runCatching { askText(meta.kind, source, verb, itemId) }.getOrNull()
            ?: return problem("can't $verb item $itemId")
        val session = meta.sessionId ?: return send(ex, 200, """{"open":false}""", "application/json")
        val asks = Asks(store.root)
        asks.add(Ask(session, meta.id, meta.title, text, System.currentTimeMillis()))
        val answer = buildJsonObject {
            put("open", asks.isOpen(session))
            if (!asks.isOpen(session)) put("resume", "sophi --session $session")
        }
        send(ex, 200, answer.toString(), "application/json")
    }

    private fun tokenOk(ex: HttpExchange): Boolean {
        val given = query(ex, "t") ?: return false
        return MessageDigest.isEqual(given.toByteArray(), token.toByteArray())
    }

    private fun resource(name: String): ByteArray? =
        ArtifactServer::class.java.getResourceAsStream("/artifacts/web/$name")?.use { it.readBytes() }

    private fun send(ex: HttpExchange, status: Int, text: String, type: String = "text/plain; charset=utf-8") =
        send(ex, status, text.toByteArray(), if (type.contains("charset")) type else "$type; charset=utf-8")

    private fun send(ex: HttpExchange, status: Int, body: ByteArray, type: String) {
        ex.responseHeaders.set("Content-Type", type)
        ex.sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong())
        if (body.isNotEmpty()) ex.responseBody.use { it.write(body) }
    }
}
