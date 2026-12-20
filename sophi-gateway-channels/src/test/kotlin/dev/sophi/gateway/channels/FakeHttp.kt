package dev.sophi.gateway.channels

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** A local HTTP server standing in for a chat service's API: every call is recorded, [answer] decides the reply. */
class FakeHttp(var answer: (path: String, body: String) -> Pair<Int, ByteArray>) : AutoCloseable {
    data class Call(val path: String, val body: String, val auth: String?)
    val calls = CopyOnWriteArrayList<Call>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            val path = ex.requestURI.path
            calls += Call(path, body, ex.requestHeaders.getFirst("Authorization"))
            val (code, bytes) = runCatching { answer(path, body) }.getOrElse { 500 to "{}".toByteArray() }
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        executor = java.util.concurrent.Executors.newCachedThreadPool()
        start()
    }
    val base = "http://127.0.0.1:${server.address.port}"
    fun paths() = calls.map { it.path }
    override fun close() = server.stop(0)
}

fun ok(json: String) = 200 to json.toByteArray()
