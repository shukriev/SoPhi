package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.schedule.model.Probe
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Threshold
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import kotlinx.coroutines.runBlocking

class ScheduleEngineWiringTest : FunSpec({
    fun runtime(dir: java.nio.file.Path, builder: RuntimeBuilder.() -> Unit = {}) = Sophi.runtime {
        provider = mockk<LLMProvider>()
        model = "m"
        sessionsDir = tempdir().toPath()
        contextWindowTokens(8192)
        schedule(dir)
        builder()
    }

    test("scheduleEngine with alertChannels routes a firing alert to the named channel") {
        val dir = tempdir().toPath()
        val rt = runtime(dir)
        rt.toolRegistry.register(object : Tool {
            override val name = "bash"
            override val description = "bash"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE
            override suspend fun execute(argumentsJson: String) = "95\n__sophi_check_exit=0\n"
        })
        val tasks = TaskStore(dir.resolve("tasks.json"))
        val task = tasks.add(ScheduledTask(
            name = "disk", trigger = Trigger.Manual, prompt = "check", toolGrants = setOf("bash"), alertVia = listOf("discord"),
            mode = TaskMode.Check(Probe.Command("df"), Threshold(">", 90.0), confirmRuns = 1, explain = false),
        ))
        val discord = mutableListOf<String>()
        val plain = mutableListOf<String>()
        val engine = rt.scheduleEngine(
            tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, r -> plain += r.summary },
            alertChannels = mapOf("discord" to Notifier { _, r -> discord += r.summary }),
        )
        runBlocking { engine.runNow(task.id) }
        discord.single() shouldContain "Alert firing: disk"
        plain shouldBe emptyList()
    }

    fun fireCheck(rt: SophiRuntime, dir: java.nio.file.Path, alertVia: List<String>, runbook: String? = null): Pair<dev.sophi.schedule.model.ScheduledTask, TaskStore> {
        rt.toolRegistry.register(object : Tool {
            override val name = "bash"
            override val description = "bash"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE
            override suspend fun execute(argumentsJson: String) = "95\n__sophi_check_exit=0\n"
        })
        val tasks = TaskStore(dir.resolve("tasks.json"))
        return tasks.add(ScheduledTask(
            name = "disk", trigger = Trigger.Manual, prompt = "check", toolGrants = setOf("bash"), alertVia = alertVia,
            mode = TaskMode.Check(Probe.Command("df"), Threshold(">", 90.0), confirmRuns = 1, explain = false, runbook = runbook),
        )) to tasks
    }

    test("empty alertChannels: the plain notifier gets the alert") {
        val dir = tempdir().toPath()
        val rt = runtime(dir)
        val (task, tasks) = fireCheck(rt, dir, listOf("discord"))
        val plain = mutableListOf<String>()
        val engine = rt.scheduleEngine(tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, r -> plain += r.summary })
        runBlocking { engine.runNow(task.id) }
        plain.single() shouldContain "Alert firing: disk"
    }

    test("a check naming a channel that isn't wired falls back to the plain notifier") {
        val dir = tempdir().toPath()
        val rt = runtime(dir)
        val (task, tasks) = fireCheck(rt, dir, listOf("telegram"))
        val plain = mutableListOf<String>()
        val discord = mutableListOf<String>()
        val engine = rt.scheduleEngine(tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, r -> plain += r.summary },
            alertChannels = mapOf("discord" to Notifier { _, r -> discord += r.summary }))
        runBlocking { engine.runNow(task.id) }
        plain.single() shouldContain "Alert firing: disk"
        discord shouldBe emptyList()
    }

    test("onAlertError hears a failed channel send; the fallback still fires") {
        val dir = tempdir().toPath()
        val rt = runtime(dir)
        val (task, tasks) = fireCheck(rt, dir, listOf("discord"))
        val plain = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val engine = rt.scheduleEngine(tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, r -> plain += r.summary },
            alertChannels = mapOf("discord" to Notifier { _, _ -> error("discord answered 500") }),
            onAlertError = { errors += it })
        runBlocking { engine.runNow(task.id) }
        errors.single() shouldContain "discord answered 500"
        plain.single() shouldContain "Alert firing: disk"
    }

    test("runRunbook reaches the engine: a firing check calls it") {
        val dir = tempdir().toPath()
        val rt = runtime(dir)
        val (task, tasks) = fireCheck(rt, dir, listOf("hub"), runbook = "restart")
        val called = mutableListOf<String>()
        val engine = rt.scheduleEngine(tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, _ -> },
            runRunbook = { name, _, _ -> called += name; "done" })
        val rec = runBlocking { engine.runNow(task.id) }!!
        called shouldBe listOf("restart")
        rec.summary shouldContain "runbook restart: done"
    }

    fun modelInfo(id: String, usdIn: Double?) =
        ModelInfo("test", id, 8192, null, usdIn, usdIn, null, tools = true, reasoning = false, vision = false, baseModel = null)

    fun pricedRuntime(dir: java.nio.file.Path) = Sophi.runtime {
        provider = mockk<LLMProvider>().also { llm ->
            io.mockk.every { llm.stream(any()) } answers { dev.sophi.ai.api.LLMResponse.Text("ok", dev.sophi.ai.api.TokenUsage(1000, 1000)).toStreamFlow() }
        }
        model = "free"
        priced = true
        modelCatalog = ModelCatalog(listOf(modelInfo("free", null), modelInfo("paid", 3.0)))
        sessionsDir = tempdir().toPath()
        contextWindowTokens(8192)
        schedule(dir)
    }

    fun runOnce(rt: SophiRuntime, dir: java.nio.file.Path) = runBlocking {
        val tasks = TaskStore(dir.resolve("tasks.json"))
        val t = tasks.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "hi"))
        rt.scheduleEngine(tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, _ -> }).runNow(t.id)!!
    }

    test("price reaches the engine: a run of a priced model records its cost, an unpriced one none") {
        val dir = tempdir().toPath()
        runOnce(pricedRuntime(dir), dir).costUsd shouldBe 0.0
        val dir2 = tempdir().toPath()
        val rt = pricedRuntime(dir2)
        rt.switchModel("paid", 8192)
        (runOnce(rt, dir2).costUsd!! > 0.0) shouldBe true
    }

    test("a /model switch after the engine is built still prices by the model billed") {
        val dir = tempdir().toPath()
        val rt = pricedRuntime(dir)
        val tasks = TaskStore(dir.resolve("tasks.json"))
        val t = tasks.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "hi"))
        val engine = rt.scheduleEngine(tasks, RunLog(dir.resolve("runs.jsonl")), Notifier { _, _ -> })
        rt.switchModel("paid", 8192)
        (runBlocking { engine.runNow(t.id) }!!.costUsd!! > 0.0) shouldBe true
    }

    test("the schedule tool's default dollar cap follows the model switched to") {
        val dir = tempdir().toPath()
        val rt = pricedRuntime(dir)
        val create = """{"action":"create","name":"c","trigger_type":"interval","every_seconds":60,"mode":"check","check_type":"http","target":"http://x.test"}"""
        runBlocking { rt.toolRegistry.get("manage_scheduled_task").execute(create) }
        TaskStore(dir.resolve("tasks.json")).list().single().maxUsdPerWindow shouldBe null
        rt.switchModel("paid", 8192)
        runBlocking { rt.toolRegistry.get("manage_scheduled_task").execute(create.replace("\"c\"", "\"d\"")) }
        TaskStore(dir.resolve("tasks.json")).list().single { it.name == "d" }.maxUsdPerWindow shouldBe 0.10
    }

    test("the schedule tool a runtime registers refuses an unconfigured channel") {
        val dir = tempdir().toPath()
        val rt = runtime(dir) { alertChannels({ it == "hub" }, listOf("hub")) }
        val out = runBlocking {
            rt.toolRegistry.get("manage_scheduled_task").execute(
                """{"action":"create","name":"c","trigger_type":"interval","every_seconds":60,"mode":"check","check_type":"http","target":"http://x.test","alert_via":["telegram"]}""")
        }
        out shouldContain "alert-telegram-token"
        TaskStore(dir.resolve("tasks.json")).list().size shouldBe 0
    }
})
