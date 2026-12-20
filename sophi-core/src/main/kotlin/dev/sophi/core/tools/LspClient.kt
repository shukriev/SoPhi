package dev.sophi.core.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One LSP message body from [input] (`Content-Length` framing), or null at end of stream. */
internal fun readLspMessage(input: InputStream): String? {
    var length = -1
    while (true) {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) line.write(b)
        }
        val header = line.toString(Charsets.US_ASCII)
        if (header.isEmpty()) { if (length >= 0) break else continue }
        if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
    }
    return String(input.readNBytes(length).also { if (it.size < length) return null }, Charsets.UTF_8)
}

internal fun writeLspMessage(output: OutputStream, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    output.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
    output.write(bytes)
    output.flush()
}

/**
 * A JSON-RPC 2.0 client for a language server on [input]/[output] (its stdout/stdin). A daemon thread routes
 * responses to [request] callers, keeps each file's latest published diagnostics, and answers the server's own
 * requests (configuration: nulls, anything else: null) so it never stalls waiting for us. [onClose] stops the process.
 */
class LspClient(private val input: InputStream, private val output: OutputStream, private val onClose: () -> Unit = {}) : AutoCloseable {
    private val ids = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonElement>>()
    private val diagnostics = HashMap<String, JsonArray>()
    private val published = HashMap<String, Int>()
    private val lock = Object()
    @Volatile var alive = true; private set

    init {
        Thread({
            try {
                while (true) handle(Json.parseToJsonElement(readLspMessage(input) ?: break).jsonObject)
            } catch (_: Exception) {}
            alive = false
            pending.values.forEach { it.completeExceptionally(IOException("the language server stopped")) }
            synchronized(lock) { lock.notifyAll() }
        }, "sophi-lsp-reader").apply { isDaemon = true }.start()
    }

    private fun handle(msg: JsonObject) {
        val method = msg["method"]?.jsonPrimitive?.content
        val id = msg["id"]
        when {
            method == null && id != null -> pending.remove(id.jsonPrimitive.intOrNull)?.let { f ->
                msg["error"]?.let { f.completeExceptionally(IOException(it.jsonObject["message"]?.jsonPrimitive?.content ?: it.toString())) }
                    ?: f.complete(msg["result"] ?: JsonNull)
            }
            method == "textDocument/publishDiagnostics" -> msg["params"]?.jsonObject?.let { p ->
                val uri = p["uri"]!!.jsonPrimitive.content
                synchronized(lock) {
                    diagnostics[uri] = p["diagnostics"]?.jsonArray ?: JsonArray(emptyList())
                    published[uri] = (published[uri] ?: 0) + 1
                    lock.notifyAll()
                }
            }
            id != null -> {
                val result = if (method == "workspace/configuration")
                    JsonArray(List(msg["params"]?.jsonObject?.get("items")?.jsonArray?.size ?: 0) { JsonNull }) else JsonNull
                send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", result) })
            }
        }
    }

    private fun send(msg: JsonObject) = synchronized(output) { writeLspMessage(output, msg.toString()) }

    /** Blocks until the server answers [method]; throws on an error answer, a timeout or a dead server. */
    fun request(method: String, params: JsonElement, timeoutMs: Long = 30_000): JsonElement {
        if (!alive) throw IOException("the language server stopped")
        val id = ids.incrementAndGet()
        val f = CompletableFuture<JsonElement>().also { pending[id] = it }
        send(buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) })
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        finally { pending.remove(id) }
    }

    fun notify(method: String, params: JsonElement) =
        send(buildJsonObject { put("jsonrpc", "2.0"); put("method", method); put("params", params) })

    fun initialize(root: Path, timeoutMs: Long = 60_000) {
        request("initialize", buildJsonObject {
            put("processId", ProcessHandle.current().pid())
            put("rootUri", root.toUri().toString())
            putJsonArray("workspaceFolders") { add(buildJsonObject { put("uri", root.toUri().toString()); put("name", root.fileName?.toString() ?: "root") }) }
            putJsonObject("capabilities") {
                putJsonObject("workspace") { put("configuration", true); put("workspaceFolders", true) }
                putJsonObject("textDocument") {
                    putJsonObject("publishDiagnostics") {}
                    putJsonObject("hover") { putJsonArray("contentFormat") { add(JsonPrimitive("markdown")); add(JsonPrimitive("plaintext")) } }
                    putJsonObject("definition") { put("linkSupport", true) }
                    putJsonObject("references") {}
                    putJsonObject("synchronization") {}
                }
            }
        }, timeoutMs)
        notify("initialized", JsonObject(emptyMap()))
    }

    /** How many times diagnostics were published for [uri]; pass it to [awaitDiagnostics] to wait for the next. */
    fun publishCount(uri: String): Int = synchronized(lock) { published[uri] ?: 0 }

    /**
     * [uri]'s diagnostics once published after [since] and then quiet for [settleMs] (servers often publish an empty
     * set first and the real one a moment later), or the last ones (null: none ever) when [timeoutMs] passes.
     */
    fun awaitDiagnostics(uri: String, since: Int, timeoutMs: Long, settleMs: Long = 500): JsonArray? = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        fun waitWhile(until: Long, cond: () -> Boolean) {
            while (alive && cond()) { val left = minOf(until, deadline) - System.currentTimeMillis(); if (left <= 0) break; lock.wait(left) }
        }
        waitWhile(deadline) { (published[uri] ?: 0) <= since }
        var seen = published[uri] ?: 0
        while (seen > since) {
            waitWhile(System.currentTimeMillis() + settleMs) { (published[uri] ?: 0) == seen }
            val now = published[uri] ?: 0
            if (now == seen || System.currentTimeMillis() >= deadline) break
            seen = now
        }
        diagnostics[uri]
    }

    override fun close() {
        runCatching { if (alive) { request("shutdown", JsonNull, 2_000); notify("exit", JsonNull) } }
        runCatching { output.close() }
        onClose()
    }
}
