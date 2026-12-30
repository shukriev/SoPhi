package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.jline.reader.Candidate
import org.jline.reader.impl.DefaultParser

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

    test("hintRows is empty when there is nothing to hint") {
        hintRows("/help ", 80, 5).shouldBeEmpty()
        hintRows("x", 80, 5).shouldBeEmpty()
    }

    test("the prompt's hints follow every edit") {
        val input = java.io.PipedOutputStream()
        val sophi = SophiTerminal(org.jline.terminal.impl.DumbTerminal(java.io.PipedInputStream(input), java.io.ByteArrayOutputStream()))
        val reading = Thread { sophi.readLine("> ") }.apply { isDaemon = true; start() }
        fun type(s: String) { input.write(s.toByteArray()); input.flush() }
        fun hint(): String? { Thread.sleep(300); return sophi.hintText() }
        type("/rev")
        hint()!!.startsWith("/revert") shouldBe true
        sophi.callWidget("complete-word") // completes to "/revert ", which is no longer a lone word
        hint() shouldBe null
        sophi.callWidget("backward-delete-char")
        hint()!!.startsWith("/revert") shouldBe true
        sophi.callWidget("kill-whole-line") // empties the line
        hint() shouldBe null
        type("/\n")
        reading.join(5000)
        sophi.hintText() shouldBe null
    }
})
