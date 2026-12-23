package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

private class Fake(override val name: String) : LLMProvider {
    val models = mutableListOf<String>()
    override suspend fun complete(request: CompletionRequest): LLMResponse {
        models += request.model
        return LLMResponse.Text("ok", usage = TokenUsage(1_000_000, 0))
    }
    override fun stream(request: CompletionRequest) = flowOf<StreamEvent>(StreamEvent.Content("ok"))
}

private fun priced(inUsd: Double) =
    ModelInfo("p", "m", null, null, inUsd, 0.0, null, tools = true, reasoning = false, vision = false, baseModel = null)

private fun req(model: String) = CompletionRequest(listOf(Message(MessageRole.USER, "hi")), model = model)

class MeteredProviderSwitchTest : FunSpec({
    test("a switch sends the start model's requests to the new provider as the new model, keeping the meter") {
        val a = Fake("a"); val b = Fake("b")
        val mp = MeteredProvider(a, CostMeter({ priced(1.0) }), "m1")
        runBlocking { mp.complete(req("m1")) }
        mp.meter.totalUsd shouldBe 1.0

        mp.switchProvider(b, "m2") { priced(2.0) }
        runBlocking { mp.complete(req("m1")) }

        b.models shouldBe listOf("m2")
        a.models shouldBe listOf("m1")
        mp.name shouldBe "b"
        mp.activeModel shouldBe "m2"
        mp.meter.totalUsd shouldBe 3.0
    }

    test("an unpriced lookup on the new endpoint adds nothing") {
        val mp = MeteredProvider(Fake("a"), CostMeter({ priced(1.0) }), "m1")
        mp.switchProvider(Fake("b"), "m2") { null }
        runBlocking { mp.complete(req("m1")) }
        mp.meter.totalUsd shouldBe 0.0
    }

    test("SophiRuntime.switchProvider updates model and window; needs a metered provider") {
        val rt = RuntimeBuilder().apply {
            provider = Fake("a"); contextWindowTokens(32_000); model = "m1"
            sessionsDir = kotlin.io.path.createTempDirectory(); usageLogPath = null
        }.build()
        val b = Fake("b")
        rt.switchProvider(b, "m2", 16_000) { null }
        rt.config.model shouldBe "m2"
        rt.contextWindowTokens shouldBe 16_000
        runBlocking { rt.provider!!.complete(req("m1")) }
        b.models shouldBe listOf("m2")
        rt.close()

        val bare = SophiRuntime(rt.agentLoop, rt.sessionManager, dev.sophi.extensions.PluginRegistry(), rt.config)
        shouldThrow<IllegalStateException> { bare.switchProvider(b, "m2", 16_000) { null } }
            .message shouldBe "this runtime has no metered provider"
    }
})
