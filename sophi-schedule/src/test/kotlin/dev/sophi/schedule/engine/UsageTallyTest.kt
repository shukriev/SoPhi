package dev.sophi.schedule.engine

import dev.sophi.ai.api.BudgetExceededException
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.ModelUnavailableException
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.UnavailableProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

class UsageTallyTest : FunSpec({
    val req = CompletionRequest(messages = listOf(Message(MessageRole.USER, "hi")), model = "m")

    fun tally(delegate: LLMProvider, tokenCap: Long? = null, usdCap: Double? = null, usedTokens: Long = 0, usedUsd: Double = 0.0,
              price: ((String, TokenUsage) -> Double)? = null) = UsageTally(delegate, price, tokenCap, usdCap, usedTokens, usedUsd)

    test("adds up complete usage and the stream's last Usage event") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } returns LLMResponse.Text("x", TokenUsage(100, 20))
        every { p.stream(any()) } returns flowOf(StreamEvent.Usage(TokenUsage(5, 1)), StreamEvent.Content("y"), StreamEvent.Usage(TokenUsage(300, 40)))
        val t = tally(p)
        runBlocking { t.complete(req); t.stream(req).collect() }
        t.tokens shouldBe 120L + 340L
        t.spent shouldBe null
    }

    test("throws BudgetExceededException before a request once used plus this run reaches the token cap") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } returns LLMResponse.Text("x", TokenUsage(400, 100))
        val t = tally(p, tokenCap = 1_000, usedTokens = 500)
        runBlocking { t.complete(req) }
        shouldThrow<BudgetExceededException> { runBlocking { t.complete(req) } }.message shouldBe "token budget spent: 1000 of 1000 tokens"
        shouldThrow<BudgetExceededException> { runBlocking { t.stream(req).collect() } }
        coVerify(exactly = 1) { p.complete(any()) }
        t.spent shouldBe "token budget spent: 1000 of 1000 tokens"
    }

    test("a cost cap throws once used plus this run reaches it") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } returns LLMResponse.Text("x", TokenUsage(1, 1))
        val t = tally(p, usdCap = 0.10, usedUsd = 0.07, price = { _, _ -> 0.03 })
        runBlocking { t.complete(req) }
        shouldThrow<BudgetExceededException> { runBlocking { t.complete(req) } }.message shouldBe "cost budget spent: $0.10 of $0.10"
    }

    test("costUsd stays 0 with no price") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } returns LLMResponse.Text("x", TokenUsage(1_000_000, 1_000_000))
        val t = tally(p, usdCap = 0.10)
        runBlocking { repeat(3) { t.complete(req) } }
        t.costUsd shouldBe 0.0
        t.spent shouldBe null
    }

    test("prices with price when given") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } returns LLMResponse.Text("x", TokenUsage(1_000, 500))
        val seen = mutableListOf<String>()
        val t = tally(p, price = { model, u -> seen += model; (u.inputTokens + u.outputTokens) / 1e6 })
        runBlocking { t.complete(req); t.complete(req) }
        t.costUsd shouldBe (0.003 plusOrMinus 1e-12)
        seen shouldBe listOf("m", "m")
    }

    test("records a missing model server from the cause chain, and rethrows") {
        val t = tally(UnavailableProvider("no server"))
        shouldThrow<ModelUnavailableException> { runBlocking { t.complete(req) } }
        t.unavailable shouldBe "no server"
        val wrapped = mockk<LLMProvider>()
        every { wrapped.stream(any()) } throws IllegalStateException("stream failed", ModelUnavailableException("gone"))
        val t2 = tally(wrapped)
        shouldThrow<IllegalStateException> { runBlocking { t2.stream(req).collect() } }
        t2.unavailable shouldBe "gone"
    }

    test("concurrent requests are all counted") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } returns LLMResponse.Text("x", TokenUsage(1, 1))
        val t = tally(p)
        runBlocking(kotlinx.coroutines.Dispatchers.Default) { (1..500).map { async { t.complete(req) } }.awaitAll() }
        t.tokens shouldBe 1_000L
    }

    test("an exception from the collector does not set unavailable") {
        val p = mockk<LLMProvider>()
        every { p.stream(any()) } returns flowOf(StreamEvent.Content("x"), StreamEvent.Usage(TokenUsage(3, 4)))
        val t = tally(p)
        shouldThrow<IllegalStateException> {
            runBlocking { t.stream(req).collect { throw IllegalStateException("collector", ModelUnavailableException("not the delegate")) } }
        }
        t.unavailable shouldBe null
    }

    test("collecting the same flow twice counts each collection's own usage once") {
        val p = mockk<LLMProvider>()
        // The second collection reports no usage: it must not re-add the first one's.
        every { p.stream(any()) } returnsMany listOf(flowOf(StreamEvent.Usage(TokenUsage(3, 4))), flowOf(StreamEvent.Content("x")))
        val t = tally(p)
        val f = t.stream(req)
        runBlocking { f.collect(); f.collect() }
        t.tokens shouldBe 7L
    }
})
