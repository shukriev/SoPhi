package dev.sophi.schedule.engine

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import java.net.InetSocketAddress
import java.util.concurrent.Executors

const val WEBHOOK_PATH_PREFIX = "/hooks/"
const val DEFAULT_WEBHOOK_PORT = 47615

/**
 * Local listener for webhook tasks (JDK HttpServer, no dependency). `POST /hooks/<pathToken>` with an HMAC-SHA256
 * signature header starts the task through [launch] and answers 202 at once; the run itself takes minutes.
 * Rejections are 405/404/413/401/429, each logged through [log] without the body or the signature.
 * [launch] is the seam a flow's message start (A5) plugs into later.
 */
class WebhookServer(
    private val store: TaskStore,
    private val secrets: WebhookSecrets,
    private val rateLimit: WebhookRateLimit,
    private val host: String = "127.0.0.1",
    port: Int = DEFAULT_WEBHOOK_PORT,
    private val maxBodyBytes: Int = 65_536,
    private val log: (String) -> Unit,
    private val launch: (taskId: String, body: String) -> Unit,
) {
    private val server: HttpServer = HttpServer.create(InetSocketAddress(host, port), 0).apply {
        createContext(WEBHOOK_PATH_PREFIX) { ex -> ex.use { handle(it) } }
        executor = Executors.newFixedThreadPool(2) { r -> Thread(r, "sophi-webhooks").apply { isDaemon = true } }
    }

    val address: InetSocketAddress get() = server.address
    val port: Int get() = server.address.port

    fun start() = server.start()
    fun stop() { server.stop(0); (server.executor as? java.util.concurrent.ExecutorService)?.shutdown() }

    private fun handle(ex: HttpExchange) {
        fun reply(code: Int, who: String? = null, why: String? = null) {
            if (why != null) log("webhook rejected ($code): ${who ?: "unknown path"} from ${ex.remoteAddress.address.hostAddress}: $why")
            ex.sendResponseHeaders(code, -1)
        }
        if (ex.requestMethod != "POST") return reply(405, why = "${ex.requestMethod} instead of POST")
        val token = ex.requestURI.path.removePrefix(WEBHOOK_PATH_PREFIX)
        val task = store.list().firstOrNull { it.enabled && (it.trigger as? Trigger.Webhook)?.pathToken == token }
            ?: return reply(404, why = "no enabled webhook task at this path")
        val body = ex.requestBody.readNBytes(maxBodyBytes + 1)
        if (body.size > maxBodyBytes) return reply(413, task.id, "body over $maxBodyBytes bytes")
        val signature = ex.requestHeaders.getFirst(GITHUB_SIGNATURE_HEADER) ?: ex.requestHeaders.getFirst(SOPHI_SIGNATURE_HEADER)
        if (!webhookSignatureValid(secrets.secretFor(task.id), body, signature)) {
            return reply(401, task.id, if (signature == null) "no signature header" else "bad signature")
        }
        if (!rateLimit.tryAcquire(task.id)) return reply(429, task.id, "over the rate limit")
        reply(202)
        launch(task.id, String(body, Charsets.UTF_8))
    }
}
