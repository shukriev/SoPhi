package dev.sophi.ai.providers

import com.sun.net.httpserver.HttpServer
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.ToolDefinition
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

private fun bodyServer(bodies: MutableList<String>): HttpServer {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/chat/completions") { ex ->
        val body = String(ex.requestBody.readAllBytes())
        bodies += body
        val json = if (body.contains("\"stream\":true"))
            "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
        else
            "{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}"
        ex.responseHeaders.add("Content-Type", if (body.contains("\"stream\":true")) "text/event-stream" else "application/json")
        val bytes = json.toByteArray()
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
    server.start()
    return server
}

private val tool = ToolDefinition("t", "d", """{"type":"object","properties":{}}""")
private fun req(withTools: Boolean) = CompletionRequest(
    messages = listOf(Message(MessageRole.USER, "hi")), model = "m", maxTokens = 20,
    tools = if (withTools) listOf(tool) else emptyList()
)

class OpenAICompatSlotTest : FunSpec({
    test("slotFor table") {
        val c = AtomicInteger()
        slotFor(true, 4, c) shouldBe 0
        listOf(1, 2, 3, 4).map { slotFor(false, 4, c) } shouldBe listOf(1, 2, 3, 1)
        slotFor(false, 1, c) shouldBe 0
        slotFor(true, null, c) shouldBe null
        slotFor(false, null, c) shouldBe null
    }

    fun run(pinned: Int?, withTools: Boolean, streaming: Boolean): String {
        val bodies = mutableListOf<String>()
        val server = bodyServer(bodies)
        try {
            val p = buildOpenAiCompatProvider(
                "http://127.0.0.1:${server.address.port}/v1", null, "m", maxRetries = 0, pinnedSlots = pinned
            )
            runBlocking {
                if (streaming) p.stream(req(withTools)).collect { } else p.complete(req(withTools))
            }
        } finally { server.stop(0) }
        return bodies.single()
    }

    test("maxTokens goes out as max_completion_tokens") {
        run(null, withTools = true, streaming = true) shouldContain "\"max_completion_tokens\":20"
    }
    test("a streamed request with tools goes to slot 0") {
        run(4, withTools = true, streaming = true) shouldContain "\"id_slot\":0"
    }
    test("a complete() without tools goes to slot 1") {
        run(4, withTools = false, streaming = false) shouldContain "\"id_slot\":1"
    }
    test("without pinnedSlots no body has id_slot") {
        run(null, true, true) shouldNotContain "id_slot"
        run(null, false, false) shouldNotContain "id_slot"
    }
})
