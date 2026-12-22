package dev.sophi.artifacts.server

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Kind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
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

/** Files under `artifacts/web/` the server hands out at `/static/<name>`; nothing else. */
val STATIC_FILES: Map<String, String> = mapOf(
    "viewer.css" to "text/css; charset=utf-8",
    "viewer.js" to "text/javascript; charset=utf-8",
    "diagram.js" to "text/javascript; charset=utf-8",
    "deck.js" to "text/javascript; charset=utf-8",
    "vendor/dagre.min.js" to "text/javascript; charset=utf-8",
)

/**
 * A small local server for the artifact viewer: 127.0.0.1, a random port, a random token in the URL. The first SoPhi
 * process that needs it starts it and writes `server.json`; others reuse it while that process is alive.
 */
object ArtifactServer {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    fun ensure(store: ArtifactStore, pid: Long = ProcessHandle.current().pid()): ServerHandle =
        store.locked(store.root) {
            val file = store.root.resolve("server.json")
            val info = runCatching { json.decodeFromString(ServerInfo.serializer(), Files.readString(file)) }.getOrNull()
            if (info != null && alive(info.pid) && healthy(info)) {
                return@locked ServerHandle(info.port, info.token, owned = false)
            }
            start(store, pid)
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

    private fun start(store: ArtifactStore, pid: Long): ServerHandle {
        val token = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool { r -> Thread(r, "sophi-artifacts-http").apply { isDaemon = true } }
        val port = server.address.port
        server.createContext("/") { ex -> ex.use { Routes(store, port, token).handle(it) } }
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

private class Routes(private val store: ArtifactStore, private val port: Int, private val token: String) {
    private val id = "(art-[0-9a-f]{8})"
    private val viewer = Regex("^/a/$id$")
    private val api = Regex("^/api/$id$")
    private val apiVersion = Regex("^/api/$id/v$")
    private val page = Regex("^/p/$id$")

    fun handle(ex: HttpExchange) {
        ex.responseHeaders.add("Referrer-Policy", "no-referrer")
        ex.responseHeaders.add("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.add("Cache-Control", "no-store")
        val host = ex.requestHeaders.getFirst("Host")
        if (host != "127.0.0.1:$port" && host != "localhost:$port") return send(ex, 421, "wrong host")
        if (ex.requestMethod != "GET") return send(ex, 405, "GET only")
        val path = ex.requestURI.rawPath

        if (path.startsWith("/static/")) {
            val name = path.removePrefix("/static/")
            val type = STATIC_FILES[name] ?: return send(ex, 404, "not found")
            val bytes = resource(name) ?: return send(ex, 404, "not found")
            return send(ex, 200, bytes, type)
        }

        val known = listOf(viewer, api, apiVersion, page).firstNotNullOfOrNull { it.matchEntire(path) }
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
            api.matches(path) -> {
                val v = store.latest(artifactId) ?: return send(ex, 404, "not found")
                val body = buildJsonObject {
                    put("meta", Json.encodeToJsonElement(dev.sophi.artifacts.ArtifactMeta.serializer(), meta))
                    put("version", v.n)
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

    private fun tokenOk(ex: HttpExchange): Boolean {
        val given = ex.requestURI.rawQuery?.split('&')?.firstOrNull { it.startsWith("t=") }?.removePrefix("t=") ?: return false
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
