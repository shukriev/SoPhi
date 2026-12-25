package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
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
        rt.close()
    }
})
