package dev.sophi.schedule.engine

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.agent.plan.StopCondition
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.core.undo.CheckpointStore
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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ScheduleEngineCheckpointTest : FunSpec({

    /** A DESTRUCTIVE tool that overwrites a.txt, the kind of call a checkpoint must cover. */
    fun writeA(workspace: Path) = object : Tool {
        override val name = "write_a"
        override val description = "overwrites a.txt"
        override val parametersJson = "{}"
        override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
        override suspend fun execute(argumentsJson: String): String { workspace.resolve("a.txt").writeText("after"); return "ok" }
    }

    fun writesThenAnswers(provider: LLMProvider) {
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "write_a", "{}")))),
            flowOf(StreamEvent.Content("done"))
        )
    }

    class Setup(val engine: ScheduleEngine, val tasks: TaskStore, val sessions: FileSessionManager, val workspace: Path, val store: CheckpointStore)

    fun setup(provider: LLMProvider, checkpointsHome: Path = tempdir().toPath().resolve("checkpoints"), warnings: MutableList<String> = mutableListOf()): Setup {
        val home = tempdir().toPath()
        val workspace = Files.createDirectories(tempdir().toPath().resolve("project"))
        workspace.resolve("a.txt").writeText("before")
        val store = CheckpointStore(workspace, checkpointsHome = checkpointsHome, home = home, onWarning = { warnings += it })
        val tasks = TaskStore(home.resolve("tasks.json"))
        val sessions = FileSessionManager(home.resolve("sessions"))
        val engine = ScheduleEngine(
            tasks, RunLog(home.resolve("runs.jsonl")), provider, ToolRegistry().register(writeA(workspace)), sessions,
            object : Notifier { override fun notify(task: ScheduledTask, run: RunRecord) {} },
            model = "m", contextWindowTokens = 100_000, checkpoints = store
        )
        return Setup(engine, tasks, sessions, workspace, store)
    }

    fun Setup.checkpointIds(): List<String> =
        sessions.list().flatMap { sessions.load(it.id).entries }.mapNotNull { it.metadata["checkpoint"] }

    test("a recurring run that writes a file can be undone") {
        val provider = mockk<LLMProvider>()
        writesThenAnswers(provider)
        val s = setup(provider)
        val task = s.tasks.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring,
            prompt = "write it", toolGrants = setOf("write_a")))

        runBlocking { s.engine.runNow(task.id) }

        s.workspace.resolve("a.txt").readText() shouldBe "after"
        val ids = s.checkpointIds()
        ids.isEmpty() shouldBe false
        s.store.restore(to = ids.first())
        s.workspace.resolve("a.txt").readText() shouldBe "before"
    }

    test("a goal-mode run's writes are checkpointed") {
        val provider = mockk<LLMProvider>()
        writesThenAnswers(provider)
        coEvery { provider.complete(any()) } returnsMany listOf(
            LLMResponse.Text("""{"steps":[{"id":"s1","instruction":"write it"}]}""", TokenUsage(1, 1)),
            LLMResponse.Text("1.0", TokenUsage(1, 1)),
            LLMResponse.Text("YES", TokenUsage(1, 1))
        )
        val s = setup(provider)
        val task = s.tasks.add(ScheduledTask(name = "g", trigger = Trigger.Manual,
            mode = TaskMode.Goal(stopCondition = StopCondition.LlmJudged, maxIterations = 3),
            prompt = "write it", toolGrants = setOf("write_a")))

        runBlocking { s.engine.runNow(task.id) }

        s.workspace.resolve("a.txt").readText() shouldBe "after"
        s.checkpointIds().isEmpty() shouldBe false
    }

    test("a run whose checkpoint cannot be taken still completes") {
        val provider = mockk<LLMProvider>()
        writesThenAnswers(provider)
        // A file where the checkpoints folder should be: the shadow repo can't be created.
        val blocked = tempdir().toPath().resolve("not-a-dir").also { it.writeText("x") }
        val warnings = mutableListOf<String>()
        val s = setup(provider, checkpointsHome = blocked, warnings = warnings)
        val task = s.tasks.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring,
            prompt = "write it", toolGrants = setOf("write_a")))

        val record = runBlocking { s.engine.runNow(task.id) }

        record shouldNotBe null
        record!!.outcome.shouldNotBeInstanceOf<RunOutcome.Failed>()
        warnings.isEmpty() shouldBe false
        s.workspace.resolve("a.txt").readText() shouldBe "after"
    }
})
