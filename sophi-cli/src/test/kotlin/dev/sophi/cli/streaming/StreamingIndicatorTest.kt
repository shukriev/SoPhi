package dev.sophi.cli.streaming

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith

class StreamingIndicatorTest : FunSpec({
    test("renderSpinner shows frame, tokens and elapsed; a tool shows its summary") {
        val t0 = java.time.Instant.EPOCH
        StreamingIndicator.renderSpinner(StreamingPhase.Generating(312, 0, t0), 2, t0.plusMillis(4100)) shouldBe "⠹ Thinking · 312 tokens · 4.1s"
        StreamingIndicator.renderSpinner(StreamingPhase.ExecutingTool("bash", """{"command":"mvn verify"}""", t0), 2, t0.plusMillis(12300)) shouldBe
            "⠹ bash  mvn verify   12.3s"
    }

    test("renderSpinner for Generating includes token count and latency") {
        val phase = StreamingPhase.Generating(tokenCount = 5)
        Thread.sleep(50)
        val output = StreamingIndicator.renderSpinner(phase)
        output.shouldContain("Thinking")
        output.shouldContain("5")
        output.shouldContain("s")
    }

    test("renderSpinner for ExecutingTool includes tool name") {
        val phase = StreamingPhase.ExecutingTool(toolName = "read_file")
        val output = StreamingIndicator.renderSpinner(phase)
        output.shouldContain("read_file")
    }

    test("spinner animation cycles through frames") {
        val frames = StreamingIndicator.getAnimationFrames()
        frames.size shouldBe 10
    }

    test("renderError shows error state with token count") {
        val phase = StreamingPhase.Generating(tokenCount = 3)
        Thread.sleep(20)
        val output = StreamingIndicator.renderError(phase, 3)
        output.shouldStartWith("✗ Generation failed (")
        output.shouldContain("3 tokens")
    }

    test("a tool spinner's argument is cut so the whole visible line fits the width") {
        val old = dev.sophi.cli.palette
        dev.sophi.cli.palette = dev.sophi.cli.Palette(dev.sophi.cli.Palette.Level.TRUECOLOR)
        try {
            val t0 = java.time.Instant.EPOCH
            val line = StreamingIndicator.renderSpinner(
                StreamingPhase.ExecutingTool("bash", """{"command":"${"x".repeat(200)}"}""", t0), 0, t0.plusMillis(1500), width = 40)
            dev.sophi.cli.plainWidth(line) shouldBe 40
            line shouldContain "…"
        } finally { dev.sophi.cli.palette = old }
    }
})
