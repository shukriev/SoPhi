package dev.sophi.schedule.engine

import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.runbook.RunbookCall
import dev.sophi.core.runbook.RunbookScope
import dev.sophi.core.runbook.RunbookStopped
import dev.sophi.core.session.FileSessionManager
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
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import io.mockk.verify
import kotlin.io.path.createTempDirectory
import kotlin.time.Duration.Companion.milliseconds

class ScheduleEngineRunbookTest : FunSpec({
    class Fake(override val name: String, val reach: Reach) : Tool {
        var calls = 0
        override val description = name
        override val parametersJson = "{}"
        override fun riskLevel(argumentsJson: String) = if (reach == Reach.OUTSIDE_READ) RiskLevel.SAFE else RiskLevel.DESTRUCTIVE
        override fun reach(argumentsJson: String) = reach
        override suspend fun execute(argumentsJson: String): String { calls++; return "ok" }
    }

    fun plan() = ChangePlan("plan_rb", 1L, "offboard Ari", "s", reads = emptyList(), runbook = "offboard@3", steps = listOf(
        PlanStep(1, "b__write", "{}", RiskLevel.DESTRUCTIVE, false), PlanStep(2, "b__write", "{}", RiskLevel.DESTRUCTIVE, false)))

    class Rig(val engine: ScheduleEngine, val store: TaskStore, val notified: MutableList<RunRecord>, val replayed: MutableList<String>,
              val scopes: MutableList<RunbookScope>, val sessions: FileSessionManager, val read: Fake, val write: Fake,
              val sessionIds: MutableList<String>, val prepared: MutableList<String>)

    fun rig(waiting: ((String, String) -> ChangePlan?)? = null, taskTimeoutMs: Long = 300_000, prepare: (suspend (RunbookCall, RunbookScope) -> ChangePlan)?): Rig {
        val read = Fake("a__read", Reach.OUTSIDE_READ)
        val write = Fake("b__write", Reach.OUTSIDE_CHANGE)
        val sessionIds = mutableListOf<String>(); val prepared = mutableListOf<String>()
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val notified = mutableListOf<RunRecord>(); val replayed = mutableListOf<String>(); val scopes = mutableListOf<RunbookScope>()
        val sessions = FileSessionManager(createTempDirectory("rb-sessions"))
        val engine = ScheduleEngine(store, RunLog(home.resolve("runs.jsonl")), mockk(), ToolRegistry().register(read).register(write),
            sessions, Notifier { _, r -> notified += r }, model = "m", contextWindowTokens = 100_000,
            runChangePlan = { replayed += it; error("never") },
            prepareRunbook = prepare?.let { p -> { c, s, sid -> scopes += s; sessionIds += sid; prepared += c.name; p(c, s) } },
            waitingRunbookPlan = waiting, taskTimeoutMs = taskTimeoutMs)
        return Rig(engine, store, notified, replayed, scopes, sessions, read, write, sessionIds, prepared)
    }

    fun rbTask(r: Rig, mcp: Set<String>? = null, rules: List<PermissionRule> = emptyList(), runbook: RunbookCall? = RunbookCall("offboard", mapOf("name" to "Ari"))) =
        r.store.add(ScheduledTask(name = "leavers", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "offboard",
            runbook = runbook, mcpServers = mcp, rules = rules))

    test("a task with a runbook leaves a pending plan: waiting summary, notify once, nothing replayed or run") {
        val r = rig { _, _ -> plan() }
        val task = rbTask(r)
        val rec = r.engine.runNow(task.id)!!
        rec.outcome shouldBe RunOutcome.Succeeded
        rec.summary shouldBe planWaitingSummary(plan())
        rec.summary shouldBe "Plan waiting for your approval: 2 changes — sophi plans show plan_rb"
        rec.pendingPlanId shouldBe "plan_rb"
        r.notified.size shouldBe 1
        r.replayed.shouldBeEmpty()
        r.write.calls shouldBe 0
        r.sessions.list().shouldBeEmpty()
        r.sessionIds shouldBe listOf("schedule:${task.id}")
    }

    test("the scope is unattended and filtered by mcpServers") {
        val r = rig { _, _ -> plan() }
        r.engine.runNow(rbTask(r, mcp = setOf("a")).id)
        r.scopes.single().unattended shouldBe true
        r.scopes.single().tools.names().none { it.startsWith("b__") } shouldBe true
        r.scopes.single().tools.names().any { it.startsWith("a__") } shouldBe true
    }

    test("scope.call goes through the task's rules") {
        val r = rig { _, s -> s.call("a__read", "{}").let { if (it.denied) throw RunbookStopped("denied: ${it.result}") }; plan() }
        val rec = r.engine.runNow(rbTask(r, rules = listOf(PermissionRule(tool = "a__read", effect = Effect.DENY))).id)!!
        (rec.outcome as RunOutcome.Failed).error shouldContain "denied"
        r.read.calls shouldBe 0
    }

    test("a stop is a failed run and three in a row pause the task") {
        val r = rig { _, _ -> throw RunbookStopped("x") }
        val id = rbTask(r).id
        repeat(3) { (r.engine.runNow(id)!!.outcome as RunOutcome.Failed).error shouldBe "x" }
        r.store.get(id)!!.enabled shouldBe false
    }

    test("a stop's text is one clean capped line") {
        val r = rig { _, _ -> throw RunbookStopped("needs input name.\u001b[31m\nsecond" + "z".repeat(500)) }
        val error = (r.engine.runNow(rbTask(r).id)!!.outcome as RunOutcome.Failed).error
        error shouldContain "needs input name"
        error shouldNotContain "\u001b"
        error shouldNotContain "\n"
        (error.length <= 300) shouldBe true
    }

    test("nothing to change is a quiet success: logged, never notified") {
        val r = rig { _, _ -> throw RunbookStopped("no leavers today", nothingToChange = true) }
        val rec = r.engine.runNow(rbTask(r).id)!!
        rec.outcome shouldBe RunOutcome.Succeeded
        rec.isQuiet() shouldBe true
        rec.summary shouldContain "no leavers today"
        r.notified.shouldBeEmpty()
    }

    test("an unexpected error is one clean line") {
        val r = rig { _, _ -> throw IllegalStateException("boom\u001b[31m\nsecond") }
        val error = (r.engine.runNow(rbTask(r).id)!!.outcome as RunOutcome.Failed).error
        error shouldNotContain "\u001b"
        error shouldNotContain "\n"
    }

    test("no prepareRunbook is a failure naming the runbook") {
        val r = rig(prepare = null)
        (r.engine.runNow(rbTask(r).id)!!.outcome as RunOutcome.Failed).error shouldContain "offboard"
    }

    test("a plan from this runbook still pending is reported, not prepared again") {
        val r = rig(waiting = { _, name -> if (name == "offboard") plan() else null }) { _, _ -> error("must not prepare") }
        val rec = r.engine.runNow(rbTask(r).id)!!
        rec.outcome shouldBe RunOutcome.Succeeded
        rec.pendingPlanId shouldBe "plan_rb"
        rec.summary shouldBe planWaitingSummary(plan())
        r.prepared.shouldBeEmpty()
    }

    test("a task timeout after the plan was saved ends as the waiting run, not timed out") {
        var saved = false
        val r = rig(waiting = { _, _ -> plan().takeIf { saved } }, taskTimeoutMs = 100) { _, _ -> saved = true; kotlinx.coroutines.delay(5_000); plan() }
        val rec = r.engine.runNow(rbTask(r).id)!!
        rec.outcome shouldBe RunOutcome.Succeeded
        rec.pendingPlanId shouldBe "plan_rb"
        rec.summary shouldBe planWaitingSummary(plan())
    }

    test("a task timeout with no plan saved is still timed out") {
        val r = rig(taskTimeoutMs = 100) { _, _ -> kotlinx.coroutines.delay(5_000); plan() }
        (r.engine.runNow(rbTask(r).id)!!.outcome as RunOutcome.Failed).error shouldContain "timed out"
    }

    test("re-reporting a plan the task already reported is logged, not notified, and keeps its pendingPlanId") {
        val r = rig(waiting = { _, _ -> plan() }) { _, _ -> error("must not prepare") }
        val id = rbTask(r).id
        r.engine.runNow(id)!!.pendingPlanId shouldBe "plan_rb"
        r.engine.runNow(id)!!.pendingPlanId shouldBe "plan_rb"
        r.notified.size shouldBe 1
    }
})
