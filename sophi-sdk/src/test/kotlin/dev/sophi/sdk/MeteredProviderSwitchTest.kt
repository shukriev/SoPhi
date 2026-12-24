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
import io.kotest.matchers.collections.shouldHaveSize
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private class Fake(override val name: String, val gate: CompletableDeferred<Unit>? = null) : LLMProvider {
    val models = mutableListOf<String>()
    val entered = CompletableDeferred<Unit>()
    override suspend fun complete(request: CompletionRequest): LLMResponse {
        models += request.model
        entered.complete(Unit)
        gate?.await()
        return LLMResponse.Text("ok", usage = TokenUsage(1_000_000, 0))
    }
    override fun stream(request: CompletionRequest) = flow<StreamEvent> {
        models += request.model
        emit(StreamEvent.Content("ok"))
        entered.complete(Unit)
        gate?.await()
        emit(StreamEvent.Usage(TokenUsage(1_000_000, 0)))
    }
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

    test("a request in flight across a switch is priced and named as the endpoint it ran on") {
        val gate = CompletableDeferred<Unit>()
        val a = Fake("a", gate)
        val ledger = UsageLedger(kotlin.io.path.createTempDirectory().resolve("usage.jsonl"))
        val mp = MeteredProvider(a, CostMeter({ priced(1.0) }), "m1").also { it.ledger = ledger }
        runBlocking {
            val call = async(Dispatchers.Default) { mp.complete(req("m1")) }
            a.entered.await()
            mp.switchProvider(Fake("b"), "m2") { priced(7.0) }
            gate.complete(Unit)
            call.await()
        }
        mp.meter.totalUsd shouldBe 1.0
        ledger.read().single().let { (it.provider to it.model) shouldBe ("a" to "m1") }
    }

    test("a stream in flight across a switch is priced and named as the endpoint it ran on") {
        val gate = CompletableDeferred<Unit>()
        val a = Fake("a", gate)
        val ledger = UsageLedger(kotlin.io.path.createTempDirectory().resolve("usage.jsonl"))
        val mp = MeteredProvider(a, CostMeter({ priced(1.0) }), "m1").also { it.ledger = ledger }
        runBlocking {
            val call = async(Dispatchers.Default) { mp.stream(req("m1")).toList() }
            a.entered.await()
            mp.switchProvider(Fake("b"), "m2") { priced(7.0) }
            gate.complete(Unit)
            call.await()
        }
        mp.meter.totalUsd shouldBe 1.0
        ledger.read().single().provider shouldBe "a"
    }

    test("a switch drops fallbacks that meant the old server and keeps ones with their own provider") {
        val own = Fake("own")
        val mp = MeteredProvider(Fake("a"), CostMeter({ null }), "m1")
        mp.fallbacks = listOf(FallbackModel("same-server", 8_000), FallbackModel("other", 8_000, own))
        mp.switchProvider(Fake("b"), "m2") { null }
        mp.fallbacks.map { it.model } shouldBe listOf("other")
    }

    test("a turn whose fallback a switch removed continues on the new endpoint as its model") {
        val down = object : LLMProvider {
            override val name = "a"
            override suspend fun complete(request: CompletionRequest) =
                LLMResponse.Error("failed", IllegalStateException("LLM stream error", java.net.ConnectException("Connection refused")))
            override fun stream(request: CompletionRequest) = flow<StreamEvent> { }
        }
        val b = Fake("b")
        val mp = MeteredProvider(down, CostMeter({ null }), "m1")
        mp.fallbacks = listOf(FallbackModel("same", 8_000))
        val turn = FallbackTurn { mp.switchProvider(b, "m2") { null } } // the switch lands as the turn moves to its fallback
        runBlocking { withContext(turn) { mp.complete(req("m1")) } }
        b.models shouldBe listOf("m2")
    }
})
