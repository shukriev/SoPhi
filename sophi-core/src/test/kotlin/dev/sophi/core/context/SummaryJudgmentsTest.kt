package dev.sophi.core.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.system1.Judgments
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import java.nio.file.Files
import java.nio.file.Path

/** Golden files pin the production request: regenerate only on purpose, with GOLDEN_WRITE=1. */
private fun golden(name: String, actual: String) {
    val path = Path.of("src/test/resources/golden/$name")
    if (System.getenv("GOLDEN_WRITE") == "1") {
        Files.createDirectories(path.parent)
        Files.writeString(path, actual)
    }
    actual shouldBe Files.readString(path)
}

class SummaryJudgmentsTest : FunSpec({
    val fixture = """{"messages":[{"role":"user","content":"Fix the build"},
        {"role":"assistant","content":"B.kt had a typo"},{"role":"tool","content":"edit ok"}]}"""

    test("compactor render matches golden") {
        golden("compactor.txt", CompactorJudgment.render(fixture, "m").toString())
    }

    val loopFixture = """{"previousSummary":"## Goal\nFix the build",
        "messages":[{"role":"assistant","content":"","toolCalls":[{"name":"edit_file","arguments":"{\"path\":\"B.kt\"}"}]},
        {"role":"tool","content":"edit ok"}]}"""

    test("loop-summarise render matches golden") {
        golden("loop-summarise.txt", LoopSummariseJudgment.render(loopFixture, "m").toString())
    }

    test("the specs carry their own judgment tags") {
        CompactorJudgment.name shouldBe Judgments.COMPACTOR
        LoopSummariseJudgment.render(loopFixture, "m").judgment shouldBe Judgments.LOOP_SUMMARISE
    }

    test("render is what a runtime's ContextCompactor sends at the spec window") {
        val sent = slot<CompletionRequest>()
        val provider = mockk<LLMProvider>()
        coEvery { provider.complete(capture(sent)) } returns LLMResponse.Text("## Goal\nx", TokenUsage(1, 1))
        // As RuntimeBuilder wires it, with the bench runtime's window.
        val compactor = ContextCompactor(provider, Summariser(provider, DEFAULT_COMPACTION_MODE, SPEC_WINDOW_TOKENS, Judgments.COMPACTOR))
        val session = AgentSession(id = "s").apply {
            append(EntryRole.USER, "Fix the build"); append(EntryRole.ASSISTANT, "B.kt had a typo")
            repeat(2) { append(EntryRole.USER, "more"); append(EntryRole.ASSISTANT, "ok") }
        }
        compactor.compact(session, AgentConfig(model = "m"))
        val input = """{"messages":[{"role":"user","content":"Fix the build"},{"role":"assistant","content":"B.kt had a typo"}]}"""
        sent.captured shouldBe CompactorJudgment.render(input, "m")
    }

    test("the specs render at the bench window") {
        SPEC_WINDOW_TOKENS shouldBe 32_768
        CompactorJudgment.render(fixture, "m").maxTokens shouldBe summaryBudget(DEFAULT_COMPACTION_MODE, 32_768)
        LoopSummariseJudgment.render(fixture, "m").maxTokens shouldBe summaryBudget(DEFAULT_COMPACTION_MODE, 32_768)
    }

    test("parse rejects what production rejects") {
        CompactorJudgment.parse("") shouldBe null
        LoopSummariseJudgment.parse("  \n") shouldBe null
    }

    test("parse gives the model's sections as production places them, without the code-derived ones") {
        CompactorJudgment.parse("## Goal\nFix the build\n## Open items\nrerun") shouldBe
            """{"summary":"## Goal\nFix the build\n\n## Decisions & findings\n(not stated)\n\n## Errors & attempts\n(not stated)\n\n## Open items\nrerun"}"""
    }
})
