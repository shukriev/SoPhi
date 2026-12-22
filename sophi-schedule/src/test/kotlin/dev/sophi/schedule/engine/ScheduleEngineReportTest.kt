package dev.sophi.schedule.engine

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.agent.plan.StopCondition
import dev.sophi.core.reports.RESEARCH_INSTRUCTIONS
import dev.sophi.core.reports.ReportRun
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.SessionIdContext
import dev.sophi.ai.api.BudgetExceededException
import dev.sophi.ai.api.ModelUnavailableException
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.time.Instant
import java.time.ZoneId

private const val WINDOW = 100_000

class ScheduleEngineReportTest : FunSpec({
    class Rig(
        provider: LLMProvider, withStore: Boolean = true, extraTools: List<Tool> = emptyList(),
        planFirst: PlanFirst = PlanFirst.OFF, savePendingPlan: ((ChangePlan) -> Unit)? = null,
    ) {
        val home = tempdir().toPath()
        val reports = ReportStore(home.resolve("reports"))
        val tasks = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val notified = mutableListOf<RunRecord>()
        /** What the model's save_report tool does: save, tagged with the ambient [ReportRun]. */
        val saveTool = object : Tool {
            override val name = "save_report"
            override val description = "saves a report"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String =
                reports.save("Found", "schedule", "x", emptyList(),
                    kotlin.coroutines.coroutineContext[SessionIdContext]?.sessionId, null,
                    taskId = kotlin.coroutines.coroutineContext[ReportRun]?.taskId).id
        }
        val engine = ScheduleEngine(
            taskStore = tasks, runLog = runLog, provider = provider,
            fullRegistry = (listOf(saveTool) + extraTools).fold(ToolRegistry()) { r, t -> r.register(t) },
            sessionManager = FileSessionManager(home.resolve("sessions")),
            notifier = Notifier { _, run -> notified.add(run) }, model = "m", contextWindowTokens = WINDOW,
            reports = reports.takeIf { withStore }, planFirst = planFirst, savePendingPlan = savePendingPlan,
        )
        fun task(
            mode: TaskMode = TaskMode.Recurring, saveReport: Boolean = true, name: String = "advisories",
        ) = tasks.add(ScheduledTask(name = name, trigger = Trigger.Manual, mode = mode, prompt = "what is new in advisories?", saveReport = saveReport))
        fun run(t: ScheduledTask) = runBlocking { engine.runNow(t.id)!! }
    }

    fun replying(text: String): LLMProvider = mockk<LLMProvider>().also { every { it.stream(any()) } returns flowOf(StreamEvent.Content(text)) }

    /** A provider whose first stream calls the model's save_report, then replies [text]. */
    fun savingThenReplying(text: String): LLMProvider = mockk<LLMProvider>().also {
        every { it.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "save_report", "{}")))),
            flowOf(StreamEvent.Content(text)),
        )
    }

    test("saveReport run with no save_report call: one unverified report, first line, still Succeeded") {
        val rig = Rig(replying("Three advisories overnight."))
        val task = rig.task()
        val r = rig.run(task)
        val report = rig.reports.list().single()
        report.verified shouldBe false
        report.kind shouldBe "schedule"
        report.taskId shouldBe task.id
        report.title shouldBe "${task.name} — ${Instant.ofEpochMilli(r.startedAtMs).atZone(ZoneId.systemDefault()).toLocalDate()}"
        report.body shouldBe "Three advisories overnight."
        r.outcome shouldBe RunOutcome.Succeeded
        r.summary shouldBe "Report saved: sophi reports show ${report.id}\nThree advisories overnight."
        rig.notified.single().summary.lines().first() shouldBe "Report saved: sophi reports show ${report.id}"
    }

    test("the run prompt starts with the scheduled report recipe, not the web research one") {
        val requests = mutableListOf<CompletionRequest>()
        val provider = mockk<LLMProvider>()
        every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content("ok"))
        val rig = Rig(provider)
        rig.run(rig.task())
        val lastUser = requests.first().messages.last { it.role == MessageRole.USER }.content
        lastUser shouldBe "$SCHEDULED_REPORT_INSTRUCTIONS\n\nwhat is new in advisories?"
        lastUser shouldNotContain RESEARCH_INSTRUCTIONS
        lastUser shouldNotContain "web_search"
        SCHEDULED_REPORT_INSTRUCTIONS shouldContain "save_report"
        SCHEDULED_REPORT_INSTRUCTIONS shouldContain "fetch_url, read_file, session_search"
        SCHEDULED_REPORT_INSTRUCTIONS shouldContain "my_day"
    }

    test("the fallback report drops a leading reasoning prefix") {
        val rig = Rig(replying("Let me think about this.</think>\n\nThree advisories overnight."))
        rig.run(rig.task())
        rig.reports.list().single().body shouldBe "Three advisories overnight."
    }

    test("a run that called save_report gets no second report, and the line names the model's report") {
        val rig = Rig(savingThenReplying("Saved it, three advisories."))
        val task = rig.task()
        val r = rig.run(task)
        val report = rig.reports.list().single()
        report.title shouldBe "Found"
        report.verified shouldBe true
        // the fake tool read the ambient ReportRun, so the report carries this task's id
        report.taskId shouldBe task.id
        r.summary shouldBe "Report saved: sophi reports show ${report.id}\nSaved it, three advisories."
    }

    test("a run that saved a report and then replied NOTHING_TO_REPORT is news, not quiet") {
        val rig = Rig(savingThenReplying(NOTHING_TO_REPORT))
        val r = rig.run(rig.task())
        val report = rig.reports.list().single()
        r.summary shouldBe "Report saved: sophi reports show ${report.id}\n$NOTHING_TO_REPORT"
        r.isQuiet() shouldBe false
        rig.notified.single().summary shouldBe r.summary
    }

    test("a Goal run whose step saved: no second report") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "save_report", "{}")))),
            flowOf(StreamEvent.Content("Saved, done.")),
        )
        coEvery { provider.complete(any()) } returnsMany listOf(
            LLMResponse.Text("""{"steps":[{"id":"s1","instruction":"research and save"}]}""", TokenUsage(1, 1)),
            LLMResponse.Text("1.0", TokenUsage(1, 1)),
            LLMResponse.Text("YES", TokenUsage(1, 1)),
        )
        val rig = Rig(provider)
        val task = rig.task(TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3))
        val r = rig.run(task)
        r.outcome shouldBe RunOutcome.GoalMet
        val report = rig.reports.list().single()
        report.title shouldBe "Found"
        report.taskId shouldBe task.id
        r.summary.lines().first() shouldBe "Report saved: sophi reports show ${report.id}"
    }

    test("GoalExhausted: fallback titled '(goal not met)', outcome stays GoalExhausted") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("Only half the advisories found."))
        // "0.9" passes the critic, never the judge, as in ScheduleEngineTest's exhausted-goal test.
        coEvery { provider.complete(any()) } returns LLMResponse.Text("0.9", TokenUsage(1, 1))
        val rig = Rig(provider)
        val task = rig.task(TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 2))
        val r = rig.run(task)
        r.outcome shouldBe RunOutcome.GoalExhausted
        val report = rig.reports.list().single()
        val day = Instant.ofEpochMilli(r.startedAtMs).atZone(ZoneId.systemDefault()).toLocalDate()
        report.title shouldBe "${task.name} — $day (goal not met)"
        report.verified shouldBe false
        r.summary.lines().first() shouldBe "Report saved: sophi reports show ${report.id}"
    }

    test("a quiet run (NOTHING_TO_REPORT) saves nothing and gets no line") {
        val rig = Rig(replying(NOTHING_TO_REPORT))
        val r = rig.run(rig.task())
        rig.reports.list().shouldBeEmpty()
        r.summary shouldBe NOTHING_TO_REPORT
        r.isQuiet() shouldBe true
        rig.notified.shouldBeEmpty()
    }

    test("a failed run saves nothing and gets no line") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } throws IllegalStateException("model exploded")
        val rig = Rig(provider)
        val r = rig.run(rig.task())
        (r.outcome is RunOutcome.Failed) shouldBe true
        rig.reports.list().shouldBeEmpty()
        r.summary shouldBe ""
    }

    test("saveReport false: no report, prompt untouched, summary unchanged") {
        val requests = mutableListOf<CompletionRequest>()
        val provider = mockk<LLMProvider>()
        every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content("Three advisories overnight."))
        val rig = Rig(provider)
        val r = rig.run(rig.task(saveReport = false))
        rig.reports.list().shouldBeEmpty()
        r.summary shouldBe "Three advisories overnight."
        requests.first().messages.last { it.role == MessageRole.USER }.content shouldBe "what is new in advisories?"
    }

    test("saveReport true but no ReportStore: no report, prompt untouched, summary unchanged") {
        val requests = mutableListOf<CompletionRequest>()
        val provider = mockk<LLMProvider>()
        every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content("Three advisories overnight."))
        val rig = Rig(provider, withStore = false)
        val r = rig.run(rig.task())
        rig.reports.list().shouldBeEmpty()
        r.summary shouldBe "Three advisories overnight."
        requests.first().messages.last { it.role == MessageRole.USER }.content shouldBe "what is new in advisories?"
    }

    test("a watch task with saveReport ignores the flag") {
        val fetch = object : Tool {
            override val name = "fetch_url"
            override val description = "fetches"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "HTTP 200 https://x.io\n\nhello"
        }
        val rig = Rig(replying("unused"), extraTools = listOf(fetch))
        val r = rig.run(rig.task(TaskMode.Watch("https://x.io")))
        r.outcome shouldBe RunOutcome.Succeeded
        rig.reports.list().shouldBeEmpty()
        r.summary.startsWith("Report saved") shouldBe false
    }

    test("a report of the same task from another session inside the window is not taken as the run's own") {
        val rig = Rig(replying("Three advisories overnight."))
        val task = rig.task()
        val other = rig.reports.save("Other run", "schedule", "x", emptyList(), "another-session", null, taskId = task.id,
            nowMs = System.currentTimeMillis() + 60_000) // inside the run's window, and newer than anything the run saves
        val r = rig.run(task)
        val own = rig.reports.list().single { it.id != other.id }
        own.verified shouldBe false
        own.sessionId shouldBe r.sessionId
        r.summary.lines().first() shouldBe "Report saved: sophi reports show ${own.id}"
    }

    test("a failed fallback save leaves the run as it is: same outcome, reply as summary, no line") {
        val rig = Rig(replying("Three advisories overnight."))
        // a plain file where the reports directory should be: the save fails
        java.nio.file.Files.writeString(rig.reports.dir, "not a directory")
        val r = rig.run(rig.task())
        r.outcome shouldBe RunOutcome.Succeeded
        r.summary shouldBe "Three advisories overnight."
    }

    test("the report line comes before the plan-waiting line") {
        val deactivate = object : Tool {
            override val name = "okta__deactivate_user"
            override val description = "fake"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override fun reach(argumentsJson: String) = Reach.OUTSIDE_CHANGE
            override suspend fun execute(argumentsJson: String) = "done"
        }
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "okta__deactivate_user", "{}")))),
            flowOf(StreamEvent.Content("planned")),
        )
        val saved = mutableListOf<ChangePlan>()
        val rig = Rig(provider, extraTools = listOf(deactivate), planFirst = PlanFirst.OUTSIDE, savePendingPlan = { saved += it })
        val task = rig.tasks.add(ScheduledTask(name = "leavers", trigger = Trigger.Manual, mode = TaskMode.Recurring,
            prompt = "offboard", toolGrants = setOf("okta__deactivate_user"), saveReport = true))
        val r = rig.run(task)
        val report = rig.reports.list().single()
        r.summary.lines().size shouldBe 2
        r.summary.lines()[0] shouldBe "Report saved: sophi reports show ${report.id}"
        r.summary.lines()[1] shouldContain "Plan waiting for your approval"
        r.pendingPlanId shouldBe saved.single().id
    }

    test("a Skipped run (model unavailable) gets no fallback report and no line") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } throws ModelUnavailableException("gone")
        val rig = Rig(provider)
        val r = rig.run(rig.task())
        (r.outcome is RunOutcome.Skipped) shouldBe true
        rig.reports.list().shouldBeEmpty()
        r.summary shouldBe ""
    }

    test("a reports dir that can't be listed leaves a good run as it was: reply kept, no line") {
        val rig = Rig(replying("Three advisories overnight."))
        java.nio.file.Files.createDirectories(rig.reports.dir)
        val perms = java.nio.file.attribute.PosixFilePermissions.fromString("---------")
        java.nio.file.Files.setPosixFilePermissions(rig.reports.dir, perms)
        try {
            val r = rig.run(rig.task())
            r.outcome shouldBe RunOutcome.Succeeded
            r.summary shouldBe "Three advisories overnight."
        } finally {
            java.nio.file.Files.setPosixFilePermissions(rig.reports.dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
        }
        rig.reports.list().shouldBeEmpty()
    }

    test("a turn the budget stopped is Skipped with its message as the reply: no fallback report, no line") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } throws BudgetExceededException("[Stopped: the session's budget is spent]")
        val rig = Rig(provider)
        val r = rig.run(rig.task())
        r.outcome shouldBe RunOutcome.Skipped("[Stopped: the session's budget is spent]")
        r.summary shouldBe "[Stopped: the session's budget is spent]"
        rig.reports.list().shouldBeEmpty()
    }
})
