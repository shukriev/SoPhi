package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class LiveRegionTest : FunSpec({
    test("update() on first call writes the text with no cursor-reposition codes") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 80 }

        region.update("Hello")

        out.toString() shouldBe "Hello"
    }

    test("update() called again on a single-line region repositions with carriage-return and erase only") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 80 }
        region.update("Hello")
        out.clear()

        region.update("Hi")

        out.toString() shouldBe "\r[2KHi"
    }

    test("update() wraps text to the given width and tracks the wrapped line count") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 5 }
        region.update("HelloWorld")
        out.clear()

        region.update("Hi")

        // previous draw was 2 lines ("Hello" / "World") -> move up 1, then erase
        out.toString() shouldBe "\r[2K[1A[2KHi"
    }

    test("update() with empty text draws one empty line") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 80 }

        region.update("")

        out.toString() shouldBe ""
        out.clear()
        region.update("X")
        out.toString() shouldBe "\r[2KX"
    }

    test("clear() erases previously drawn content and leaves nothing behind") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 80 }
        region.update("Hello")
        out.clear()

        region.clear()

        out.toString() shouldBe "\r[2K"
    }

    test("clear() on an already-empty region writes nothing") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 80 }

        region.clear()

        out.toString() shouldBe ""
    }

    test("update() after clear() writes fresh with no reposition codes") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 80 }
        region.update("Hello")
        region.clear()
        out.clear()

        region.update("Next")

        out.toString() shouldBe "Next"
    }

    test("update() wraps by visible width, so colour codes do not split a short line") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 12 }
        val line = "\u001b[38;2;1;2;3mhello\u001b[39m \u001b[38;2;1;2;3mworld\u001b[39m"
        region.update(line)
        out.toString() shouldBe line
        region.update("\u001b[38;2;1;2;3m" + "x".repeat(14) + "\u001b[39m")
        out.toString().substringAfter("[2K").replace(Regex("\u001b\\[[0-9;]*m"), "") shouldBe "x".repeat(12) + "\n" + "xx"
    }

    test("rewriting never erases below the region, so a pinned status row survives; each of its own lines is cleared") {
        val out = StringBuilder()
        val region = LiveRegion(out) { 5 }
        region.update("HelloWorldAgain")   // three lines
        out.clear()
        region.update("Hi")
        out.toString() shouldBe "\r\u001b[2K\u001b[1A\u001b[2K\u001b[1A\u001b[2KHi"
        out.toString().contains("\u001b[0J") shouldBe false
        out.clear()
        region.clear()
        out.toString().contains("\u001b[J") shouldBe false
    }
})
