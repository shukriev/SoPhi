package dev.sophi.core.brief

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.tools.Answer
import dev.sophi.core.tools.Choice
import dev.sophi.core.tools.Unattended
import dev.sophi.core.tools.UserAsker
import dev.sophi.core.tools.UserQuestion
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext

/** Answers complete() with [replies] in order; a null reply throws, like a dead server. */
private class ScriptedProvider(vararg replies: String?, val delayMs: Long = 0) : LLMProvider {
    private val queue = ArrayDeque(replies.toList())
    val requests = mutableListOf<CompletionRequest>()
    override val name = "scripted"
    override suspend fun complete(request: CompletionRequest): LLMResponse {
        requests += request
        delay(delayMs)
        val reply = queue.removeFirstOrNull() ?: throw IllegalStateException("no reply scripted")
        return LLMResponse.Text(content = reply, usage = TokenUsage(0, 0))
    }
    override fun stream(request: CompletionRequest): Flow<StreamEvent> = emptyFlow()
}

private class FakeAsker(vararg answers: Answer) : UserAsker {
    private val queue = ArrayDeque(answers.toList())
    val asked = mutableListOf<UserQuestion>()
    override suspend fun ask(question: UserQuestion, timeoutMs: Long?): Answer {
        asked += question
        return queue.removeFirst()
    }
}

private const val TASK = """{"kind":"task","goal":"Book a flight","known":[{"item":"route","value":"SOF-STR"}],"ask":[{"question":"One way or return?","options":["One way","Return"]},{"question":"How many people are travelling?"}]}"""

class TaskBriefRunnerTest : FunSpec({
    test("chat gives no brief and asks nothing") {
        val asker = FakeAsker()
        TaskBriefRunner(ScriptedProvider("""{"kind":"chat"}"""), asker).prepare("s", emptyList(), "hi", "m") shouldBe null
        asker.asked.size shouldBe 0
    }

    test("task asks each question in order and folds answers into known") {
        val asker = FakeAsker(Answer.Reply(Choice("Return"), null), Answer.Reply(null, "2 people"))
        val b = TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", emptyList(), "book", "m")!!
        b.known.takeLast(2) shouldBe listOf(
            BriefItem("One way or return?", "Return (user)"),
            BriefItem("How many people are travelling?", "2 people (user)")
        )
        b.ask shouldBe emptyList()
        asker.asked.map { it.text } shouldBe listOf("One way or return?", "How many people are travelling?")
    }

    test("a dismissal stops the asking") {
        val asker = FakeAsker(Answer.Dismissed)
        val b = TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", emptyList(), "book", "m")!!
        asker.asked.size shouldBe 1
        b.notes shouldBe listOf("the user skipped: One way or return?, use your best judgment")
    }

    val assume = listOf(
        "Assume conservatively and say so in your reply: One way or return?",
        "Assume conservatively and say so in your reply: How many people are travelling?"
    )

    test("unattended asks nothing") {
        val asker = FakeAsker()
        val b = withContext(Unattended) { TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", emptyList(), "book", "m") }!!
        asker.asked.size shouldBe 0
        b.notes shouldBe assume
        b.ask shouldBe emptyList()
    }

    test("no asker asks nothing") {
        TaskBriefRunner(ScriptedProvider(TASK), null).prepare("s", emptyList(), "book", "m")!!.notes shouldBe assume
    }

    test("asks at most 3") {
        val qs = (1..6).joinToString(",") { """{"question":"q$it"}""" }
        val asker = FakeAsker(*Array(3) { Answer.Reply(null, "x") })
        TaskBriefRunner(ScriptedProvider("""{"kind":"task","ask":[$qs]}"""), asker).prepare("s", emptyList(), "b", "m")
        asker.asked.size shouldBe 3
    }

    test("brief times out and fails open") {
        TaskBriefRunner(ScriptedProvider(TASK, delayMs = 2000), null, timeoutMs = 50).prepare("s", emptyList(), "b", "m") shouldBe null
    }

    test("bad reply or provider error fails open") {
        TaskBriefRunner(ScriptedProvider("garbage"), null).prepare("s", emptyList(), "b", "m") shouldBe null
        TaskBriefRunner(ScriptedProvider(null), null).prepare("s", emptyList(), "b", "m") shouldBe null
    }

    test("continue sees the current brief") {
        val entry = SessionEntry("1", null, EntryRole.USER, "book", 0, mapOf(BRIEF_KEY to TaskBrief("task", "Book the Wizz flight").toJson()))
        val p = ScriptedProvider("""{"kind":"continue","goal":"g"}""")
        TaskBriefRunner(p, null).prepare("s", listOf(entry), "return on the 30th", "m")
        p.requests.single().messages.last().content shouldContain "Book the Wizz flight"
    }

    test("options become choices, free text stays on") {
        val asker = FakeAsker(Answer.Dismissed)
        TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", emptyList(), "b", "m")
        asker.asked.single().choices shouldBe listOf(Choice("One way"), Choice("Return"))
        asker.asked.single().allowFreeText shouldBe true
    }

    test("each question is wrapped in ConfirmationStarted and ConfirmationFinished, so a host stops drawing over it") {
        val seen = mutableListOf<String>()
        val asker = UserAsker { q, _ -> seen += "ask ${q.text}"; Answer.Reply(null, "x") }
        TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", emptyList(), "book", "m") { seen += it.toString() }
        seen shouldBe listOf(
            TurnEvent.ConfirmationStarted(listOf("ask_user")).toString(), "ask One way or return?", TurnEvent.ConfirmationFinished.toString(),
            TurnEvent.ConfirmationStarted(listOf("ask_user")).toString(), "ask How many people are travelling?", TurnEvent.ConfirmationFinished.toString(),
        )
    }

    test("an asker error still ends the question for the host") {
        val seen = mutableListOf<TurnEvent>()
        TaskBriefRunner(ScriptedProvider(TASK), UserAsker { _, _ -> throw IllegalStateException("boom") })
            .prepare("s", emptyList(), "book", "m") { seen += it }
        seen.last() shouldBe TurnEvent.ConfirmationFinished
    }

    test("an asker error is treated as a dismissal") {
        val asker = UserAsker { _, _ -> throw IllegalStateException("boom") }
        val b = TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", emptyList(), "book", "m")!!
        b.notes shouldBe listOf("the user skipped: One way or return?, use your best judgment")
    }

    fun entryWith(b: TaskBrief) = SessionEntry("1", null, EntryRole.USER, "x", 0, mapOf(BRIEF_KEY to b.toJson()))

    test("a question already answered in known is not asked again") {
        val cur = TaskBrief("task", "g", known = listOf(BriefItem("one way or return?", "Return (user)")))
        val asker = FakeAsker(Answer.Reply(null, "2"))
        val b = TaskBriefRunner(ScriptedProvider(TASK), asker).prepare("s", listOf(entryWith(cur)), "go", "m")!!
        asker.asked.map { it.text } shouldBe listOf("How many people are travelling?")
        b.ask shouldBe emptyList()
    }

    test("a continue brief keeps earlier known items the model dropped; its own value wins") {
        val cur = TaskBrief("task", "g", known = listOf(BriefItem("route", "old"), BriefItem("dates", "May")))
        val reply = """{"kind":"continue","goal":"g","known":[{"item":"route","value":"new"}]}"""
        val b = TaskBriefRunner(ScriptedProvider(reply), null).prepare("s", listOf(entryWith(cur)), "go", "m")!!
        b.known shouldBe listOf(BriefItem("route", "new"), BriefItem("dates", "May"))
    }

    test("notes the model echoes are dropped; the runner owns notes") {
        val cur = TaskBrief("task", "g", notes = listOf("old note"))
        val reply = """{"kind":"continue","goal":"g","notes":["old note"]}"""
        TaskBriefRunner(ScriptedProvider(reply), null).prepare("s", listOf(entryWith(cur)), "go", "m")!!.notes shouldBe emptyList()
    }

    test("a failed judgment is logged with its elapsed time") {
        val logs = mutableListOf<String>()
        TaskBriefRunner(ScriptedProvider(null), null, log = { logs += it }).prepare("s", emptyList(), "go", "m") shouldBe null
        logs.single() shouldContain "ms"
    }

    test("a timed-out judgment is logged") {
        val logs = mutableListOf<String>()
        TaskBriefRunner(ScriptedProvider(TASK, delayMs = 500), null, timeoutMs = 50, log = { logs += it }).prepare("s", emptyList(), "go", "m") shouldBe null
        logs.single() shouldContain "timed out"
    }
    test("the judgment gets the current date and time, not just the date") {
        val p = ScriptedProvider("""{"kind":"chat"}""")
        val at = java.time.ZonedDateTime.of(2026, 12, 26, 19, 17, 0, 0, java.time.ZoneId.of("Europe/Sofia"))
        TaskBriefRunner(p, null, today = { at }).prepare("s", emptyList(), "next flight", "m")
        p.requests.single().messages.last().content shouldContain "Now: 2026-12-26 19:17 Saturday, Europe/Sofia"
    }
    test("the brief waits 45 s, long enough for a sleeping local model to load again") {
        BRIEF_TIMEOUT_MS shouldBe 45_000L
    }
})
