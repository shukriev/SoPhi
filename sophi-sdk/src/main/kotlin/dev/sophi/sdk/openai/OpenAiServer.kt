package dev.sophi.sdk.openai

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.sophi.sdk.ExperimentalSophiApi
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The local bearer token OpenAI clients send; made on first start. */
@ExperimentalSophiApi
public object OpenAiToken {
    public val DEFAULT_PATH: Path = Path.of(System.getProperty("user.home"), ".sophi", "openai-token")

    /**
     * The token in [path], made first (32 random bytes, base64url) when there is none. Owner-only (600) where the
     * file system has POSIX permissions (macOS, Linux); on Windows the user's profile ACL already keeps it theirs.
     */
    public fun loadOrCreate(path: Path = DEFAULT_PATH): String {
        if (path.exists()) path.readText().trim().takeIf { it.isNotEmpty() }?.let { return it }
        Files.createDirectories(path.toAbsolutePath().parent)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        if (!path.exists()) {
            if ("posix" in path.fileSystem.supportedFileAttributeViews())
                Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            else Files.createFile(path)
        }
        path.writeText(token)
        return token
    }
}

/**
 * [api] over HTTP at `/v1` with the JDK's own server (every OS, no dependency). Every route needs
 * `Authorization: Bearer [token]`. Binds [host] (loopback by default); [port] 0 picks a free one.
 */
@ExperimentalSophiApi
public class OpenAiServer(
    private val api: OpenAiApi,
    private val token: String,
    host: String = "127.0.0.1",
    port: Int = DEFAULT_PORT,
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(host, port), 0)

    /** e.g. `http://127.0.0.1:8484/v1`, what an OpenAI client takes as its base URL. */
    public val baseUrl: String get() = "http://${server.address.hostString}:${server.address.port}/v1"

    public fun start(): OpenAiServer {
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/v1/") { ex -> ex.use { handle(it) } }
        server.start()
        return this
    }

    override fun close(): Unit = server.stop(0)

    private fun handle(ex: HttpExchange) {
        val sent = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.trim().orEmpty()
        if (!MessageDigest.isEqual(sent.toByteArray(), token.toByteArray()))
            return ex.json(401, errorJson("Missing or wrong API key: send the token from ${OpenAiToken.DEFAULT_PATH} as a Bearer token", "invalid_request_error", "invalid_api_key"))
        when ("${ex.requestMethod} ${ex.requestURI.path.trimEnd('/')}") {
            "GET /v1/models" -> ex.json(200, api.models())
            "POST /v1/chat/completions" -> runBlocking {
                val chat = try {
                    api.start(ex.requestBody.readAllBytes().decodeToString(), ex.requestHeaders.getFirst(OPENAI_SESSION_HEADER))
                } catch (e: OpenAiError) { return@runBlocking ex.json(e.status, e.json()) }
                ex.responseHeaders.add(OPENAI_SESSION_HEADER, chat.sessionId)
                if (!chat.stream) {
                    val body = try { chat.complete() } catch (e: OpenAiError) { return@runBlocking ex.json(e.status, e.json()) }
                    return@runBlocking ex.json(200, body)
                }
                ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                ex.responseHeaders.add("Cache-Control", "no-cache")
                ex.sendResponseHeaders(200, 0)
                chat.stream { frame -> ex.responseBody.write(frame.toByteArray()); ex.responseBody.flush() }
            }
            else -> ex.json(404, errorJson("Unknown route ${ex.requestMethod} ${ex.requestURI.path}", "invalid_request_error"))
        }
    }

    private fun HttpExchange.json(status: Int, body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    public companion object {
        public const val DEFAULT_PORT: Int = 8484
    }
}
