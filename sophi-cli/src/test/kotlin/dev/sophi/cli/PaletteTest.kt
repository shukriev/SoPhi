package dev.sophi.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.TerminalInfo
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class PaletteTest : FunSpec({
    fun info(level: AnsiLevel, interactive: Boolean = true) =
        TerminalInfo(112, 40, level, false, interactive, interactive, true)

    test("NO_COLOR set and non-empty gives NONE; empty NO_COLOR keeps colour") {
        Palette.detect(info(AnsiLevel.TRUECOLOR)) { if (it == "NO_COLOR") "1" else null }.level shouldBe Palette.Level.NONE
        Palette.detect(info(AnsiLevel.TRUECOLOR)) { if (it == "NO_COLOR") "" else null }.level shouldBe Palette.Level.TRUECOLOR
    }
    test("a non-interactive terminal gives NONE; ansiLevel maps to the levels") {
        Palette.detect(info(AnsiLevel.TRUECOLOR, interactive = false)) { null }.level shouldBe Palette.Level.NONE
        Palette.detect(info(AnsiLevel.ANSI256)) { null }.level shouldBe Palette.Level.ANSI256
        Palette.detect(info(AnsiLevel.ANSI16)) { null }.level shouldBe Palette.Level.ANSI16
    }
    test("NONE is plain, but keeps the [A] and [CAUTION] brackets and draws rules with -") {
        val p = Palette(Palette.Level.NONE)
        p.paint(Role.M, "muted") shouldBe "muted"
        p.paint(Role.KEY, " A ") shouldBe "[A]"
        p.paint(Role.KEYON, " B ") shouldBe "[B]"
        p.paint(Role.WARN, " CAUTION ") shouldBe "[CAUTION]"
        p.paint(Role.RULE, "───") shouldBe "---"
    }
    test("T never sets a colour at any level") {
        Palette.Level.entries.filter { it != Palette.Level.DSL }.forEach { Palette(it).paint(Role.T, "x") shouldBe "x" }
    }
    test("TRUECOLOR paints M with #a49fc3 and ANSI16 paints OK green") {
        Palette(Palette.Level.TRUECOLOR).paint(Role.M, "m") shouldBe TextColors.rgb("#a49fc3", AnsiLevel.TRUECOLOR)("m")
        Palette(Palette.Level.ANSI16).paint(Role.OK, "ok") shouldBe TextColors.green("ok")
    }
    test("TRUECOLOR tints really reach the terminal: code, diff lines and keys carry a background") {
        val p = Palette(Palette.Level.TRUECOLOR)
        p.paint(Role.CODE, "c") shouldContain "48;2;42;35;74"
        p.paint(Role.ADD, "a") shouldContain "48;2;27;36;61"
        p.paint(Role.KEY, " A ") shouldContain "48;2;59;59;143"
        p.paint(Role.CODE, "c") shouldContain "38;2;232;212;248"
    }
    test("ANSI256 and TRUECOLOR carry bold and backgrounds where the palette says so") {
        Palette(Palette.Level.ANSI256).paint(Role.P, "p") shouldBe (TextColors.rgb("#c9a0e8", AnsiLevel.ANSI256) + TextStyles.bold)("p")
        Palette(Palette.Level.ANSI256).paint(Role.KEY, "k") shouldBe TextStyle(inverse = true)("k")
        Palette(Palette.Level.TRUECOLOR).paint(Role.WARN, "w") shouldBe
            (TextStyle(color = TextColors.rgb("#f5c26b", AnsiLevel.TRUECOLOR).color, bgColor = TextColors.rgb("#3a2f3a", AnsiLevel.TRUECOLOR).color) + TextStyles.bold)("w")
    }
    test("DSL output normalises to the artboard form") {
        val raw = withDslPalette { paint(Role.OK, "✓") + " " + paint(Role.TOOL, "bash") + paint(Role.M, "  ls") + "   \n\n" + paint(Role.F, "a") + paint(Role.F, "b") }
        dslLines(raw) shouldBe listOf("ok:✓|t: |tool:bash|m:  ls", "", "f:ab")
    }
})
