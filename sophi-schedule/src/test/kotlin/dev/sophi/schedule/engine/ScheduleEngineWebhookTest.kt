package dev.sophi.schedule.engine

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.session.FileSessionManager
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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

class ScheduleEngineWebhookTest : FunSpec({
    test("a webhook run gives the model the task's prompt with the body fenced, and leaves the stored prompt alone") {
        val seen = mutableListOf<String>()
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } answers { seen += firstArg<Any>().toString(); flowOf(StreamEvent.Content("done")) }
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val engine = ScheduleEngine(store, RunLog(home.resolve("runs.jsonl")), provider, ToolRegistry(),
            FileSessionManager(home.resolve("sessions")), NoopNotifier, "m", 100_000)
        val task = store.add(ScheduledTask(name = "t", trigger = Trigger.Webhook("tok"), mode = TaskMode.Recurring, prompt = "Triage it"))

        val record = runBlocking { engine.runWebhook(task.id, """{"issue":42}""") }!!

        record.outcome shouldBe RunOutcome.Succeeded
        seen.joinToString() shouldContain "Triage it"
        seen.joinToString() shouldContain "<tool_data source=\"webhook\">"
        seen.joinToString() shouldContain "{\"issue\":42}"
        store.get(task.id)!!.prompt shouldBe "Triage it"
        runBlocking { engine.runWebhook("no-such-task", "x") } shouldBe null
    }
})
