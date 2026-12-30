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

    test("hintsFor says when to show the list") {
        hintsFor("/") shouldBe true
        hintsFor("/he") shouldBe true
        hintsFor("/help ") shouldBe false
        hintsFor("") shouldBe false
        hintsFor("x") shouldBe false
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
})
