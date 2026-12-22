package dev.sophi.core.privacy

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList

/** Records what it was sent; replies with [reply] chunks (echoing the placeholders the model saw). */
private class Recorder(val reply: (CompletionRequest) -> List<StreamEvent>) : LLMProvider {
    override val name = "fake"
    val sent = mutableListOf<CompletionRequest>()
    override suspend fun complete(request: CompletionRequest): LLMResponse {
        sent += request
        return LLMResponse.Text(reply(request).filterIsInstance<StreamEvent.Content>().joinToString("") { it.text }, TokenUsage(1, 1))
    }
    override fun stream(request: CompletionRequest): Flow<StreamEvent> {
        sent += request
        return flowOf(*reply(request).toTypedArray())
    }
}

private fun req(model: String, text: String) = CompletionRequest(
    messages = listOf(
        Message(MessageRole.USER, text),
        Message(MessageRole.ASSISTANT, "", toolCalls = listOf(ToolCall("1", "send", """{"to":"anna@example.com"}"""))),
        Message(MessageRole.TOOL, "sent to anna@example.com", toolCallId = "1", toolName = "send"),
    ),
    model = model,
    systemPrompt = "The user is anna@example.com, phone +359 888 123 456.",
)

class MaskingProviderTest : FunSpec({
    val cloud = { m: String -> m.startsWith("claude") }

    test("a cloud model sees placeholders; the reply comes back unmasked") {
        val inner = Recorder { listOf(StreamEvent.Content("I'll mail [EMAIL_1] and call [PHONE_1].")) }
        val p = MaskingProvider(inner, cloud)
        val r = p.complete(req("claude-x", "Mail anna@example.com about IBAN DE89 3704 0044 0532 0130 00"))
        val sent = inner.sent.single()
        sent.systemPrompt shouldBe "The user is [EMAIL_1], phone [PHONE_1]."
        sent.messages[0].content shouldBe "Mail [EMAIL_1] about IBAN [IBAN_1]"
        sent.messages[1].toolCalls!!.single().argumentsJson shouldBe """{"to":"[EMAIL_1]"}"""
        sent.messages[2].content shouldBe "sent to [EMAIL_1]"
        (r as LLMResponse.Text).content shouldBe "I'll mail anna@example.com and call +359 888 123 456."
    }

    test("a local model is never masked") {
        val inner = Recorder { listOf(StreamEvent.Content("ok")) }
        val request = req("qwen3:8b", "Mail anna@example.com")
        MaskingProvider(inner, cloud).stream(request).toList()
        inner.sent.single() shouldBe request
    }

    test("streamed placeholders split across chunks and tool-call args are restored") {
        val inner = Recorder {
            listOf(
                StreamEvent.Content("Writing to [EM"), StreamEvent.Content("AIL_1"), StreamEvent.Content("] now ["),
                StreamEvent.Reasoning("user [PHONE_1]"),
                StreamEvent.ToolCallsReady(listOf(ToolCall("2", "send", """{"to":"[EMAIL_1]"}"""))),
                StreamEvent.Usage(TokenUsage(1, 1)),
            )
        }
        val events = MaskingProvider(inner, cloud).stream(req("claude-x", "x")).toList()
        events.filterIsInstance<StreamEvent.Content>().joinToString("") { it.text } shouldBe "Writing to anna@example.com now ["
        events.filterIsInstance<StreamEvent.Reasoning>().joinToString("") { it.text } shouldBe "user +359 888 123 456"
        events.filterIsInstance<StreamEvent.ToolCallsReady>().single().calls.single().argumentsJson shouldBe """{"to":"anna@example.com"}"""
        // Held text is flushed before the tool calls, so order is kept.
        events.indexOfFirst { it is StreamEvent.ToolCallsReady } shouldBe events.indexOfLast { it is StreamEvent.Content } + 1
    }

    test("the same value keeps its placeholder across requests") {
        val inner = Recorder { listOf(StreamEvent.Content("ok")) }
        val p = MaskingProvider(inner, cloud)
        p.complete(req("claude-x", "a b@c.io"))
        p.complete(req("claude-x", "b@c.io again"))
        inner.sent[1].messages[0].content shouldBe "[EMAIL_2] again"
        inner.sent[1].systemPrompt!! shouldContain "[EMAIL_1]"
        inner.sent[1].systemPrompt!! shouldNotContain "anna"
    }

    test("isLocalBaseUrl: loopback, LAN and .local are local; anything else is cloud") {
        for (u in listOf("http://127.0.0.1:8080/v1", "http://localhost:1234/v1", "http://[::1]:11434/v1",
            "http://192.168.0.121:1234/v1", "http://10.0.0.5/v1", "http://172.20.1.1/v1", "http://mac-mini.local:1234/v1"))
            isLocalBaseUrl(u) shouldBe true
        for (u in listOf("https://api.openai.com/v1", "https://openrouter.ai/api/v1", "http://8.8.8.8/v1", "not a url"))
            isLocalBaseUrl(u) shouldBe false
    }
})
