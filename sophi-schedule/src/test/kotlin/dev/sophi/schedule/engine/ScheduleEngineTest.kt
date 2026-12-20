package dev.sophi.schedule.engine

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.agent.plan.StopCondition
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.NoopNotifier
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlin.io.path.createTempDirectory
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_CONTEXT_WINDOW = 100_000

class ScheduleEngineTest : FunSpec({
    fun engine(
        provider: LLMProvider,
        notifier: Notifier = NoopNotifier,
        maxConcurrentTasks: Int = 4,
        taskTimeoutMs: Long = 300_000,
        registry: ToolRegistry = ToolRegistry(),
        criticEnabled: Boolean = true,
        planLog: dev.sophi.core.agent.plan.PlanLog? = null,
        audit: dev.sophi.core.audit.AuditSink? = null
    ): Triple<ScheduleEngine, TaskStore, RunLog> {
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, registry,
            FileSessionManager(createTempDirectory("schedule-engine-test")),
            notifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            maxConcurrentTasks = maxConcurrentTasks, taskTimeoutMs = taskTimeoutMs,
            criticEnabled = criticEnabled, planLog = planLog, audit = audit
        )
        return Triple(engine, taskStore, runLog)
    }

    test("a Goal-mode task's tool call is observable through a PluginRegistry-backed bridge") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(
                listOf(dev.sophi.ai.api.ToolCall("c1", "some_tool", "{}"))
            )),
            flowOf(StreamEvent.Content("done"))
        )
        coEvery { provider.complete(any()) } returnsMany listOf(
            LLMResponse.Text("""{"steps":[{"id":"s1","instruction":"call some_tool"}]}""", TokenUsage(1, 1)),
            LLMResponse.Text("1.0", TokenUsage(1, 1)),
            LLMResponse.Text("YES", TokenUsage(1, 1))
        )
        val events = mutableListOf<dev.sophi.extensions.HookContext>()
        val plugin = object : dev.sophi.extensions.SophiPlugin {
            override val name = "recorder"
            override fun hooks(): List<dev.sophi.extensions.AgentHook> = listOf(
                object : dev.sophi.extensions.AgentHook {
                    override val point = dev.sophi.extensions.HookPoint.BEFORE_TOOL
                    override suspend fun invoke(context: dev.sophi.extensions.HookContext) { events.add(context) }
                }
            )
        }
        val pluginRegistry = dev.sophi.extensions.PluginRegistry().register(plugin)
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-onevent-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            pluginRegistry = pluginRegistry
        )
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(stopCondition = StopCondition.LlmJudged, maxIterations = 3),
            prompt = "call some_tool"
        ))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        events.map { it.toolName } shouldContain "some_tool"
    }

    test("a Goal-mode run persists its plan to PlanLog and records the planId on RunRecord") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("done"))
        coEvery { provider.complete(any()) } returnsMany listOf(
            LLMResponse.Text("""{"steps":[{"id":"s1","instruction":"do it"}]}""", TokenUsage(1, 1)),
            LLMResponse.Text("1.0", TokenUsage(1, 1)),
            LLMResponse.Text("YES", TokenUsage(1, 1))
        )
        val plansDir = tempdir().toPath()
        val planLog = dev.sophi.core.agent.plan.PlanLog(plansDir)
        val (engine, taskStore, _) = engine(provider, planLog = planLog)
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(stopCondition = StopCondition.LlmJudged, maxIterations = 3),
            prompt = "ship it"
        ))

        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        record?.planId shouldNotBe null
        val versions = planLog.versions(record!!.planId!!)
        versions shouldHaveSize 1
        versions.single().steps.single().id shouldBe "s1"
    }

    test("runNow() dispatches AFTER_TURN with the task's prompt and the run's summary, for Recurring mode") {
        val provider = mockk<LLMProvider>()
        coEvery { provider.complete(any()) } returns LLMResponse.Text("the answer", TokenUsage(1, 1))
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("the answer"))

        val seen = mutableListOf<dev.sophi.extensions.HookContext>()
        val fakePlugin = object : dev.sophi.extensions.SophiPlugin {
            override val name = "fake"
            override fun hooks() = listOf(object : dev.sophi.extensions.AgentHook {
                override val point = dev.sophi.extensions.HookPoint.AFTER_TURN
                override suspend fun invoke(context: dev.sophi.extensions.HookContext) { seen += context }
            })
        }
        val pluginRegistry = dev.sophi.extensions.PluginRegistry().register(fakePlugin)

        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            pluginRegistry = pluginRegistry
        )
        val task = taskStore.add(
            ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "do the thing")
        )

        engine.runNow(task.id)

        seen shouldHaveSize 1
        seen.single().userInput shouldBe "do the thing"
        seen.single().assistantReply shouldBe "the answer"
    }

    test("a plugin's AFTER_TURN hook throwing does not turn a successful run into RunOutcome.Failed") {
        val provider = mockk<LLMProvider>()
        coEvery { provider.complete(any()) } returns LLMResponse.Text("fine", TokenUsage(1, 1))
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("fine"))

        val throwingPlugin = object : dev.sophi.extensions.SophiPlugin {
            override val name = "throws"
            override fun hooks() = listOf(object : dev.sophi.extensions.AgentHook {
                override val point = dev.sophi.extensions.HookPoint.AFTER_TURN
                override suspend fun invoke(context: dev.sophi.extensions.HookContext) {
                    error("boom")
                }
            })
        }
        val pluginRegistry = dev.sophi.extensions.PluginRegistry().register(throwingPlugin)

        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            pluginRegistry = pluginRegistry
        )
        val task = taskStore.add(
            ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "do the thing")
        )

        val record = engine.runNow(task.id)

        record?.outcome shouldBe RunOutcome.Succeeded
    }

    test("a Recurring task's prompt includes plugin-contributed context (lessons, memory)") {
        val provider = mockk<LLMProvider>()
        val requests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } answers {
            requests.add(firstArg())
            flowOf(StreamEvent.Content("done"))
        }
        val contributor = object : dev.sophi.extensions.SophiPlugin, dev.sophi.extensions.ContextContributor {
            override val name = "recorder"
            override fun hooks(): List<dev.sophi.extensions.AgentHook> = emptyList()
            override suspend fun contribute(sessionId: String, userInput: String) =
                "lesson: always double-check the invoice total"
        }
        val pluginRegistry = dev.sophi.extensions.PluginRegistry().register(contributor)
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-recurring-context-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            pluginRegistry = pluginRegistry
        )
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "do the thing"
        ))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        requests.single().systemPrompt shouldContain "always double-check the invoice total"
    }

    test("a Goal-mode task's plan generation includes plugin-contributed context") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("done"))
        val prompts = mutableListOf<String>()
        coEvery { provider.complete(any()) } coAnswers {
            prompts.add(firstArg<CompletionRequest>().messages.first().content)
            when (prompts.size) {
                1 -> LLMResponse.Text("""{"steps":[{"id":"s1","instruction":"do it"}]}""", TokenUsage(1, 1))
                2 -> LLMResponse.Text("1.0", TokenUsage(1, 1))
                else -> LLMResponse.Text("YES", TokenUsage(1, 1))
            }
        }
        val contributor = object : dev.sophi.extensions.SophiPlugin, dev.sophi.extensions.ContextContributor {
            override val name = "recorder"
            override fun hooks(): List<dev.sophi.extensions.AgentHook> = emptyList()
            override suspend fun contribute(sessionId: String, userInput: String) =
                "lesson: always double-check the invoice total"
        }
        val pluginRegistry = dev.sophi.extensions.PluginRegistry().register(contributor)
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-goal-context-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            pluginRegistry = pluginRegistry
        )
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(stopCondition = StopCondition.LlmJudged, maxIterations = 3),
            prompt = "do it"
        ))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        prompts.first() shouldContain "always double-check the invoice total"
    }

    test("tickOnce runs a due Recurring task and records a Succeeded run") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("checked, nothing new"))
        val (engine, taskStore, runLog) = engine(provider)
        // Trigger.Once(atMs = 0L) makes nextRunAtMs deterministic (0), so tickOnce(nowMs = 1L) is due.
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "check"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.Succeeded
    }

    test("notifier is not called when a Recurring task's summary is the NO_RESCUE_NEEDED sentinel") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("NO_RESCUE_NEEDED"))
        val notified = mutableListOf<RunRecord>()
        val recordingNotifier = Notifier { _, run -> notified.add(run) }
        val (engine, taskStore, _) = engine(provider, notifier = recordingNotifier)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "check"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified shouldBe emptyList()
    }

    test("a quiet reply in a local model's shape (think block, bold, trailing period) is logged as a success, not notified") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("<think>disk-usage.txt says 42%, below 90.</think>\n\n **`$NOTHING_TO_REPORT`.** \n"))
        val notified = mutableListOf<RunRecord>()
        val (engine, taskStore, runLog) = engine(provider, notifier = Notifier { _, run -> notified.add(run) })
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "tell me only when usage is above 90%"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified shouldBe emptyList()
        val run = runLog.forTask(task.id).single()
        run.outcome shouldBe RunOutcome.Succeeded
        run.summary shouldBe NOTHING_TO_REPORT
        run.isQuiet() shouldBe true
    }

    test("a recurring run's system prompt tells the model how to stay quiet") {
        val provider = mockk<LLMProvider>()
        val requests = mutableListOf<CompletionRequest>()
        every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content("Usage is 95%"))
        val (engine, taskStore, _) = engine(provider)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        requests.first().systemPrompt!! shouldContain "reply with exactly $NOTHING_TO_REPORT"
    }

    test("a reply whose first line is the quiet token is quiet; the rest is kept in the record, not notified") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("<think>x</think>\n**$NOTHING_TO_REPORT**\n\nAll 3 feeds checked, no changes."))
        val notified = mutableListOf<RunRecord>()
        val (engine, taskStore, runLog) = engine(provider, notifier = Notifier { _, run -> notified.add(run) })
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified shouldBe emptyList()
        val run = runLog.forTask(task.id).single()
        run.summary shouldBe "$NOTHING_TO_REPORT\n\nAll 3 feeds checked, no changes."
        run.isQuiet() shouldBe true
    }

    test("the quiet token in the middle of real content does not make a run quiet") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("Feed B has a new post.\n$NOTHING_TO_REPORT for feeds A and C."))
        val notified = mutableListOf<RunRecord>()
        val (engine, taskStore, _) = engine(provider, notifier = Notifier { _, run -> notified.add(run) })
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified shouldHaveSize 1
        notified.single().isQuiet() shouldBe false
    }

    test("a goal-mode run's planner is told how to stay quiet, and a met goal whose last step has nothing to report is not notified") {
        val provider = mockk<LLMProvider>()
        val requests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("$NOTHING_TO_REPORT."))
        coEvery { provider.complete(capture(requests)) } returnsMany listOf(
            LLMResponse.Text("""{"steps":[{"id":"s1","instruction":"check the feeds; if nothing is new reply $NOTHING_TO_REPORT"}]}""", TokenUsage(1, 1)),
            LLMResponse.Text("1.0", TokenUsage(1, 1)),
            LLMResponse.Text("YES", TokenUsage(1, 1))
        )
        val notified = mutableListOf<RunRecord>()
        val (engine, taskStore, runLog) = engine(provider, notifier = Notifier { _, run -> notified.add(run) })
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual,
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "tell me about new feed posts"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        requests.first().messages.joinToString { it.content } shouldContain "replies with exactly $NOTHING_TO_REPORT"
        notified shouldBe emptyList()
        val run = runLog.forTask(task.id).single()
        run.outcome shouldBe RunOutcome.GoalMet
        run.summary shouldBe NOTHING_TO_REPORT
    }

    test("an exhausted goal is notified even if its last step said nothing to report") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content(NOTHING_TO_REPORT))
        // Same shape as the temperature-ladder test below: "0.9" passes the critic, never the judge.
        coEvery { provider.complete(any()) } returns LLMResponse.Text("0.9", TokenUsage(1, 1))
        val notified = mutableListOf<RunRecord>()
        val (engine, taskStore, _) = engine(provider, notifier = Notifier { _, run -> notified.add(run) })
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual,
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "p"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified.single().outcome shouldBe RunOutcome.GoalExhausted
    }

    test("notifier still fires for a Recurring task with real content") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("Flight tomorrow — you usually forget your passport"))
        val notified = mutableListOf<RunRecord>()
        val recordingNotifier = Notifier { _, run -> notified.add(run) }
        val (engine, taskStore, _) = engine(provider, notifier = recordingNotifier)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "check"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified shouldHaveSize 1
    }

    test("notifier still fires on a Failed run even if summary happens to be empty") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } throws RuntimeException("boom")
        val notified = mutableListOf<RunRecord>()
        val recordingNotifier = Notifier { _, run -> notified.add(run) }
        val (engine, taskStore, _) = engine(provider, notifier = recordingNotifier)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "check"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        notified shouldHaveSize 1
        notified.single().outcome.shouldBeInstanceOf<RunOutcome.Failed>()
    }

    test("tickOnce skips a task whose nextRunAtMs is in the future") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("x"))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Interval(3600), mode = TaskMode.Recurring, prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = System.currentTimeMillis()) }
        runLog.forTask(task.id) shouldBe emptyList()
    }

    test("tickOnce lets a task run a tool that's in its toolGrants, unattended") {
        var executed = false
        val grantedTool = object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { executed = true; return "ran" }
        }
        val provider = mockk<LLMProvider>()
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1)
                flowOf(StreamEvent.ToolCallsReady(listOf(
                    dev.sophi.ai.api.ToolCall("c1", "danger", "{}")
                )))
            else
                flowOf(StreamEvent.Content("done"))
        }
        val (engine, taskStore, runLog) = engine(provider, registry = ToolRegistry().register(grantedTool))
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "run it",
            toolGrants = setOf("danger")
        ))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        executed shouldBe true
        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.Succeeded
    }

    test("a task's own deny rules beat its grants: a granted tool the task's rules deny never runs") {
        var executed = false
        val granted = object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { executed = true; return "ran" }
        }
        val provider = mockk<LLMProvider>()
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1) flowOf(StreamEvent.ToolCallsReady(listOf(dev.sophi.ai.api.ToolCall("c1", "danger", "{}"))))
            else flowOf(StreamEvent.Content("done"))
        }
        val (engine, taskStore, _) = engine(provider, registry = ToolRegistry().register(granted))
        taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "run it",
            toolGrants = setOf("danger"),
            rules = listOf(dev.sophi.core.permissions.PermissionRule(kind = dev.sophi.core.tools.EffectKind.NETWORK,
                effect = dev.sophi.core.permissions.Effect.DENY)),
        ))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        executed shouldBe false
    }

    test("tickOnce denies a tool that's not in the task's toolGrants, unattended") {
        var executed = false
        val ungranted = object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { executed = true; return "ran" }
        }
        val provider = mockk<LLMProvider>()
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1)
                flowOf(StreamEvent.ToolCallsReady(listOf(
                    dev.sophi.ai.api.ToolCall("c1", "danger", "{}")
                )))
            else
                flowOf(StreamEvent.Content("done"))
        }
        val (engine, taskStore, _) = engine(provider, registry = ToolRegistry().register(ungranted))
        taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "run it",
            toolGrants = emptySet()
        ))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        executed shouldBe false
    }

    test("tickOnce runs multiple due tasks concurrently, not sequentially") {
        val provider = mockk<LLMProvider>()
        val inFlight = AtomicInteger(0)
        val maxObservedConcurrency = AtomicInteger(0)
        every { provider.stream(any()) } returns flow {
            val now = inFlight.incrementAndGet()
            maxObservedConcurrency.updateAndGet { maxOf(it, now) }
            kotlinx.coroutines.delay(50)
            inFlight.decrementAndGet()
            emit(StreamEvent.Content("done"))
        }
        val (engine, taskStore, _) = engine(provider, maxConcurrentTasks = 4)
        taskStore.add(ScheduledTask(name = "a", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p"))
        taskStore.add(ScheduledTask(name = "b", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        (maxObservedConcurrency.get() >= 2) shouldBe true
    }

    test("one task's failure does not abort the tick or other due tasks") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } throws RuntimeException("LLM unreachable")
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        val record = runLog.forTask(task.id).single()
        (record.outcome is RunOutcome.Failed) shouldBe true
    }

    test("a Goal-mode task runs via PlanRunner and records GoalMet") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("did the thing"))
        coEvery { provider.complete(any()) } returns LLMResponse.Text("YES", TokenUsage(1, 1))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "goal-task", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "do it"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.GoalMet
    }

    test("a Goal-mode task with criticEnabled=false still runs successfully (step critic wiring doesn't break the path)") {
        // The precise "the step critic's LLM call is actually skipped" verification lives in
        // sophi-core's BuildPlanRunnerTest, where the call sequence is simple enough to pin down
        // exactly. Goal-mode here also runs TreePlanner's multiple candidate planners plus
        // LlmPlanCritic (unaffected by criticEnabled, which only gates the *step* critic), so an
        // exact provider.complete() call count would be asserting on machinery this flag doesn't
        // touch — this test only confirms the wiring doesn't break the path.
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("did the thing"))
        coEvery { provider.complete(any()) } returns LLMResponse.Text("YES", TokenUsage(1, 1))
        val (engine, taskStore, runLog) = engine(provider, criticEnabled = false)
        val task = taskStore.add(ScheduledTask(
            name = "goal-task-no-critic", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "do it"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.GoalMet
    }

    test("runNow executes a task immediately regardless of nextRunAtMs and returns its RunRecord") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("manual run"))
        val (engine, taskStore, _) = engine(provider)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }
        record?.outcome shouldBe RunOutcome.Succeeded
    }

    test("runNow returns null for an unknown task id") {
        val provider = mockk<LLMProvider>()
        val (engine, _, _) = engine(provider)
        val record = kotlinx.coroutines.runBlocking { engine.runNow("no-such-id") }
        record shouldBe null
    }

    test("notifier is called once per completed run") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("x"))
        val notified = mutableListOf<String>()
        val (engine, taskStore, _) = engine(provider, notifier = Notifier { task, _ -> notified.add(task.id) })
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }
        notified shouldBe listOf(task.id)
    }

    test("a run exceeding taskTimeoutMs is recorded as Failed with a clear timeout message, not hung forever") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flow {
            kotlinx.coroutines.delay(500)
            emit(StreamEvent.Content("too late"))
        }
        val (engine, taskStore, _) = engine(provider, taskTimeoutMs = 50)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }
        (record?.outcome is RunOutcome.Failed) shouldBe true
        (record?.outcome as RunOutcome.Failed).error shouldContain "timed out"
    }

    test("maxTokens is configurable and threaded into every task's AgentConfig") {
        val provider = mockk<LLMProvider>()
        var capturedMaxTokens: Int? = null
        every { provider.stream(any()) } answers {
            capturedMaxTokens = firstArg<CompletionRequest>().maxTokens
            flowOf(StreamEvent.Content("x"))
        }
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-maxtokens-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW, maxTokens = 8192
        )
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }
        capturedMaxTokens shouldBe 8192
    }

    test("systemPrompt is configurable and threaded into every task's AgentConfig") {
        val provider = mockk<LLMProvider>()
        var capturedSystemPrompt: String? = null
        every { provider.stream(any()) } answers {
            capturedSystemPrompt = firstArg<CompletionRequest>().systemPrompt
            flowOf(StreamEvent.Content("x"))
        }
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry(),
            FileSessionManager(createTempDirectory("schedule-engine-systemprompt-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            systemPrompt = "be careful"
        )
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }
        capturedSystemPrompt!! shouldContain "be careful"
    }

    test("one task timing out does not abort concurrently-running tasks in the same tick") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } answers {
            val req = firstArg<CompletionRequest>()
            if (req.messages.first().content == "slow") {
                flow {
                    kotlinx.coroutines.delay(500)
                    emit(StreamEvent.Content("too late"))
                }
            } else {
                flowOf(StreamEvent.Content("fast"))
            }
        }
        val (engine, taskStore, runLog) = engine(provider, taskTimeoutMs = 50)
        val slow = taskStore.add(ScheduledTask(name = "slow", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "slow"))
        val fast = taskStore.add(ScheduledTask(name = "fast", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "fast"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        (runLog.forTask(slow.id).single().outcome is RunOutcome.Failed) shouldBe true
        runLog.forTask(fast.id).single().outcome shouldBe RunOutcome.Succeeded
    }

    test("a due Cron-triggered task fires via tickOnce and records a Succeeded run") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("checked cron task"))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Cron("0 9 * * *"), mode = TaskMode.Recurring, prompt = "check"))
        // add() computes a future nextRunAtMs for a Cron trigger; force it due, the same
        // way the Trigger.Once(atMs = 0L) tests elsewhere in this file already do.
        taskStore.update(task.id) { it.copy(nextRunAtMs = 1L) }
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 2L) }
        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.Succeeded
    }

    test("a Goal-mode task's initial planning is not branched — plan() stays at temperature 0.0") {
        val provider = mockk<LLMProvider>()
        val requests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("did the thing"))
        coEvery { provider.complete(capture(requests)) } returns LLMResponse.Text("YES", TokenUsage(1, 1))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "goal-task", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "do it"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.GoalMet
        // A run that never fails a step never replans, so the search must not have fired:
        // every completion here belongs to plan()/critic/judge, all at temperature 0.0.
        requests.all { it.temperature == 0.0 } shouldBe true
    }

    test("an unmet stop condition fans the replan out across the temperature ladder") {
        val provider = mockk<LLMProvider>()
        val requests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("tried and got nowhere"))
        // "0.9" is chosen to reach replan specifically. A *failed* step does NOT replan first:
        // PlanRunner tries decomposition ahead of it (canDecompose, ADR-020), so a low score
        // routes into a sub-plan instead of the search. At 0.9 StepCritic marks the step Done,
        // every step completes, and the LlmJudged stop condition then fails ("0.9" is not
        // "YES") — which is the branch that always replans. The run ends Exhausted once
        // RunBudget drains.
        coEvery { provider.complete(capture(requests)) } returns LLMResponse.Text("0.9", TokenUsage(1, 1))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "goal-task", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "do it"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        runLog.forTask(task.id).single().outcome shouldBe RunOutcome.GoalExhausted
        // The proof the search is wired into production, not merely compiled: candidate tails
        // were requested at the non-zero ladder temperatures, which only TreePlanner does.
        requests.map { it.temperature }.toSet() shouldContain 0.7
        requests.map { it.temperature }.toSet() shouldContain 1.0
    }

    test("the ToT search kill switch collapses the ladder to a single delegate when disabled") {
        // TreePlanner short-circuits on one delegate, so listOf(0.0) IS byte-identical
        // pre-search behaviour — the off switch needs no change inside TreePlanner itself.
        listOf("false", "FALSE", "False", "0").forEach { disabling ->
            planSearchTemperatures { if (it == "SOPHI_TOT_SEARCH_ENABLED") disabling else null }
                .shouldBe(listOf(0.0))
        }
    }

    test("the ToT search stays on when the kill switch is unset or set to anything else") {
        val ladder = listOf(0.0, 0.7, 1.0)
        planSearchTemperatures { null } shouldBe ladder
        // Fails safe toward ON: only an explicit false/0 disables, so a typo or a stray value
        // can't silently switch off a feature under probation review without anyone noticing.
        listOf("true", "1", "yes", "", "nonsense").forEach { value ->
            planSearchTemperatures { if (it == "SOPHI_TOT_SEARCH_ENABLED") value else null }
                .shouldBe(ladder)
        }
    }

    test("a Goal-mode run records how many times it replanned") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("did some work"))
        // "0.9" marks every step Done but never satisfies the LlmJudged stop condition, so the
        // run takes the always-replan branch repeatedly until RunBudget drains. See the
        // temperature-ladder test above for why a *failed* step would decompose instead.
        coEvery { provider.complete(any()) } returns LLMResponse.Text("0.9", TokenUsage(1, 1))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "goal-task", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "do it"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        val record = runLog.forTask(task.id).single()
        record.outcome shouldBe RunOutcome.GoalExhausted
        (record.replans ?: -1) shouldBeGreaterThan 0
        // 0, not null: this run reached the search, and no step failure was intercepted by
        // ADR-020 decomposition. The two counts together are what tell those paths apart.
        record.decompositions shouldBe 0
    }

    test("a Recurring run leaves the plan counts null, distinguishing it from a zero-replan goal") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("done"))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "recurring-task", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Recurring, prompt = "check"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        val record = runLog.forTask(task.id).single()
        record.outcome shouldBe RunOutcome.Succeeded
        record.replans shouldBe null
        record.decompositions shouldBe null
    }

    test("tickOnce fails closed when a task's subagentType matches no AgentDefinition, instead of falling back to the full unscoped registry") {
        val dangerTool = object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "ran"
        }
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("should never run"))
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, provider, ToolRegistry().register(dangerTool),
            FileSessionManager(createTempDirectory("schedule-engine-unknown-subagent-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW,
            agentDefinitions = emptyList()
        )
        val task = taskStore.add(ScheduledTask(
            name = "orphaned", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p",
            subagentType = "ghost"
        ))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        val record = runLog.forTask(task.id).single()
        (record.outcome is RunOutcome.Failed) shouldBe true
        (record.outcome as RunOutcome.Failed).error shouldContain "ghost"
        (record.outcome as RunOutcome.Failed).error shouldContain "orphaned"
    }

    test("plan counts survive a RunLog write/read round trip") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("did some work"))
        coEvery { provider.complete(any()) } returns LLMResponse.Text("0.9", TokenUsage(1, 1))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "goal-task", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 3), prompt = "do it"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        // forTask() decodes from JSONL, so a non-null count here proves the field is actually
        // serialised and not merely held in memory.
        runLog.forTask(task.id).single().replans shouldNotBe null
    }

    test("runNow captures the session id it created into the RunRecord on success") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("done"))
        val (engine, taskStore, _) = engine(provider)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        record?.sessionId shouldNotBe null
    }

    test("a run that times out still records the session id it had already created") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flow {
            kotlinx.coroutines.delay(500)
            emit(StreamEvent.Content("too late"))
        }
        val (engine, taskStore, _) = engine(provider, taskTimeoutMs = 50)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        record?.sessionId shouldNotBe null
    }

    test("a run that throws still records the session id it had already created") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } throws RuntimeException("LLM unreachable")
        val (engine, taskStore, _) = engine(provider)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        record?.sessionId shouldNotBe null
    }

    test("tickOnce skips a task whose wall-clock budget for the trailing window is already exhausted, without calling the provider") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("should never run"))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p",
            maxWallClockMsPerWindow = 1000L, wallClockWindowMs = 3600_000L
        ))
        val now = System.currentTimeMillis()
        runLog.append(RunRecord(task.id, startedAtMs = now - 2000, finishedAtMs = now - 1000, outcome = RunOutcome.Succeeded, summary = "prior run"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        val record = runLog.forTask(task.id).last()
        (record.outcome as RunOutcome.Skipped).reason shouldContain "budget"
        record.sessionId shouldBe null
        coVerify(exactly = 0) { provider.stream(any()) }
    }

    test("tickOnce still runs a task whose cumulative wall-clock usage is under budget") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("ran fine"))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p",
            maxWallClockMsPerWindow = 10_000L, wallClockWindowMs = 3600_000L
        ))
        val now = System.currentTimeMillis()
        runLog.append(RunRecord(task.id, startedAtMs = now - 2000, finishedAtMs = now - 1000, outcome = RunOutcome.Succeeded, summary = "prior run"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        runLog.forTask(task.id).last().outcome shouldBe RunOutcome.Succeeded
    }

    test("tickOnce ignores prior runs outside the trailing window when checking the wall-clock budget") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("ran fine"))
        val (engine, taskStore, runLog) = engine(provider)
        val task = taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "p",
            maxWallClockMsPerWindow = 1000L, wallClockWindowMs = 60_000L
        ))
        val now = System.currentTimeMillis()
        // Well outside the 60s trailing window — must not count toward the budget.
        runLog.append(RunRecord(task.id, startedAtMs = now - 120_000, finishedAtMs = now - 119_000, outcome = RunOutcome.Succeeded, summary = "old run"))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        runLog.forTask(task.id).last().outcome shouldBe RunOutcome.Succeeded
    }

    test("a scheduled task's tool calls are audited, the granted one under rule grant") {
        val grantedTool = object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "ran"
        }
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(dev.sophi.ai.api.ToolCall("c1", "danger", "{}")))),
            flowOf(StreamEvent.Content("done"))
        )
        val entries = mutableListOf<dev.sophi.core.audit.AuditEntry>()
        val (engine, taskStore, _) = engine(provider, registry = ToolRegistry().register(grantedTool), audit = { entries += it })
        taskStore.add(ScheduledTask(
            name = "t", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Recurring, prompt = "run it",
            toolGrants = setOf("danger")
        ))

        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }

        entries.single().let { it.tool shouldBe "danger"; it.rule shouldBe "grant"; it.outcome shouldBe "ok" }
    }

    fun flowEngine(runFlow: (suspend (String) -> String)?): Triple<ScheduleEngine, TaskStore, RunLog> {
        val home = tempdir().toPath()
        val taskStore = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val engine = ScheduleEngine(
            taskStore, runLog, mockk<LLMProvider>(), ToolRegistry(), FileSessionManager(createTempDirectory("schedule-flow-test")),
            NoopNotifier, model = "m", contextWindowTokens = TEST_CONTEXT_WINDOW, runFlow = runFlow,
        )
        return Triple(engine, taskStore, runLog)
    }

    test("a Flow task fires its flow instead of a model turn") {
        val fired = mutableListOf<String>()
        val (engine, taskStore, runLog) = flowEngine { id -> fired += id; "Flow Morning: run run-00000001 done" }
        val task = taskStore.add(ScheduledTask(name = "flow: Morning", trigger = Trigger.Once(atMs = 0L),
            mode = TaskMode.Flow("art-00000001"), prompt = "Run flow Morning"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        fired shouldBe listOf("art-00000001")
        runLog.forTask(task.id).last().let { it.outcome shouldBe RunOutcome.Succeeded; it.summary shouldBe "Flow Morning: run run-00000001 done" }
    }

    test("a Flow task fails, saying why, when the flow can't start or the scheduler can't run flows") {
        val (engine, taskStore, runLog) = flowEngine { throw IllegalStateException("approve this flow first") }
        val task = taskStore.add(ScheduledTask(name = "f", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Flow("art-00000001"), prompt = "p"))
        kotlinx.coroutines.runBlocking { engine.tickOnce(nowMs = 1L) }
        runLog.forTask(task.id).last().outcome shouldBe RunOutcome.Failed("approve this flow first")

        val (none, tasks2, log2) = flowEngine(null)
        val t2 = tasks2.add(ScheduledTask(name = "f", trigger = Trigger.Once(atMs = 0L), mode = TaskMode.Flow("art-00000001"), prompt = "p"))
        kotlinx.coroutines.runBlocking { none.tickOnce(nowMs = 1L) }
        log2.forTask(t2.id).last().outcome shouldBe RunOutcome.Failed("flow art-00000001 can't run: this scheduler has no flow engine")
    }
})
