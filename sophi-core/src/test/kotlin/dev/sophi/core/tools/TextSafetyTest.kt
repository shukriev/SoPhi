package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain

class TextSafetyTest : FunSpec({
    val hostile = listOf(
        "a\u001bcb", "a\u001b=b", "a\u001b]52;c;SGVsbG8=\u0007b", "a\u001b]52;c;SGVsbG8=\u001b\\b",
        "a\u001b[31mb\u001b[0m", "a\u001b(Bb", "a\u0007\u007fb",
    )
    test("no escape or control survives, in either function") {
        hostile.forEach { h ->
            modelLine(h) shouldNotContain "\u001b"; oneLine(h) shouldNotContain "\u001b"
            modelLine(h).none { it < ' ' || it == '\u007f' } shouldBe true
        }
        oneLine("a\u001b[31mb\u001b[0m") shouldBe "ab"
        oneLine("a\u001b]52;c;x\u0007b") shouldBe "ab"
    }
    test("a bare ESC takes the character after it (ESC c, ESC =)") {
        modelLine("a\u001bcb") shouldBe "ab"; oneLine("a\u001b=b") shouldBe "ab"
    }
    test("a bare ESC before an emoji takes the whole code point") {
        modelLine("a\u001b\uD83D\uDE00b") shouldBe "ab"
    }
    test("modelLine keeps spacing, oneLine collapses it") {
        modelLine("a  b\nc\r\nd\te") shouldBe "a  b c d e"
        oneLine("  a  b\nc\r\nd\te ") shouldBe "a b c d e"
    }
})
