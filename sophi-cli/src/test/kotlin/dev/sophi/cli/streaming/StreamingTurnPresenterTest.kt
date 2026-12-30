package dev.sophi.cli.streaming

import dev.sophi.cli.toolRow
import dev.sophi.cli.withDslPalette
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.shouldNotBe
import dev.sophi.core.agent.TurnEvent
import java.time.Instant
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf

class StreamingTurnPresenterTest : FunSpec({
    test("a parallel tool's line waits until the question is answered") {
        val p = StreamingTurnPresenter()
        p.feed(TurnEvent.ToolCallStarted("ask_user", "{}"))
        p.feed(TurnEvent.ToolCallStarted("bash", "{}"))
        p.feed(TurnEvent.ToolCallFinished("bash", "ok")) shouldBe null
        val after = p.feed(TurnEvent.ToolCallFinished("ask_user", "User chose A"))
        after.shouldBeInstanceOf<StreamingTurnPresenter.Rendered.ToolLine>()
        after.text shouldContain "bash"
        after.text shouldContain "ask_user"
    }

    test("a reasoning stretch closes at the first token or tool call and prints one thought line") {
        var t = Instant.EPOCH
        val p = StreamingTurnPresenter(now = { t })
        p.feed(TurnEvent.ReasoningToken("a")); t = t.plusMillis(2400); p.feed(TurnEvent.ReasoningToken("b"))
        t = t.plusMillis(9000) // waiting before the tool call is not counted
        (p.feed(TurnEvent.ToolCallStarted("grep", """{"pattern":"x"}""")) as StreamingTurnPresenter.Rendered.ToolLine).text shouldBe
            "◇ Thought for 2.4s · Ctrl+O to read it"
        p.feed(TurnEvent.ReasoningToken("c"))
        (p.feed(TurnEvent.Token("hi")) as StreamingTurnPresenter.Rendered.ToolLine).text shouldBe "◇ Thought for 0.0s"
        p.reasoningText() shouldBe "ab\n\nc"
        p.flushThought() shouldBe null
    }

    test("a stretch still open at the end is flushed by flushThought") {
        val p = StreamingTurnPresenter(now = { Instant.EPOCH })
        p.feed(TurnEvent.ReasoningToken("a"))
        p.flushThought() shouldBe "◇ Thought for 0.0s · Ctrl+O to read it"
    }

    test("ToolCallFinished renders a toolRow with its duration") {
        val p = StreamingTurnPresenter()
        p.feed(TurnEvent.ToolCallStarted("bash", """{"command":"ls"}"""))
        (p.feed(TurnEvent.ToolCallFinished("bash", "a.kt", false, 100, """{"command":"ls"}""")) as StreamingTurnPresenter.Rendered.ToolLine).text shouldBe
            toolRow("bash", """{"command":"ls"}""", "a.kt", false, 100, width = 112)
    }

    test("a switch to a fallback model prints one line saying why") {
        val line = StreamingTurnPresenter().feed(TurnEvent.ModelFallback("a", "b", "the server isn't answering"))
        line shouldBe StreamingTurnPresenter.Rendered.ToolLine("↪ switched to b: a is unavailable (the server isn't answering)")
    }

    test("a prompt leak prints one warning line") {
        StreamingTurnPresenter().feed(TurnEvent.PromptLeak(42)) shouldBe
            StreamingTurnPresenter.Rendered.ToolLine("⚠ this reply repeats 42 words of SoPhi's instructions word for word")
    }

    test("ask_user pauses the live region like a confirmation until it finishes") {
        val p = StreamingTurnPresenter()
        p.feed(TurnEvent.ToolCallStarted("ask_user", "{}"))
        p.confirmationPending shouldBe true
        p.feed(TurnEvent.ToolCallFinished("ask_user", "User chose A"))
        p.confirmationPending shouldBe false
        p.feed(TurnEvent.ToolCallStarted("bash", "{}"))
        p.confirmationPending shouldBe false
    }

    test("Token events accumulate into finalText with no Rendered signal") {
        val presenter = StreamingTurnPresenter()
        presenter.feed(TurnEvent.Token("Hello")) shouldBe null
        presenter.feed(TurnEvent.Token(" World")) shouldBe null
        presenter.finalText() shouldBe "Hello World"
    }

    test("ReasoningToken events accumulate into reasoningText") {
        val presenter = StreamingTurnPresenter()
        presenter.feed(TurnEvent.ReasoningToken("thinking"))
        presenter.reasoningText() shouldBe "thinking"
    }

    test("reasoningText is null when nothing was fed") {
        StreamingTurnPresenter().reasoningText() shouldBe null
    }

    test("ConfirmationStarted sets confirmationPending and signals Cleared") {
        val presenter = StreamingTurnPresenter()
        presenter.feed(TurnEvent.ConfirmationStarted(listOf("bash"))) shouldBe StreamingTurnPresenter.Rendered.Cleared
        presenter.confirmationPending shouldBe true
    }

    test("ConfirmationFinished clears confirmationPending and signals Redraw") {
        val presenter = StreamingTurnPresenter()
        presenter.feed(TurnEvent.ConfirmationStarted(listOf("bash")))
        presenter.feed(TurnEvent.ConfirmationFinished) shouldBe StreamingTurnPresenter.Rendered.Redraw
        presenter.confirmationPending shouldBe false
    }

    test("ToolCallFinished returns a rendered tool-call line") {
        val presenter = StreamingTurnPresenter()
        presenter.feed(TurnEvent.ToolCallStarted("grep", "{\"pattern\":\"foo\"}"))
        val rendered = presenter.feed(TurnEvent.ToolCallFinished("grep", "match found", isError = false, durationMillis = 5))
        rendered.shouldBeInstanceOf<StreamingTurnPresenter.Rendered.ToolLine>()
        (rendered as StreamingTurnPresenter.Rendered.ToolLine).text.shouldContain("grep")
    }

    test("toggleTokenView flips the token-view state used by renderFrame") {
        val presenter = StreamingTurnPresenter()
        presenter.feed(TurnEvent.Token("x"))
        val before = presenter.renderFrame()
        presenter.toggleTokenView()
        val after = presenter.renderFrame()
        (before == after) shouldBe false
    }

    test("no octopus when off, in token view, or narrow") {
        fun blocks(frame: String) = frame.any { it in "▀▄█" }
        withDslPalette {
            val off = StreamingTurnPresenter(width = { 112 })
            off.feed(TurnEvent.ToolCallStarted("read_file", "{}"))
            blocks(off.renderFrame()) shouldBe false
            off.renderFrame().lines().size shouldBe 1

            val on = StreamingTurnPresenter(width = { 112 }, octopus = true)
            on.feed(TurnEvent.ToolCallStarted("read_file", "{}"))
            blocks(on.renderFrame()) shouldBe true

            val tokens = StreamingTurnPresenter(width = { 112 }, octopus = true)
            tokens.feed(TurnEvent.Token("hi"))
            tokens.toggleTokenView()
            blocks(tokens.renderFrame()) shouldBe false

            val narrow = StreamingTurnPresenter(width = { 50 }, octopus = true)
            narrow.feed(TurnEvent.ToolCallStarted("read_file", "{}"))
            blocks(narrow.renderFrame()) shouldBe false
        }
    }

    test("the octopus follows the clock, not the redraws") {
        withDslPalette {
            var t = Instant.EPOCH
            val p = StreamingTurnPresenter(now = { t }, width = { 112 }, octopus = true)
            p.feed(TurnEvent.ToolCallStarted("bash", "{}"))
            val octo = { p.renderFrame().lines().take(5).map { it.substringBefore("\uE002") } }
            val a = octo()
            octo() shouldBe a
            t = t.plusMillis(100)
            octo() shouldNotBe a
        }
    }

    test("a long tool name never pushes a line past the window") {
        withDslPalette {
            val p = StreamingTurnPresenter(width = { 60 }, octopus = true)
            p.feed(TurnEvent.ToolCallStarted("github__list_pull_request_review_comments_for_a_repository", """{"path":"a.kt"}"""))
            val frame = p.renderFrame()
            frame.any { it in "▀▄█" } shouldBe true
            frame.lines().forEach { (dev.sophi.cli.plainWidth(it) <= 60) shouldBe true }
        }
    }

    test("the status line sits under the octopus, from the left edge") {
        withDslPalette {
            val p = StreamingTurnPresenter(width = { 112 }, octopus = true)
            p.feed(TurnEvent.ToolCallStarted("read_file", "{}"))
            val lines = p.renderFrame().lines()
            lines.dropLast(1).forEach { it shouldNotContain "read_file" }
            lines.last() shouldContain "read_file"
            lines.last().any { it in "▀▄█" } shouldBe false
            lines.last() shouldBe StreamingTurnPresenter(width = { 112 }).also { it.feed(TurnEvent.ToolCallStarted("read_file", "{}")) }.renderFrame()
        }
    }

    test("a short window leaves the octopus out") {
        withDslPalette {
            val p = StreamingTurnPresenter(width = { 112 }, height = { 10 }, octopus = true)
            p.feed(TurnEvent.ToolCallStarted("read_file", "{}"))
            p.renderFrame().any { it in "▀▄█" } shouldBe false
        }
    }
})
