package dev.sophi.schedule.engine

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.NoopNotifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

private fun held(n: String, d: String) = object : Tool {
    override val name = n
    override val description = d
    override val parametersJson = "{}"
    override val deferred = true
    override suspend fun execute(argumentsJson: String) = "ok"
}

class ScheduleLoadedToolsTest : FunSpec({
    fun rig(vararg turns: List<StreamEvent>, seen: MutableList<CompletionRequest> = mutableListOf()): Triple<ScheduleEngine, TaskStore, MutableList<CompletionRequest>> {
        val provider = mockk<LLMProvider>()
        val queue = ArrayDeque(turns.toList())
        every { provider.stream(any()) } answers { seen += firstArg<CompletionRequest>(); flow { queue.removeFirst().forEach { emit(it) } } }
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val registry = ToolRegistry().register(held("artifact_create", "make a chart artifact")).register(held("zip_files", "zip things")).registerToolSearchIfDeferred()
        val engine = ScheduleEngine(store, RunLog(home.resolve("runs.jsonl")), provider, registry, FileSessionManager(home.resolve("sessions")),
            NoopNotifier, model = "m", contextWindowTokens = 100_000)
        return Triple(engine, store, seen)
    }
    fun call(name: String, args: String) = listOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c" + name, name, args))))
    fun task(store: TaskStore) = store.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "go"))

    test("a good run saves the held-back tools it loaded, and the next run starts with them") {
        val seen = mutableListOf<CompletionRequest>()
        val (engine, store, _) = rig(
            call("tool_search", """{"query":"chart"}"""), call("artifact_create", "{}"), listOf(StreamEvent.Content("done")),
            listOf(StreamEvent.Content("again")), seen = seen)
        val t = task(store)
        runBlocking { engine.runNow(t.id) }
        store.get(t.id)!!.loadedTools shouldContain "artifact_create"
        seen.clear()
        runBlocking { engine.runNow(t.id) }
        seen.first().tools.map { it.name } shouldContain "artifact_create"
        seen.first().tools.map { it.name } shouldNotContain "zip_files"
        // run 2 never searched or called it, yet it stays remembered
        store.get(t.id)!!.loadedTools shouldContain "artifact_create"
    }

    test("a search that finds nothing is logged, and a run ending on it says so") {
        val (engine, store, _) = rig(call("tool_search", """{"query":"xyz"}"""), listOf(StreamEvent.Content("no luck")))
        val t = task(store)
        val rec = runBlocking { engine.runNow(t.id) }!!
        rec.toolSearchMisses shouldBe listOf("xyz")
        rec.endedAfterSearch shouldBe true
    }

    test("a remembered name the registry no longer holds back is pruned") {
        val (engine, store, _) = rig(listOf(StreamEvent.Content("hi")))
        val t = store.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "go", loadedTools = listOf("artifact_create", "gone_tool")))
        runBlocking { engine.runNow(t.id) }
        store.get(t.id)!!.loadedTools shouldBe listOf("artifact_create")
    }

    test("a failed run leaves loadedTools alone") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "tool_search", """{"query":"chart"}""")))),
            flow { throw IllegalStateException("boom") })
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val registry = ToolRegistry().register(held("artifact_create", "make a chart artifact")).registerToolSearchIfDeferred()
        val engine = ScheduleEngine(store, RunLog(home.resolve("runs.jsonl")), provider, registry, FileSessionManager(home.resolve("sessions")),
            NoopNotifier, model = "m", contextWindowTokens = 100_000)
        val t = store.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "go", loadedTools = listOf("zip_files")))
        val rec = runBlocking { engine.runNow(t.id) }!!
        (rec.outcome is RunOutcome.Failed) shouldBe true
        store.get(t.id)!!.loadedTools shouldBe listOf("zip_files")
    }

    test("old task and run JSON decode with the defaults") {
        val j = Json { ignoreUnknownKeys = true }
        val old = """{"id":"task_1","name":"n","trigger":{"type":"dev.sophi.schedule.model.Trigger.Manual"},"mode":{"type":"dev.sophi.schedule.model.TaskMode.Recurring"},"prompt":"p"}"""
        j.decodeFromString<ScheduledTask>(old).loadedTools shouldBe emptyList()
        val run = j.decodeFromString<RunRecord>("""{"taskId":"t","startedAtMs":1,"finishedAtMs":2,"outcome":{"type":"dev.sophi.schedule.model.RunOutcome.Succeeded"},"summary":"s"}""")
        run.toolSearchMisses shouldBe emptyList()
        run.endedAfterSearch shouldBe false
    }
})
