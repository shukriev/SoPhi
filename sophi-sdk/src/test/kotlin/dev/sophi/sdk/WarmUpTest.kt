package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private class Recording(val fail: Boolean = false) : LLMProvider {
    val requests = mutableListOf<CompletionRequest>()
    override val name = "recording"
    override suspend fun complete(request: CompletionRequest): LLMResponse = LLMResponse.Text("ok", TokenUsage(0, 0))
    override fun stream(request: CompletionRequest): Flow<StreamEvent> = flow {
        requests += request
        if (fail) error("HTTP 500")
        emit(StreamEvent.Content("ok"))
    }
}

class WarmUpTest : FunSpec({
    fun runtime(p: LLMProvider, dir: java.nio.file.Path) = RuntimeBuilder().apply {
        provider = p; contextWindowTokens(32_000); model = "test-model"; sessionsDir = dir
        systemPrompt = "You are SoPhi."
    }.build()

    test("warm-up sends the same system prompt and tools as a new chat's first request, and saves nothing") {
        val p = Recording()
        val dir = tempdir().toPath()
        val rt = runtime(p, dir)
        rt.warmUp() shouldBe true
        (dir.toFile().listFiles()?.size ?: 0) shouldBe 0
        val id = rt.newSession()
        rt.turn(id, "hello")
        val (warm, real) = p.requests.let { it[0] to it[1] }
        warm.maxTokens shouldBe 1
        warm.systemPrompt shouldBe real.systemPrompt
        warm.tools shouldBe real.tools
        warm.model shouldBe real.model
        warm.temperature shouldBe real.temperature
        rt.close()
    }

    test("a failing server makes warmUp false") {
        val rt = runtime(Recording(fail = true), tempdir().toPath())
        rt.warmUp() shouldBe false
        rt.close()
    }
})
