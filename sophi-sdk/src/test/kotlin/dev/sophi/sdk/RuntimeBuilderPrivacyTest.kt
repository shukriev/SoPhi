package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking

/** Echoes the last user message it was sent. */
private class Echo : LLMProvider {
    val seen = mutableListOf<String>()
    override val name = "echo"
    override suspend fun complete(request: CompletionRequest): LLMResponse = LLMResponse.Text("", TokenUsage(1, 1))
    override fun stream(request: CompletionRequest) = flow {
        val last = request.messages.last().content
        seen += last
        emit(StreamEvent.Content("you said: $last"))
        emit(StreamEvent.Usage(TokenUsage(1, 1)))
    }
}

class RuntimeBuilderPrivacyTest : FunSpec({
    fun reply(model: String, p: Echo): String {
        val rt = RuntimeBuilder().apply {
            provider = p; contextWindowTokens(32_000); this.model = model; sessionsDir = tempdir().toPath(); usageLogPath = null
            maskPersonalData { it.startsWith("cloud") }
        }.build()
        val s = runBlocking { rt.streamTurn(rt.sessionManager.create(), "mail anna@example.com") {} }
        rt.close()
        return s.branch().last().content
    }

    test("a cloud model gets placeholders; the session keeps the real reply") {
        val p = Echo()
        reply("cloud-1", p) shouldBe "you said: mail anna@example.com"
        p.seen.single() shouldBe "mail [EMAIL_1]"
    }

    test("a local model is never masked") {
        val p = Echo()
        reply("qwen3:8b", p)
        p.seen.single() shouldBe "mail anna@example.com"
    }
})
