package dev.sophi.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.system1.Judgments
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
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

class ContextSummaryJudgmentTest : FunSpec({
    val input = """{"path":"src/Hello.kt","content":"fun hello() = println(\"hi\")"}"""

    test("context-summary render matches golden and carries production settings") {
        val req = ContextSummaryJudgment.render(input, "m")
        golden("context-summary.txt", req.toString())
        req.maxTokens shouldBe 160
        req.temperature shouldBe 0.2
        req.reasoningEffort shouldBe "none"
        req.judgment shouldBe Judgments.CONTEXT_SUMMARY
    }

    test("contextSummaryRenderIsWhatProductionSends") {
        var sent: CompletionRequest? = null
        val provider = object : LLMProvider {
            override val name = "recording"
            override suspend fun complete(request: CompletionRequest): LLMResponse {
                sent = request
                return LLMResponse.Text("Prints a greeting.", TokenUsage(1, 1))
            }
            override fun stream(request: CompletionRequest) = error("not used")
        }
        FileSummariser(provider, "m").summarise("src/Hello.kt", "fun hello() = println(\"hi\")")
        sent shouldBe ContextSummaryJudgment.render(input, "m")
    }

    test("parse rejects what production rejects") {
        ContextSummaryJudgment.parse("") shouldBe null
        ContextSummaryJudgment.parse("<think>hmm</think>") shouldBe null
    }

    test("parse strips thinking and wraps the kept text") {
        ContextSummaryJudgment.parse("<think>x</think>Prints a greeting.") shouldBe """{"summary":"Prints a greeting."}"""
    }
})
