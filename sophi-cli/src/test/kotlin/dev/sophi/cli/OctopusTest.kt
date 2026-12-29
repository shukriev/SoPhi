package dev.sophi.cli

import dev.sophi.cli.streaming.StreamingPhase
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

private fun <T> withPalette(level: Palette.Level, block: () -> T): T {
    val prev = palette
    palette = Palette(level)
    try { return block() } finally { palette = prev }
}

class OctopusTest : FunSpec({
    test("every frame is the documented size") {
        withPalette(Palette.Level.TRUECOLOR) {
            Octopus.big().size shouldBe 9
            Octopus.big().forEach { plainWidth(it) shouldBe Octopus.BIG_WIDTH }
            for (mood in Mood.entries) for (tick in 0..40) {
                val rows = Octopus.small(mood, tick)
                rows.size shouldBe 5
                rows.forEach { plainWidth(it) shouldBe Octopus.SMALL_WIDTH }
            }
        }
    }

    test("no colour, no octopus") {
        withPalette(Palette.Level.NONE) {
            Octopus.big().shouldBeEmpty()
            Octopus.small(Mood.RUN, 0).shouldBeEmpty()
            beside(emptyList(), 16, listOf("a")) shouldBe listOf("a")
        }
    }

    test("truecolor paints a cell with both colours") {
        withPalette(Palette.Level.TRUECOLOR) {
            val big = Octopus.big()
            big.first() shouldContain "38;2;74;44;130"
            big.joinToString("\n") shouldContain "48;2;"
        }
    }

    test("sixteen colours draw one magenta shape") {
        withPalette(Palette.Level.ANSI16) {
            val all = Octopus.big().joinToString("\n")
            all shouldNotContain "38;2"
            all shouldNotContain "48;"
            all shouldContain "\u001b[35m"
        }
        // one solid shape: every non-eye pixel is the same magenta, so two-shade cells are full blocks
        val solid = listOf(
            "   ▄▄██████▄▄   ", " ▄████████████▄ ", "▄███▀██████▀███▄", "███▄█▄████▄█▄███", "██████▄▀▀▄██████",
            " ▀████████████▀ ", " ████▀████▀████ ", "  ███ ███ ▀██▄▀ ", " ▀██  ▀██▀  ██▀ ",
        )
        withPalette(Palette.Level.ANSI16) { Octopus.big() }.map { it.replace(Regex("\u001b\\[[0-9;]*m"), "") } shouldBe solid
        // the dark eye pixels are holes: in the happy frame, cell (row 3, col 3) is eye over body
        val plain = { s: String -> s.replace(Regex("\u001b\\[[0-9;]*m"), "") }
        plain(withPalette(Palette.Level.TRUECOLOR) { Octopus.big()[3] })[3] shouldBe '▀'
        plain(withPalette(Palette.Level.ANSI16) { Octopus.big()[3] })[3] shouldBe '▄'
    }

    test("moods") {
        Octopus.moodFor(StreamingPhase.Generating()) shouldBe Mood.THINK
        Octopus.moodFor(StreamingPhase.ExecutingTool("bash")) shouldBe Mood.RUN
        Octopus.moodFor(StreamingPhase.ExecutingTool("apply_patch")) shouldBe Mood.EDIT
        Octopus.moodFor(StreamingPhase.ExecutingTool("write_file")) shouldBe Mood.EDIT
        Octopus.moodFor(StreamingPhase.ExecutingTool("delete_file")) shouldBe Mood.EDIT
        Octopus.moodFor(StreamingPhase.ExecutingTool("move_file")) shouldBe Mood.EDIT
        Octopus.moodFor(StreamingPhase.ExecutingTool("read_file")) shouldBe Mood.READ
        Octopus.moodFor(StreamingPhase.ExecutingTool("mcp__sentry__list_issues")) shouldBe Mood.READ
    }

    test("thinking blinks") {
        withDslPalette {
            Octopus.small(Mood.THINK, 0) shouldNotBe Octopus.small(Mood.THINK, 6)
            Octopus.small(Mood.THINK, 0) shouldBe Octopus.small(Mood.THINK, 20)
            Octopus.small(Mood.THINK, 0) shouldNotBe Octopus.small(Mood.THINK, 2)
        }
    }

    test("beside bottom-aligns text") {
        beside(listOf("A", "B", "C"), 1, listOf("x", "y")) shouldBe listOf("A", "B  x", "C  y")
    }
})
