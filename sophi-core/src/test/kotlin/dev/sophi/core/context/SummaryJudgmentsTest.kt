package dev.sophi.core.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.system1.Judgments
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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

    test("loop-summarise render matches golden") {
        golden("loop-summarise.txt", LoopSummariseJudgment.render(fixture, "m").toString())
    }

    test("the specs carry their own judgment tags") {
        CompactorJudgment.name shouldBe Judgments.COMPACTOR
        LoopSummariseJudgment.render(fixture, "m").judgment shouldBe Judgments.LOOP_SUMMARISE
    }

    test("render is what production sends") {
        val sent = slot<CompletionRequest>()
        val provider = mockk<LLMProvider>()
        coEvery { provider.complete(capture(sent)) } returns LLMResponse.Text("## Goal\nx", TokenUsage(1, 1))
        val transcript = "USER: Fix the build\nASSISTANT: B.kt had a typo\nTOOL: edit ok"
        Summariser(provider, CompactionMode.STRUCTURED, 32_000, Judgments.COMPACTOR)
            .summarise(transcript, WorkingSet(emptyList(), emptyList(), emptyList(), emptyList()), "m")
        sent.captured shouldBe CompactorJudgment.render(fixture, "m")
    }

    test("parse rejects what production rejects") {
        CompactorJudgment.parse("") shouldBe null
        LoopSummariseJudgment.parse("  \n") shouldBe null
    }

    test("parse gives the assembled summary production keeps") {
        val out = CompactorJudgment.parse("## Goal\nFix the build")!!
        out shouldContain "\"summary\":\"## Goal\\nFix the build\\n\\n## Decisions & findings\\n(not stated)"
    }
})
