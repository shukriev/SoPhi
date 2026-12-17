package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import com.github.ajalt.mordant.terminal.TerminalRecorder
import dev.sophi.core.tools.Answer
import dev.sophi.core.tools.Choice
import dev.sophi.core.tools.UserQuestion
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

private val CHOICES = listOf(Choice("Postgres", "one server"), Choice("SQLite"))
private fun q(text: String = "Which database?", free: Boolean = true) =
    UserQuestion("s", text, CHOICES, allowFreeText = free, unattended = false, deadlineMs = null)

class TerminalUserAskerTest : FunSpec({
    fun asker(vararg answers: String?, delayMs: Long = 0): Pair<TerminalUserAsker, TerminalRecorder> {
        val rec = TerminalRecorder()
        return TerminalUserAsker(Terminal(terminalInterface = rec), ScriptedInputSource(emptyList(), answers = answers.toList(), answerDelayMs = delayMs)) to rec
    }

    test("a number picks that option") {
        val (a, rec) = asker("2")
        runBlocking { a.ask(q(), null) } shouldBe Answer.Reply(CHOICES[1], null)
        rec.output() shouldContain "● Which database?"
        rec.output() shouldContain "[A] Postgres  one server"
        rec.output() shouldContain "[B] SQLite"
    }

    test("a letter or its number picks that option, other text is a reply") {
        val three = listOf(Choice("Commit"), Choice("Commit and open a PR"), Choice("Leave it uncommitted"))
        val qq = UserQuestion("s", "Commit this?", three, allowFreeText = true, unattended = false, deadlineMs = null)
        runBlocking { asker("b").first.ask(qq, null) } shouldBe Answer.Reply(three[1], null)
        runBlocking { asker("2").first.ask(qq, null) } shouldBe Answer.Reply(three[1], null)
        runBlocking { asker("c").first.ask(qq, null) } shouldBe Answer.Reply(three[2], null)
        runBlocking { asker("ship it").first.ask(qq, null) } shouldBe Answer.Reply(null, "ship it")
    }

    test("five choices are lettered A to E") {
        val five = (1..5).map { Choice("opt$it") }
        val (a, rec) = asker("e")
        runBlocking { a.ask(UserQuestion("s", "Pick?", five, allowFreeText = false, unattended = false, deadlineMs = null), null) } shouldBe Answer.Reply(five[4], null)
        rec.output() shouldContain "[E] opt5"
    }

    test("without free text a miss asks again once, then dismisses") {
        runBlocking { asker("z", "z").first.ask(q(free = false), null) } shouldBe Answer.Dismissed
    }

    test("text is a free reply") {
        runBlocking { asker("use postgres").first.ask(q(), null) } shouldBe Answer.Reply(null, "use postgres")
    }

    test("Esc dismisses") {
        runBlocking { asker(null).first.ask(q(), null) } shouldBe Answer.Dismissed
    }

    test("text when free text is off asks again once") {
        runBlocking { asker("x", "1").first.ask(q(free = false), null) } shouldBe Answer.Reply(CHOICES[0], null)
    }

    test("a timeout with nobody answering is TimedOut") {
        runBlocking { asker().first.ask(q(), 50) } shouldBe Answer.TimedOut
    }

    test("an unattended question (a background subagent) is never prompted") {
        val (a, rec) = asker("1")
        runBlocking { a.ask(q().copy(unattended = true, deadlineMs = 1), 60_000) } shouldBe Answer.TimedOut
        rec.output() shouldNotContain "●"
    }

    test("two questions in parallel are asked one after the other") {
        val (a, rec) = asker("1", "2", delayMs = 50)
        val answers = runBlocking { listOf(async { a.ask(q("First?"), null) }, async { a.ask(q("Second?"), null) }).awaitAll() }
        answers.toSet() shouldBe setOf(Answer.Reply(CHOICES[0], null), Answer.Reply(CHOICES[1], null))
        val out = rec.output()
        val first = out.indexOf("●")
        val second = out.indexOf("●", first + 1)
        val promptAfterFirst = out.indexOf("Type a letter", first)
        (promptAfterFirst in first until second) shouldBe true
    }

    test("an empty reply to a question without options asks again, without a 1-0 range") {
        val (a, rec) = asker("", "fine")
        val open = UserQuestion("s", "Anything else?", emptyList(), allowFreeText = true, unattended = false, deadlineMs = null)
        runBlocking { a.ask(open, null) } shouldBe Answer.Reply(null, "fine")
        rec.output() shouldNotContain "1-0"
    }

    test("the timeout covers waiting for an earlier question") {
        val (a, _) = asker("1", delayMs = 2_000)
        val answers = runBlocking {
            val first = async { a.ask(q("First?"), null) }
            kotlinx.coroutines.delay(50)
            val t0 = System.currentTimeMillis()
            val second = async { a.ask(q("Second?"), 200).also { (System.currentTimeMillis() - t0 < 1_000) shouldBe true } }
            listOf(first, second).awaitAll()
        }
        answers[1] shouldBe Answer.TimedOut
    }

    test("model text cannot break the frame or reach the terminal as control codes") {
        val (a, rec) = asker("a")
        val hostile = UserQuestion("s", "Pick\none\u001b[2J", listOf(Choice("Post\ngres\u001b]0;x\u0007", "one\nserver")), allowFreeText = true, unattended = false, deadlineMs = null)
        runBlocking { a.ask(hostile, null) }
        rec.output() shouldNotContain "\u001b"
        rec.output() shouldContain "● Pick one"
        rec.output() shouldContain "[A] Post gres  one server"
    }
})
