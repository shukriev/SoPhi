package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.agent.AgentDefinition
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.tools.Tool
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlin.io.path.writeText

class RuntimeBuilderProfileTest : FunSpec({
    fun fake(n: String) = object : Tool {
        override val name = n
        override val description = n
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "ok"
    }

    fun builder() = RuntimeBuilder().apply {
        provider = mockk<LLMProvider>()
        sessionsDir = tempdir().toPath()
        model = "m"
        systemPrompt = "user prompt"
    }.contextWindowTokens(100_000)

    val profile = AgentDefinition(
        "researcher", "d", "Cite every source.", listOf("read_file", "manage_scheduled_task"),
        rules = listOf(PermissionRule("read_file", effect = Effect.ASK)), planFirst = PlanFirst.EVERY,
    )

    test("profile() keeps only its tools, adds its prompt, tightens rules and makes plan-first stricter") {
        val scheduleDir = tempdir().toPath()
        val runtime = builder().tool(fake("read_file")).tool(fake("bash")).schedule(scheduleDir)
            .planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath()).profile(profile).build()

        runtime.toolNames() shouldContainExactlyInAnyOrder listOf("read_file", "manage_scheduled_task", "result_read")
        runtime.config.systemPrompt!! shouldContain "user prompt"
        runtime.config.systemPrompt!! shouldContain "Cite every source."
        runtime.permissionRules!!.active.single().tool shouldBe "read_file"
        runtime.planFirst!!.mode shouldBe PlanFirst.EVERY

        runBlocking {
            runtime.toolRegistry.get("manage_scheduled_task")
                .execute("""{"action":"create","name":"n","prompt":"p","trigger_type":"manual","mode":"recurring"}""")
        }
        TaskStore(scheduleDir.resolve("tasks.json")).list().single().profile shouldBe "researcher"
    }

    test("profile() turns plan-first on when the host left it off") {
        builder().profile(profile).build().planFirst!!.mode shouldBe PlanFirst.EVERY
    }

    test("a profile's skills are the only skills the skill tool loads") {
        val dir = tempdir().toPath()
        dir.resolve("a.md").writeText("---\ntitle: A\ndescription: a\n---\nbody")
        dir.resolve("b.md").writeText("---\ntitle: B\ndescription: b\n---\nbody")
        skillRegistryLoader(dir, tempdir().toPath(), only = setOf("b")) { true }().all().map { it.first } shouldBe listOf("b")
    }

    test("scheduleEngine reads task profiles from the profiles folder and fails a task whose profile is gone") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val runLog = dev.sophi.schedule.store.RunLog(home.resolve("runs.jsonl"))
        val t = store.add(dev.sophi.schedule.model.ScheduledTask(name = "t", trigger = dev.sophi.schedule.model.Trigger.Manual,
            mode = dev.sophi.schedule.model.TaskMode.Recurring, prompt = "p", profile = "ghost"))
        val engine = builder().build().scheduleEngine(store, runLog, dev.sophi.schedule.notify.Notifier { _, _ -> },
            profilesDir = tempdir().toPath(), providerName = "local")
        val outcome = runBlocking { engine.runNow(t.id) }!!.outcome
        (outcome as dev.sophi.schedule.model.RunOutcome.Failed).error shouldContain "ghost"
    }
})
