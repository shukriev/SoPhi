package dev.sophi.schedule.engine

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.TurnMarker
import dev.sophi.core.session.interruptedTurns
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.NoopNotifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

class ScheduleEngineResumeTest : FunSpec({
    // No process has this pid on macOS, Linux or Windows.
    val deadPid = 999_999_999L

    class Setup(val engine: () -> ScheduleEngine, val tasks: TaskStore, val runs: RunLog, val sessions: FileSessionManager, val requests: List<CompletionRequest>)

    fun setup(): Setup {
        val home = tempdir().toPath()
        val requests = mutableListOf<CompletionRequest>()
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } answers { requests += firstArg<CompletionRequest>(); flowOf(StreamEvent.Content("done")) }
        val tasks = TaskStore(home.resolve("tasks.json"))
        val runs = RunLog(home.resolve("runs.jsonl"))
        val sessions = FileSessionManager(home.resolve("sessions"))
        return Setup({ ScheduleEngine(tasks, runs, provider, ToolRegistry(), sessions, NoopNotifier, model = "m", contextWindowTokens = 100_000) },
            tasks, runs, sessions, requests)
    }

    fun Setup.interruptedRun(processAge: Long, resumes: Int = 0): Pair<ScheduledTask, String> {
        val task = tasks.add(ScheduledTask(name = "digest", trigger = Trigger.Interval(3600), mode = TaskMode.Recurring, prompt = "send the digest"))
        val session = sessions.create(title = "schedule:digest").also { sessions.save(it) }
        sessions.markTurn(session.id, TurnMarker(
            request = "send the digest", startedAt = 1_000, updatedAt = 1_000 + processAge, pid = deadPid, processStartedAt = 1_000,
            inFlight = listOf(TurnMarker.Call("c1", "send_email", "{}")), taskId = task.id, resumes = resumes,
        ))
        return task to session.id
    }

    test("a scheduled run marks its turn and clears the marker when it ends") {
        val s = setup()
        val task = s.tasks.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "hi"))
        s.engine().runNow(task.id)
        s.sessions.turnMarkers() shouldBe emptyMap()
    }

    test("an interrupted scheduled run resumes in its own session with the continuation, once") {
        val s = setup()
        val (task, sessionId) = s.interruptedRun(processAge = 120_000)

        s.engine().tickOnce()

        val record = s.runs.forTask(task.id).single()
        record.sessionId shouldBe sessionId
        record.outcome shouldBe RunOutcome.Succeeded
        val user = s.sessions.load(sessionId).entries.single { it.role == EntryRole.USER }.content
        user shouldContain "send the digest"
        user shouldContain "send_email"
        s.requests shouldHaveSize 1 // resumed, not also run from scratch
        s.sessions.interruptedTurns().shouldBeEmpty()
    }

    test("a crash loop is not resumed: one failed record saying how to resume it, and it stays listed") {
        val s = setup()
        val (task, sessionId) = s.interruptedRun(processAge = 10_000)

        s.engine().tickOnce()
        s.engine().tickOnce() // a later process: already reported

        s.requests.shouldBeEmpty()
        val record = s.runs.forTask(task.id).single()
        record.outcome.shouldBeInstanceOf<RunOutcome.Failed>().error shouldContain "sophi resume $sessionId"
        s.sessions.interruptedTurns().single().sessionId shouldBe sessionId
    }

    test("a run resumed ${TurnMarker.MAX_RESUMES} times is not resumed again: one failed record with the note, and it stays listed") {
        val s = setup()
        val (task, sessionId) = s.interruptedRun(processAge = 120_000, resumes = TurnMarker.MAX_RESUMES)

        s.engine().tickOnce()
        s.engine().tickOnce()

        s.requests.shouldBeEmpty()
        val error = s.runs.forTask(task.id).single().outcome.shouldBeInstanceOf<RunOutcome.Failed>().error
        error shouldContain TurnMarker.NOT_RESUMABLE_NOTE
        error shouldContain "sophi resume --forget $sessionId"
        s.sessions.interruptedTurns().single().sessionId shouldBe sessionId
    }

    test("a resume that stops before its turn starts leaves the marker to the dead process, still listed") {
        val s = setup()
        val (task, sessionId) = s.interruptedRun(processAge = 120_000)
        s.tasks.update(task.id) { it.copy(mcpServers = setOf("gone")) } // not connected: runTask errors before trackTurn
        val before = s.sessions.turnMarker(sessionId)

        s.engine().tickOnce()

        s.requests.shouldBeEmpty()
        s.sessions.turnMarker(sessionId) shouldBe before
        s.sessions.interruptedTurns().single().sessionId shouldBe sessionId
    }

    test("two engines starting together resume an interrupted run once") {
        val s = setup()
        val (task, _) = s.interruptedRun(processAge = 120_000)
        val a = s.engine(); val b = s.engine()
        kotlinx.coroutines.coroutineScope {
            listOf(a, b).map { e -> launch(kotlinx.coroutines.Dispatchers.IO) { e.tickOnce() } }.forEach { it.join() }
        }
        s.requests shouldHaveSize 1
        s.runs.forTask(task.id) shouldHaveSize 1
    }
})
