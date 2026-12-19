package dev.sophi.schedule.engine

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.ai.api.UnavailableProvider
import dev.sophi.core.agent.plan.StopCondition
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.Probe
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
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

class ScheduleEngineBudgetTest : FunSpec({
    val hour = 3_600_000L

    class FakeBash : Tool {
        val outputs = ArrayDeque<String>()
        override val name = "bash"
        override val description = "bash"
        override val parametersJson = "{}"
        override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
        override fun effects(argumentsJson: String) = setOf(EffectKind.PROCESS)
        override fun permissionSubjects(argumentsJson: String) = listOf(PermissionSubject("cmd"))
        override suspend fun execute(argumentsJson: String): String = outputs.removeFirstOrNull() ?: "0"
    }

    class Rig(val engine: ScheduleEngine, val store: TaskStore, val runLog: RunLog, val bash: FakeBash, val notified: MutableList<RunRecord>)

    fun rig(provider: LLMProvider, price: ((String, TokenUsage) -> Double)? = null, extra: Tool? = null): Rig {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val bash = FakeBash()
        val notified = mutableListOf<RunRecord>()
        val registry = ToolRegistry().apply { register(bash); extra?.let { register(it) } }
        val engine = ScheduleEngine(store, runLog, provider, registry, FileSessionManager(createTempDirectory("budget-test")),
            Notifier { _, r -> synchronized(notified) { notified += r } }, model = "m", contextWindowTokens = 100_000, price = price)
        return Rig(engine, store, runLog, bash, notified)
    }

    fun seed(r: Rig, taskId: String, vararg tokens: Long) = tokens.forEach {
        val at = System.currentTimeMillis() - hour
        r.runLog.append(RunRecord(taskId, at, at + 1_000, RunOutcome.Succeeded, "earlier", tokens = it, costUsd = 0.0))
    }

    fun recurring(r: Rig, cap: Long? = null, windowMs: Long = 86_400_000L, trigger: Trigger = Trigger.Manual, grants: Set<String> = emptySet()) =
        r.store.add(ScheduledTask(name = "r", trigger = trigger, mode = TaskMode.Recurring, prompt = "p",
            maxTokensPerWindow = cap, wallClockWindowMs = windowMs, toolGrants = grants))

    fun goal(r: Rig, cap: Long? = null, windowMs: Long = 86_400_000L, trigger: Trigger = Trigger.Manual) =
        r.store.add(ScheduledTask(name = "g", trigger = trigger, mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3),
            prompt = "p", maxTokensPerWindow = cap, wallClockWindowMs = windowMs))

    fun check(r: Rig, cap: Long? = null, trigger: Trigger = Trigger.Manual) =
        r.store.add(ScheduledTask(name = "db", trigger = trigger, prompt = "check", toolGrants = setOf("bash"), maxTokensPerWindow = cap,
            mode = TaskMode.Check(Probe.Command("pg_isready"), null, confirmRuns = 1)))

    val plan = """{"steps":[{"id":"s1","instruction":"do it"}]}"""

    test("a Recurring task over its token cap is Skipped before any model call") {
        val p = mockk<LLMProvider>()
        val r = rig(p)
        val t = recurring(r, cap = 20_000)
        seed(r, t.id, 15_000, 15_000)
        val rec = runBlocking { r.engine.runNow(t.id)!! }
        rec.outcome shouldBe RunOutcome.Skipped("token budget spent: 30000 of 20000 tokens in the last 24h")
        verify(exactly = 0) { p.stream(any()) }
        coVerify(exactly = 0) { p.complete(any()) }
    }

    test("records older than the window don't count") {
        val p = mockk<LLMProvider>()
        every { p.stream(any()) } returns flowOf(StreamEvent.Content("hi"), StreamEvent.Usage(TokenUsage(10, 5)))
        val r = rig(p)
        val t = recurring(r, cap = 20_000, windowMs = hour / 2)
        seed(r, t.id, 15_000, 15_000)
        runBlocking { r.engine.runNow(t.id)!! }.outcome shouldBe RunOutcome.Succeeded
    }

    test("a check over its cap still probes and alerts, without the explanation") {
        val p = mockk<LLMProvider>()
        val r = rig(p)
        val t = check(r, cap = 20_000)
        seed(r, t.id, 15_000, 15_000)
        r.bash.outputs += "no response\n__sophi_check_exit=2\n"
        val rec = runBlocking { r.engine.runNow(t.id)!! }
        rec.summary.lines() shouldBe listOf("Alert firing: db · exit 2", "(no explanation: budget spent)")
        rec.outcome shouldBe RunOutcome.Succeeded
        rec.check!!.explanation shouldBe null
        r.notified.size shouldBe 1
        coVerify(exactly = 0) { p.complete(any()) }
    }

    test("each record stores the run's tokens and costUsd") {
        val p = mockk<LLMProvider>()
        every { p.stream(any()) } returns flowOf(StreamEvent.Content("hi"), StreamEvent.Usage(TokenUsage(100, 20)))
        coEvery { p.complete(any()) } returns LLMResponse.Text("The disk is full.", TokenUsage(300, 7))
        val r = rig(p, price = { _, u -> (u.inputTokens + u.outputTokens) / 1e6 })
        val rt = recurring(r)
        runBlocking { r.engine.runNow(rt.id)!! }.let { it.tokens shouldBe 120L; it.costUsd!! shouldBe (120 / 1e6 plusOrMinus 1e-12) }
        r.runLog.forTask(rt.id).single().tokens shouldBe 120L
        val ct = check(r)
        r.bash.outputs += "x\n__sophi_check_exit=2\n"
        runBlocking { r.engine.runNow(ct.id)!! }.let { it.tokens shouldBe 307L; it.costUsd!! shouldBe (307 / 1e6 plusOrMinus 1e-12) }
    }

    test("every model request of a Goal run is counted, planner and critic calls included") {
        val p = mockk<LLMProvider>()
        val completes = AtomicInteger(); val streams = AtomicInteger()
        coEvery { p.complete(any()) } answers {
            val n = completes.incrementAndGet()
            LLMResponse.Text(if (n == 1) plan else "1.0", TokenUsage(10, 5))
        }
        every { p.stream(any()) } answers { streams.incrementAndGet(); flowOf(StreamEvent.Content("done"), StreamEvent.Usage(TokenUsage(10, 5))) }
        val r = rig(p)
        val rec = runBlocking { r.engine.runNow(goal(r).id)!! }
        completes.get() shouldBeGreaterThan 1
        streams.get() shouldBeGreaterThan 0
        rec.tokens shouldBe 15L * (completes.get() + streams.get())
    }

    test("a Goal run whose planner hits the cap mid-run is Skipped, and three in a row don't pause") {
        val p = mockk<LLMProvider>()
        coEvery { p.complete(any()) } answers {
            val req = firstArg<CompletionRequest>()
            LLMResponse.Text(if (req.messages.any { "Break the following goal" in it.content }) plan else "1.0", TokenUsage(15_000, 0))
        }
        every { p.stream(any()) } returns flowOf(StreamEvent.Content("done"), StreamEvent.Usage(TokenUsage(15_000, 0)))
        val r = rig(p)
        // A 1 ms window and a pause between runs: each run starts with nothing used, so each one runs out mid-run.
        val t = goal(r, cap = 20_000, windowMs = 1)
        val recs = runBlocking { (1..3).map { kotlinx.coroutines.delay(5); r.engine.runNow(t.id)!! } }
        recs.forEach { (it.outcome as RunOutcome.Skipped).reason shouldStartWith "token budget spent mid-run: " }
        recs.first().tokens shouldBe 30_000L
        r.store.get(t.id)!!.enabled shouldBe true
        r.store.get(t.id)!!.pausedReason shouldBe null
    }

    test("a Recurring turn the loop stopped for budget is Skipped") {
        val tool = object : Tool {
            override val name = "look"
            override val description = "look"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "seen"
        }
        val p = mockk<LLMProvider>()
        every { p.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "look", "{}"))), StreamEvent.Usage(TokenUsage(1_500, 0))),
            flowOf(StreamEvent.Content("never"), StreamEvent.Usage(TokenUsage(1, 1))),
        )
        val r = rig(p, extra = tool)
        val t = recurring(r, cap = 1_000, grants = setOf("look"))
        val rec = runBlocking { r.engine.runNow(t.id)!! }
        rec.outcome shouldBe RunOutcome.Skipped("token budget spent mid-run: 1500 of 1000 tokens in the last 24h")
        rec.tokens shouldBe 1_500L
        verify(exactly = 1) { p.stream(any()) }
    }

    test("an engine on UnavailableProvider runs a due check and sends its alert without the line") {
        val r = rig(UnavailableProvider("nothing answers on 127.0.0.1:1234"))
        val t = check(r, trigger = Trigger.Interval(60))
        r.bash.outputs += "no response\n__sophi_check_exit=2\n"
        val recs = runBlocking { r.engine.tickOnce(System.currentTimeMillis() + hour) }
        recs.single().taskId shouldBe t.id
        recs.single().summary.lines() shouldBe listOf("Alert firing: db · exit 2", "(no explanation: no model server)")
        r.notified.single().summary.lines().last() shouldBe "(no explanation: no model server)"
    }

    test("Recurring and Goal tasks are Skipped, never paused, and notify once for a run of skips") {
        val r = rig(UnavailableProvider("nothing answers on 127.0.0.1:1234"))
        val rt = recurring(r, trigger = Trigger.Interval(60))
        val gt = goal(r, trigger = Trigger.Interval(60))
        val now = System.currentTimeMillis()
        runBlocking { (1..3).forEach { r.engine.tickOnce(now + it * hour) } }
        listOf(rt, gt).forEach { t ->
            val runs = r.runLog.forTask(t.id)
            runs.size shouldBe 3
            runs.forEach { it.outcome shouldBe RunOutcome.Skipped("no model server: nothing answers on 127.0.0.1:1234") }
            r.store.get(t.id)!!.enabled shouldBe true
            r.store.get(t.id)!!.pausedReason shouldBe null
            r.notified.count { it.taskId == t.id } shouldBe 1
        }
    }

    test("two tasks run at once each count only their own tokens") {
        val p = mockk<LLMProvider>()
        every { p.stream(any()) } answers {
            val sys = firstArg<CompletionRequest>().messages.joinToString { it.content }
            val n = if ("task-a" in sys) 100 else 7
            flow { kotlinx.coroutines.delay(50); emit(StreamEvent.Content("ok")); emit(StreamEvent.Usage(TokenUsage(n, 0))) }
        }
        val r = rig(p)
        val a = r.store.add(ScheduledTask(name = "a", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "task-a"))
        val b = r.store.add(ScheduledTask(name = "b", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "task-b"))
        val recs = runBlocking { r.engine.tickOnce(System.currentTimeMillis() + hour) }
        recs.single { it.taskId == a.id }.tokens shouldBe 100L
        recs.single { it.taskId == b.id }.tokens shouldBe 7L
        recs.forEach { it.outcome.shouldBeInstanceOf<RunOutcome.Succeeded>() }
    }
})
