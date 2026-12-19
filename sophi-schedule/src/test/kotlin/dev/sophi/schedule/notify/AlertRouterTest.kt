package dev.sophi.schedule.notify

import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith

class AlertRouterTest : FunSpec({
    fun task(vararg via: String) = ScheduledTask(id = "t1", name = "disk", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p", alertVia = via.toList())
    val run = RunRecord("t1", 0L, 1L, RunOutcome.Succeeded, "s")
    fun rec(log: MutableList<String>, name: String) = Notifier { _, _ -> log += name }
    fun boom() = Notifier { _, _ -> error("discord answered 500") }

    test("sends to every configured channel the task names") {
        val log = mutableListOf<String>()
        AlertRouter(mapOf("discord" to rec(log, "d"), "telegram" to rec(log, "t")), rec(log, "fallback"), {}).notify(task("discord", "telegram"), run)
        log shouldBe listOf("d", "t")
    }

    test("one channel failing still sends the others and logs the failure") {
        val log = mutableListOf<String>(); val errs = mutableListOf<String>()
        AlertRouter(mapOf("discord" to boom(), "telegram" to rec(log, "t")), rec(log, "fallback"), { errs += it }).notify(task("discord", "telegram"), run)
        log shouldBe listOf("t")
        errs.single() shouldBe "alert via discord failed for t1: discord answered 500"
    }

    test("none configured, or all failing, falls back to desktop") {
        val log = mutableListOf<String>()
        AlertRouter(emptyMap(), rec(log, "fallback"), {}).notify(task("discord"), run)
        AlertRouter(mapOf("discord" to boom()), rec(log, "fallback"), {}).notify(task("discord"), run)
        log shouldBe listOf("fallback", "fallback")
    }

    test("a channel the router doesn't know is skipped and logged") {
        val log = mutableListOf<String>(); val errs = mutableListOf<String>()
        AlertRouter(mapOf("discord" to rec(log, "d")), rec(log, "fallback"), { errs += it }).notify(task("slack", "discord"), run)
        log shouldBe listOf("d")
        errs.single() shouldStartWith "alert via slack"
        errs.single() shouldContain "t1"
    }
})
