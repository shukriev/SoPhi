package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.tools.ConfirmationPolicy
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlin.io.path.exists
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.NoopNotifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore

class RuntimeBuilderCheckpointsTest : FunSpec({
    fun builder(llm: LLMProvider = mockk()) = RuntimeBuilder().apply {
        provider = llm
        sessionsDir = tempdir().toPath()
        model = "test-model"
        confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
    }.contextWindowTokens(100_000)

    test("builtinTools registers move_file and delete_file") {
        val runtime = builder().builtinTools(tempdir().toPath()).build()
        runtime.toolNames() shouldContain "move_file"
        runtime.toolNames() shouldContain "delete_file"
    }

    test("checkpoints without builtinTools fails to build") {
        val e = shouldThrow<IllegalStateException> { builder().checkpoints(home = tempdir().toPath()).build() }
        e.message shouldBe "checkpoints() needs builtinTools(root)"
    }

    test("with checkpoints on, a write_file round gets a checkpoint and fileRestorer undoes it") {
        val root = tempdir().toPath()
        val rounds = listOf<LLMResponse>(
            LLMResponse.ToolUse(listOf(ToolCall("c1", "write_file", """{"path":"x.txt","content":"hi"}""")), TokenUsage(1, 0)),
            LLMResponse.Text("done", TokenUsage(1, 1)),
        )
        var n = 0
        val llm = mockk<LLMProvider>()
        every { llm.stream(any()) } answers { rounds[n++].toStreamFlow() }
        val runtime = builder(llm).builtinTools(root).checkpoints(home = tempdir().toPath()).build()

        runBlocking {
            val id = runtime.newSession()
            runtime.turn(id, "write it")
            root.resolve("x.txt").exists() shouldBe true

            val session = runtime.sessionManager.load(id)
            val plan = runtime.fileRestorer.plan(session)!!
            runtime.fileRestorer.apply(session, plan)
        }
        root.resolve("x.txt").exists() shouldBe false
    }

    test("a scheduled run through runtime.scheduleEngine gets a checkpoint and fileRestorer undoes it") {
        val root = tempdir().toPath()
        val rounds = listOf<LLMResponse>(
            LLMResponse.ToolUse(listOf(ToolCall("c1", "write_file", """{"path":"x.txt","content":"hi"}""")), TokenUsage(1, 0)),
            LLMResponse.Text("done", TokenUsage(1, 1)),
        )
        var n = 0
        val llm = mockk<LLMProvider>()
        every { llm.stream(any()) } answers { rounds[n++].toStreamFlow() }
        val runtime = builder(llm).builtinTools(root).checkpoints(home = tempdir().toPath()).build()
        val home = tempdir().toPath()
        val tasks = TaskStore(home.resolve("tasks.json"))
        val task = tasks.add(ScheduledTask(
            name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "write it", toolGrants = setOf("write_file")
        ))

        runBlocking {
            runtime.scheduleEngine(tasks, RunLog(home.resolve("runs.jsonl")), NoopNotifier).runNow(task.id)
            root.resolve("x.txt").exists() shouldBe true
            val session = runtime.sessionManager.load(runtime.sessionManager.list().single().id)
            runtime.fileRestorer.apply(session, runtime.fileRestorer.plan(session)!!)
        }
        root.resolve("x.txt").exists() shouldBe false
    }
    test("a replayed plan that writes files marks its note with the checkpoint, and fileRestorer undoes the whole replay") {
        val root = tempdir().toPath()
        val rounds = listOf<LLMResponse>(
            LLMResponse.ToolUse(listOf(
                ToolCall("c1", "write_file", """{"path":"x.txt","content":"hi"}"""),
                ToolCall("c2", "write_file", """{"path":"y.txt","content":"yo"}"""),
            ), TokenUsage(1, 0)),
            LLMResponse.Text("planned", TokenUsage(1, 1)),
        )
        var n = 0
        val llm = mockk<LLMProvider>()
        every { llm.stream(any()) } answers { rounds[(n++).coerceAtMost(rounds.size - 1)].toStreamFlow() }
        val runtime = builder(llm).builtinTools(root).checkpoints(home = tempdir().toPath())
            .apply { planFirst(dev.sophi.core.dryrun.PlanFirst.EVERY, dir = tempdir().toPath()) }.build()

        runBlocking {
            val id = runtime.newSession()
            runtime.turn(id, "write both")
            root.resolve("x.txt").exists() shouldBe false
            val planId = runtime.plans().single().id
            runtime.approvePlan(planId)
            val done = runtime.runPlan(planId)
            root.resolve("x.txt").exists() shouldBe true
            root.resolve("y.txt").exists() shouldBe true

            val session = runtime.sessionManager.load(id)
            val note = session.entries.last { it.metadata["plan"] == planId }
            note.metadata["checkpoint"] shouldBe done.checkpoint
            (done.checkpoint != null) shouldBe true
            val restore = runtime.fileRestorer.plan(session)!!
            restore.targetEntryId shouldBe note.id
            runtime.fileRestorer.apply(session, restore)
        }
        root.resolve("x.txt").exists() shouldBe false
        root.resolve("y.txt").exists() shouldBe false
    }
})
