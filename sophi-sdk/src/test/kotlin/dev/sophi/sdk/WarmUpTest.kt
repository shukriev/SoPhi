package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import dev.sophi.extensions.AgentHook
import dev.sophi.extensions.ContextContributor
import dev.sophi.extensions.SophiPlugin
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
    fun runtime(p: LLMProvider, dir: java.nio.file.Path, plugin: SophiPlugin? = null) = RuntimeBuilder().apply {
        provider = p; contextWindowTokens(32_000); model = "test-model"; sessionsDir = dir
        systemPrompt = "You are SoPhi."
        plugin?.let { plugin(it) }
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

    test("a STABLE context contribution is in the warm-up's system prompt, same as the first real turn's") {
        val stablePlugin = object : SophiPlugin, ContextContributor {
            override val name = "name-ctx"
            override fun hooks() = emptyList<AgentHook>()
            override suspend fun contribute(sessionId: String, userInput: String) = "The user's name is Ada."
        }
        val p = Recording()
        val rt = runtime(p, tempdir().toPath(), stablePlugin)
        rt.warmUp() shouldBe true
        rt.turn(rt.newSession(), "hello")
        p.requests[0].systemPrompt!! shouldContain "The user's name is Ada."
        p.requests[0].systemPrompt shouldBe p.requests[1].systemPrompt
        rt.close()
    }

    test("a failing server makes warmUp false") {
        val rt = runtime(Recording(fail = true), tempdir().toPath())
        rt.warmUp() shouldBe false
        rt.close()
    }
})
