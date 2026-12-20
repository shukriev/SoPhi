package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.session.UsageSource
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private class UsageProvider : LLMProvider {
    override val name = "fake"
    override suspend fun complete(request: CompletionRequest): LLMResponse = LLMResponse.Text("ok", TokenUsage(1000, 20, 400))
    override fun stream(request: CompletionRequest) = flow {
        emit(StreamEvent.Content("ok"))
        emit(StreamEvent.Usage(TokenUsage(10, 1)))
        emit(StreamEvent.Usage(TokenUsage(1000, 20, 400))) // cumulative: the last one counts
    }
}

/** `cloud`: $1 per 1M input, $2 per 1M output, $0.5 per 1M cache read. */
private val PRICED = ModelCatalog.parse("""{"anthropic":{"cloud":{"i":1,"p":2,"r":0.5}}}""")

private fun req(model: String) = CompletionRequest(listOf(Message(MessageRole.USER, "hi")), model = model)

class MeteredLedgerTest : FunSpec({
    test("a priced complete() writes one line with tokens, cost, session and source") {
        val ledger = UsageLedger(tempdir().toPath().resolve("usage.jsonl"))
        val m = MeteredProvider.wrap(UsageProvider(), "cloud", PRICED, priced = true, catalogProvider = null).also { it.ledger = ledger }
        runBlocking(SessionIdContext("s1") + UsageSource.SCHEDULE) { m.complete(req("cloud")) }
        val r = ledger.read().single()
        r.copy(ts = 0, ms = 0, usd = null) shouldBe UsageRecord(0, "s1", "cloud", "fake", 1000, 20, 400, null, 0, "schedule")
        r.usd!! shouldBe ((600 * 1 + 400 * 0.5 + 20 * 2) / 1e6 plusOrMinus 1e-12)
        m.meter.totalUsd shouldBe (r.usd!! plusOrMinus 1e-12)
    }

    test("a local stream() writes one line with the last usage, no cost, chat by default") {
        val ledger = UsageLedger(tempdir().toPath().resolve("usage.jsonl"))
        val m = MeteredProvider.wrap(UsageProvider(), "qwen", null, priced = false, catalogProvider = null).also { it.ledger = ledger }
        runBlocking { m.stream(req("qwen")).collect() }
        val r = ledger.read().single()
        r.copy(ts = 0, ms = 0) shouldBe UsageRecord(0, null, "qwen", "fake", 1000, 20, 400, null, 0, "chat")
    }

    test("no ledger, nothing written; the builder's usageLedger() turns it on") {
        val path = tempdir().toPath().resolve("usage.jsonl")
        val rt = RuntimeBuilder().apply {
            provider = UsageProvider(); contextWindowTokens(32_000); model = "qwen"; sessionsDir = tempdir().toPath(); usageLogPath = null
            usageLedger(UsageLedger(path))
        }.build()
        runBlocking { withContext(UsageSource.SUBAGENT) { rt.streamTurn(rt.sessionManager.create(), "hi") {} } }
        rt.close()
        UsageLedger(path).read().map { it.source }.toSet() shouldBe setOf("subagent")
    }
})
