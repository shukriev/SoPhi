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
