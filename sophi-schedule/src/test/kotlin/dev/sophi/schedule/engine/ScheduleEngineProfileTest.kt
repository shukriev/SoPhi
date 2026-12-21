package dev.sophi.schedule.engine

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.agent.AgentDefinition
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import dev.sophi.schedule.tools.ScheduleTaskTool
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory

/** A task with a profile runs narrowed by it, and never unnarrowed when the profile is gone. */
class ScheduleEngineProfileTest : FunSpec({
    fun tool(name: String) = object : Tool {
        override val name = name
        override val description = name
        override val parametersJson = "{}"
        override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE
        override suspend fun execute(argumentsJson: String) = "ok"
    }
    val registry = ToolRegistry().register(tool("read_file")).register(tool("bash")).register(tool("github__issues"))
    val researcher = AgentDefinition(
        "researcher", "d", "Cite every source.", listOf("read_file", "github__*"), model = "small",
        rules = listOf(PermissionRule("github__*", effect = Effect.ASK)),
    )

    fun setup(provider: LLMProvider, providerName: String? = null): Pair<ScheduleEngine, TaskStore> {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val engine = ScheduleEngine(
            store, RunLog(home.resolve("runs.jsonl")), provider, registry,
            FileSessionManager(createTempDirectory("profiles")), Notifier { _, _ -> },
            model = "m", contextWindowTokens = 100_000, systemPrompt = "base",
            profile = { name -> listOf(researcher, researcher.copy(name = "cloudy", provider = "claude")).find { it.name == name } },
            providerName = providerName,
        )
        return engine to store
    }

    fun capturing(requests: MutableList<CompletionRequest>): LLMProvider = mockk<LLMProvider>().also { p ->
        every { p.stream(any()) } answers { requests += firstArg<CompletionRequest>(); flowOf(StreamEvent.Content("done")) }
    }

    fun task(store: TaskStore, profile: String) =
        store.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p", profile = profile))

    test("a run with a profile sees only its tools, its model and its prompt addition") {
        val requests = mutableListOf<CompletionRequest>()
        val (engine, store) = setup(capturing(requests))
        runBlocking { engine.runNow(task(store, "researcher").id) }!!.outcome shouldBe RunOutcome.Succeeded
        val r = requests.first()
        r.tools.map { it.name }.toSet() shouldBe setOf("read_file", "github__issues")
        r.model shouldBe "small"
        r.systemPrompt!! shouldContain "base"
        r.systemPrompt!! shouldContain "Cite every source."
    }

    test("a task whose profile is gone fails, naming it, instead of running unnarrowed") {
        val requests = mutableListOf<CompletionRequest>()
        val (engine, store) = setup(capturing(requests))
        val outcome = runBlocking { engine.runNow(task(store, "ghost").id) }!!.outcome
        outcome.shouldBeInstanceOf<RunOutcome.Failed>().error shouldContain "ghost"
        requests.size shouldBe 0
    }

    test("a profile on another provider than the scheduler's fails, saying so") {
        val (engine, store) = setup(capturing(mutableListOf()), providerName = "local")
        val outcome = runBlocking { engine.runNow(task(store, "cloudy").id) }!!.outcome
        outcome.shouldBeInstanceOf<RunOutcome.Failed>().error shouldContain "claude"
    }

    test("a task made in a profiled chat carries that profile; updating an existing task leaves its profile alone") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val tool = ScheduleTaskTool(store, RunLog(home.resolve("runs.jsonl")), profile = "researcher")
        runBlocking { tool.execute("""{"action":"create","name":"n","prompt":"p","trigger_type":"manual","mode":"recurring"}""") }
        store.list().single().profile shouldBe "researcher"
        val plain = store.add(ScheduledTask(name = "old", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        runBlocking { tool.execute("""{"action":"update","task_id":"${plain.id}","prompt":"wider"}""") }
        store.get(plain.id)!!.profile shouldBe null
        val other = store.add(ScheduledTask(name = "other", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p", profile = "writer"))
        runBlocking { tool.execute("""{"action":"update","task_id":"${other.id}","prompt":"edited"}""") }
        store.get(other.id)!!.profile shouldBe "writer"
    }
})
