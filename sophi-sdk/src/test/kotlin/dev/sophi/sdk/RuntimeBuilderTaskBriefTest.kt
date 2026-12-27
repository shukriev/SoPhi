package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.brief.BRIEF_KEY
import dev.sophi.core.tools.Answer
import dev.sophi.core.tools.UserAsker
import dev.sophi.core.tools.UserQuestion
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** complete() is the brief judgment; stream() is the turn. */
private class BriefProvider(private val judgment: String) : LLMProvider {
    val judgments = mutableListOf<CompletionRequest>()
    val turns = mutableListOf<CompletionRequest>()
    override val name = "brief"
    override suspend fun complete(request: CompletionRequest): LLMResponse {
        judgments += request
        return LLMResponse.Text(judgment, usage = TokenUsage(0, 0))
    }
    override fun stream(request: CompletionRequest): Flow<StreamEvent> { turns += request; return flowOf(StreamEvent.Content("ok")) }
}

private const val TASK = """{"kind":"task","goal":"Book a flight","known":[{"item":"route","value":"SOF-STR"}],"ask":[]}"""

class RuntimeBuilderTaskBriefTest : FunSpec({
    fun runtime(p: LLMProvider, on: Boolean, asker: UserAsker? = null) = RuntimeBuilder().apply {
        provider = p; contextWindowTokens(32_000); model = "test-model"; sessionsDir = tempdir().toPath()
        if (asker != null) askUser(asker)
        if (on) taskBrief()
    }.build()

    test("off by default: no brief request") {
        val p = BriefProvider(TASK)
        val rt = runtime(p, on = false)
        runBlocking { rt.streamTurn(rt.sessionManager.create(), "book a flight") {} }
        p.judgments.size shouldBe 0
        p.turns.single().messages.last().content shouldBe "book a flight"
        rt.close()
    }

    test("on: the brief is in the turn's user message, and stored") {
        val p = BriefProvider(TASK)
        val rt = runtime(p, on = true)
        val s = runBlocking { rt.streamTurn(rt.sessionManager.create(), "book a flight") {} }
        p.judgments.size shouldBe 1
        p.turns.single().messages.last().content shouldContain "<task_brief>"
        p.turns.single().messages.last().content shouldContain "book a flight"
        rt.sessionManager.load(s.id).branch().first { it.role.name == "USER" }.metadata[BRIEF_KEY]!! shouldContain "Book a flight"
        rt.close()
    }

    /** The first turn queues [next] as a follow-up, as a person typing while SoPhi works. */
    fun followUpProvider(next: String, inbox: dev.sophi.core.agent.TurnInbox) = object : LLMProvider {
        val judgments = mutableListOf<CompletionRequest>()
        val turns = mutableListOf<CompletionRequest>()
        override val name = "follow-up"
        override suspend fun complete(request: CompletionRequest): LLMResponse { judgments += request; return LLMResponse.Text(TASK, usage = TokenUsage(0, 0)) }
        override fun stream(request: CompletionRequest): Flow<StreamEvent> {
            turns += request
            if (turns.size == 1) inbox.followUp(next)
            return flowOf(StreamEvent.Content("ok"))
        }
    }

    test("followUpBrief: a person's follow-up to an app prompt gets a brief; the prompt itself doesn't") {
        val inbox = dev.sophi.core.agent.TurnInbox()
        val p = followUpProvider("also book a hotel", inbox)
        val rt = runtime(p, on = true)
        runBlocking { rt.streamTurn(rt.sessionManager.create(), "do the to-do", inbox, brief = false, followUpBrief = true) {} }
        p.turns.size shouldBe 2
        p.judgments.size shouldBe 1
        p.turns[0].messages.last().content shouldNotContain "<task_brief>"
        p.turns[1].messages.last().content shouldContain "<task_brief>"
        rt.close()
    }

    test("followUpBrief defaults to brief: rpc's brief = false keeps its follow-ups briefless") {
        val inbox = dev.sophi.core.agent.TurnInbox()
        val p = followUpProvider("and then", inbox)
        val rt = runtime(p, on = true)
        runBlocking { rt.streamTurn(rt.sessionManager.create(), "go", inbox, brief = false) {} }
        p.turns.size shouldBe 2
        p.judgments.size shouldBe 0
        rt.close()
    }

    test("brief = false skips it") {
        val p = BriefProvider(TASK)
        val rt = runtime(p, on = true)
        runBlocking { rt.streamTurn(rt.sessionManager.create(), "book a flight", brief = false) {} }
        p.judgments.size shouldBe 0
        p.turns.single().messages.last().content shouldNotContain "<task_brief>"
        rt.close()
    }

    test("chat leaves the turn as before") {
        val off = BriefProvider("""{"kind":"chat"}""")
        val on = BriefProvider("""{"kind":"chat"}""")
        val a = runtime(off, on = false); val b = runtime(on, on = true)
        runBlocking { a.streamTurn(a.sessionManager.create(), "hello there") {}; b.streamTurn(b.sessionManager.create(), "hello there") {} }
        on.judgments.size shouldBe 1
        on.turns.single().messages.last().content shouldBe off.turns.single().messages.last().content
        a.close(); b.close()
    }

    test("a brief-only asker answers the brief and registers no ask_user") {
        val p = BriefProvider("""{"kind":"task","goal":"g","known":[],"ask":[{"question":"When?"}]}""")
        val asked = mutableListOf<String>()
        val rt = RuntimeBuilder().apply {
            provider = p; contextWindowTokens(32_000); model = "test-model"; sessionsDir = tempdir().toPath()
            taskBrief(asker = object : UserAsker {
                override suspend fun ask(question: UserQuestion, timeoutMs: Long?): Answer { asked += question.text; return Answer.Reply(null, "Friday") }
            })
        }.build()
        runBlocking { rt.streamTurn(rt.sessionManager.create(), "book a flight") {} }
        asked shouldBe listOf("When?")
        p.turns.single().messages.last().content shouldContain "Friday"
        p.turns.single().tools.any { it.name == "ask_user" } shouldBe false
        rt.close()
    }

    test("stopping while a brief question waits saves nothing") {
        val p = BriefProvider("""{"kind":"task","goal":"g","known":[],"ask":[{"question":"When?"}]}""")
        val asked = CompletableDeferred<Unit>()
        val rt = runtime(p, on = true, asker = object : UserAsker {
            override suspend fun ask(question: UserQuestion, timeoutMs: Long?): Answer { asked.complete(Unit); awaitCancellation() }
        })
        val session = rt.sessionManager.create()
        runBlocking {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { rt.streamTurn(session, "book a flight") {} }
            withTimeout(5_000) { asked.await() }; job.cancel(); job.join()
        }
        // a session never saved does not exist on disk either
        (runCatching { rt.sessionManager.load(session.id) }.getOrNull()?.branch()?.size ?: 0) shouldBe 0
        p.turns.size shouldBe 0
        rt.interruptedTurns() shouldBe emptyList()
        rt.close()
    }

    test("stopping while a brief question waits keeps a released read for the next turn") {
        val turns = mutableListOf<CompletionRequest>()
        val asked = CompletableDeferred<Unit>()
        var ask = false
        val llm = object : LLMProvider {
            override val name = "x"
            override suspend fun complete(request: CompletionRequest): LLMResponse = LLMResponse.Text(
                if (request.judgment == dev.sophi.ai.system1.Judgments.TASK_BRIEF)
                    if (ask) """{"kind":"task","goal":"g","known":[],"ask":[{"question":"When?"}]}""" else """{"kind":"chat"}"""
                else "FLAG: odd", TokenUsage(0, 0))
            override fun stream(request: CompletionRequest): Flow<StreamEvent> {
                turns += request
                return flowOf(if (turns.size == 1) StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "fetch_url", "{}"))) else StreamEvent.Content("ok"))
            }
        }
        val fetch = object : dev.sophi.core.tools.Tool {
            override val name = "fetch_url"
            override val description = "fake"
            override val parametersJson = "{}"
            override val outsideText = true
            override suspend fun execute(argumentsJson: String) = "PAGE-TEXT"
        }
        val rt = RuntimeBuilder().apply {
            provider = llm; contextWindowTokens(100_000); model = "test-model"; sessionsDir = tempdir().toPath()
            confirmationPolicy(dev.sophi.core.tools.ConfirmationPolicy.ALLOW_ALL)
            readCheck(dev.sophi.core.tools.GateMode.ENFORCE); tool(fetch); taskBrief()
            askUser(object : UserAsker { override suspend fun ask(question: UserQuestion, timeoutMs: Long?): Answer { asked.complete(Unit); awaitCancellation() } })
        }.build()
        val session = rt.sessionManager.create()
        val s1 = runBlocking { rt.streamTurn(session, "read it", brief = false) {} }
        val held = rt.heldReads().single()
        rt.releaseRead(held.id) shouldBe true
        ask = true
        runBlocking {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { rt.streamTurn(s1, "book a flight") {} }
            withTimeout(5_000) { asked.await() }; job.cancel(); job.join()
        }
        ask = false
        runBlocking { rt.streamTurn(s1, "go on", brief = false) {} }
        turns.last().messages.last { it.role == MessageRole.USER }.content shouldContain "<released_read id=\"${held.id}\""
        rt.close()
    }
})
