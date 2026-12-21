package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.TurnMarker
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow

@OptIn(ExperimentalSophiApi::class)
class SophiRuntimeResumeTest : FunSpec({
    fun runtime(onStream: () -> Unit = {}): SophiRuntime {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } answers { flow { onStream(); emit(StreamEvent.Content("done")) } }
        return Sophi.runtime {
            this.provider = provider
            model = "test-model"
            contextWindowTokens(100_000)
            sessionsDir = tempdir().toPath()
        }
    }

    // No process has this pid on macOS, Linux or Windows (Windows pids are multiples of 4).
    val deadPid = 999_999_999L
    fun deadMarker(processAge: Long) = TurnMarker(
        request = "tidy the folder", startedAt = 1_000, updatedAt = 1_000 + processAge, pid = deadPid, processStartedAt = 1_000,
        inFlight = listOf(TurnMarker.Call("c1", "bash", """{"command":"mv a b"}""")),
    )

    test("a turn is marked while it runs and unmarked when it ends") {
        lateinit var rt: SophiRuntime
        var during: Set<String> = emptySet()
        rt = runtime { during = rt.sessionManager.turnMarkers().keys }
        val id = rt.newSession()
        rt.turn(id, "hi")
        during shouldBe setOf(id)
        rt.sessionManager.turnMarkers() shouldBe emptyMap()
        rt.interruptedTurns().shouldBeEmpty()
    }

    test("a turn left by a dead process is listed, and resuming sends a logged continuation that names the call in flight") {
        val rt = runtime()
        val id = rt.newSession()
        rt.sessionManager.markTurn(id, deadMarker(processAge = 120_000))

        val listed = rt.interruptedTurns().single()
        listed.sessionId shouldBe id
        listed.marker.crashLoop shouldBe false

        val message = rt.resumeMessage(id)!!
        message shouldContain "tidy the folder"
        message shouldContain "bash"
        rt.turn(id, message)

        val user = rt.sessionManager.load(id).entries.last { it.role == EntryRole.USER }
        user.content shouldBe message
        rt.interruptedTurns().shouldBeEmpty()
    }

    test("a crash loop is flagged, and forgetting drops it") {
        val rt = runtime()
        val id = rt.newSession()
        rt.sessionManager.markTurn(id, deadMarker(processAge = 5_000))
        rt.interruptedTurns().single().marker.crashLoop shouldBe true
        rt.forgetInterrupted(id)
        rt.interruptedTurns().shouldBeEmpty()
        rt.resumeMessage(id).shouldBeNull()
    }

    test("a turn resumed ${TurnMarker.MAX_RESUMES} times stays listed but gets no resume message") {
        val rt = runtime()
        val id = rt.newSession()
        rt.sessionManager.markTurn(id, deadMarker(processAge = 120_000).copy(resumes = TurnMarker.MAX_RESUMES))
        rt.interruptedTurns().single().marker.resumable shouldBe false
        rt.resumeMessage(id).shouldBeNull()
    }

    test("a resume that is cut off again counts one resume") {
        lateinit var rt: SophiRuntime
        var during: TurnMarker? = null
        rt = runtime { during = rt.sessionManager.turnMarkers().values.single() }
        val id = rt.newSession()
        rt.sessionManager.markTurn(id, deadMarker(processAge = 120_000))
        rt.turn(id, rt.resumeMessage(id)!!)
        during!!.resumes shouldBe 1
        during!!.request shouldBe "tidy the folder"
    }
})
