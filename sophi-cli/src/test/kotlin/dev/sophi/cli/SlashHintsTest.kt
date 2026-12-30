package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.jline.reader.Candidate
import org.jline.reader.impl.DefaultParser
import org.jline.utils.AttributedString

class SlashHintsTest : FunSpec({
    fun words(buffer: String) = slashMatches(buffer).map { it.first.substringBefore(' ') }

    test("/ lists every command") { slashMatches("/").size shouldBe SLASH_HELP.size }

    test("/re narrows to the commands starting with /re") {
        words("/re").toSet() shouldBe setOf("/revert", "/release", "/reports", "/research", "/restart")
    }

    test("case is ignored") { words("/RES").let { it shouldContain "/restart"; it shouldContain "/research" } }

    test("no hints after a space, without a slash, or for an unknown word") {
        listOf("/help ", "help", "", "/zzz").forEach { slashMatches(it).shouldBeEmpty() }
    }

    test("/update and /restart are in the help") {
        SLASH_HELP.map { it.first.substringBefore(' ') }.let { it shouldContain "/update"; it shouldContain "/restart" }
    }

    test("the completer offers nothing for ordinary text") {
        fun offer(text: String): List<Candidate> {
            val out = mutableListOf<Candidate>()
            SlashCompleter().complete(null, DefaultParser().parse(text, text.length), out)
            return out
        }
        offer("hello wor").shouldBeEmpty()
        val sea = offer("/sea")
        sea shouldHaveSize 1
        sea[0].value() shouldBe "/search"
        sea[0].descr() shouldBe SLASH_HELP.first { it.first.startsWith("/search") }.second
    }

    test("hintRows caps the rows and counts the rest") {
        val rows = hintRows("/", 200, 5)
        rows shouldHaveSize 5
        rows.last() shouldBe "\u2026 ${SLASH_HELP.size - 4} more \u2014 keep typing"
    }

    test("hintRows shows every match when they fit") {
        val rows = hintRows("/re", 200, 10)
        rows shouldHaveSize 5
        rows.none { "more" in it } shouldBe true
    }

    test("hintRows cuts a long row to the width") {
        val row = hintRows("/timeline", 30, 5).single()
        row.length shouldBe 30
        row.endsWith("\u2026") shouldBe true
    }

    test("hintRows cuts by display width") {
        val row = hintRows("/x", 10, 5, listOf("/x" to "\u65e5\u672c\u8a9e\u65e5\u672c\u8a9e\u65e5\u672c\u8a9e")).single()
        (AttributedString(row).columnLength() <= 10) shouldBe true
        row.endsWith("\u2026") shouldBe true
    }

    test("hintRows survives a tiny width") { hintRows("/x", 1, 5, listOf("/x" to "abc")).single().length shouldBe 2 }

    test("hintRows is empty when there is nothing to hint") {
        hintRows("/help ", 80, 5).shouldBeEmpty()
        hintRows("x", 80, 5).shouldBeEmpty()
    }

    test("the prompt's hints follow every edit") {
        val input = java.io.PipedOutputStream()
        val sophi = SophiTerminal(org.jline.terminal.impl.DumbTerminal(java.io.PipedInputStream(input), java.io.ByteArrayOutputStream()))
        val reading = Thread { sophi.readLine("> ", hints = true) }.apply { isDaemon = true; start() }
        fun type(s: String) { input.write(s.toByteArray()); input.flush() }
        fun until(ok: (String?) -> Boolean): String? {
            val deadline = System.currentTimeMillis() + 5000
            while (!ok(sophi.hintText()) && System.currentTimeMillis() < deadline) Thread.sleep(20)
            return sophi.hintText()
        }
        fun hint(prefix: String) = until { it?.startsWith(prefix) == true }
        fun noHint() = until { it == null }
        type("/rev")
        hint("/revert")!!.startsWith("/revert") shouldBe true
        sophi.callWidget("complete-word") // completes to "/revert ", which is no longer a lone word
        noHint() shouldBe null
        sophi.callWidget("backward-delete-char")
        hint("/revert")!!.startsWith("/revert") shouldBe true
        sophi.callWidget("kill-whole-line") // empties the line
        noHint() shouldBe null
        type("/\n")
        reading.join(5000)
        sophi.hintText() shouldBe null
    }

    /** A prompt on a piped dumb terminal [cols]x[rows]; returns the terminal, a way to type, and a wait for the hint text. */
    fun prompt(cols: Int, rows: Int, hints: Boolean): Triple<SophiTerminal, (String) -> Unit, ((String?) -> Boolean) -> String?> {
        val input = java.io.PipedOutputStream()
        val t = org.jline.terminal.impl.DumbTerminal(java.io.PipedInputStream(input), java.io.ByteArrayOutputStream())
        t.setSize(org.jline.terminal.Size(cols, rows))
        val sophi = SophiTerminal(t)
        Thread { sophi.readLine("> ", hints = hints) }.apply { isDaemon = true; start() }
        val until = { ok: (String?) -> Boolean ->
            val deadline = System.currentTimeMillis() + 3000
            while (!ok(sophi.hintText()) && System.currentTimeMillis() < deadline) Thread.sleep(20)
            sophi.hintText()
        }
        return Triple(sophi, { s: String -> input.write(s.toByteArray()); input.flush() }, until)
    }

    test("the hint rows follow the terminal's size when drawn, not the last keystroke's") {
        val (sophi, type, until) = prompt(112, 30, hints = true)
        type("/")
        until { it != null }!!.lines().size shouldBe 22
        sophi.jlineTerminal.setSize(org.jline.terminal.Size(112, 12)) // a resize redraws with no new keystroke
        sophi.hintText()!!.lines().size shouldBe 4
    }

    test("a prompt read without hints shows none for /") {
        val (sophi, type, until) = prompt(112, 30, hints = false)
        type("/re")
        until { it != null } shouldBe null
        sophi.callWidget("backward-delete-char")
        sophi.hintText() shouldBe null
    }
})
