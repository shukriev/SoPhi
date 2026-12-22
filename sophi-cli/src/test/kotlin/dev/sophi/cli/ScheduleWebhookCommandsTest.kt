package dev.sophi.cli

import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.net.ServerSocket
import java.nio.file.Files

class ScheduleWebhookCommandsTest : FunSpec({
    test("webhook-url prints the URL, the secret file and the headers, by id or by name, never the secret") {
        val home = tempdir().toPath()
        val task = TaskStore(home.resolve("tasks.json"))
            .add(ScheduledTask(name = "gh issues", trigger = Trigger.Webhook("tok9"), mode = TaskMode.Recurring, prompt = "p"))
        for (ref in listOf(task.id, "gh issues")) {
            val out = StringBuilder()
            ScheduleWebhookUrl(home, ref, "127.0.0.1", 47615) { out.appendLine(it) }.run()
            out.toString() shouldContain "http://127.0.0.1:47615/hooks/tok9"
            out.toString() shouldContain home.resolve("webhooks").resolve("${task.id}.secret").toString()
            out.toString() shouldContain "X-Hub-Signature-256"
            out.toString() shouldContain "X-Sophi-Signature"
            out.toString() shouldNotContain Files.readString(home.resolve("webhooks").resolve("${task.id}.secret")).trim()
        }
    }

    test("webhook-url says so for a task that isn't a webhook task, or no task") {
        val home = tempdir().toPath()
        val task = TaskStore(home.resolve("tasks.json"))
            .add(ScheduledTask(name = "m", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val out = StringBuilder()
        ScheduleWebhookUrl(home, task.id, "127.0.0.1", 1) { out.appendLine(it) }.run()
        ScheduleWebhookUrl(home, "nope", "127.0.0.1", 1) { out.appendLine(it) }.run()
        out.toString() shouldContain "isn't started by a webhook"
        out.toString() shouldContain "No task found"
    }

    test("the daemon's listener starts on a free port and reports a busy one instead of crashing") {
        val home = tempdir().toPath()
        val out = StringBuilder()
        val server = startWebhookListener(home, "127.0.0.1", 0, 30, { out.appendLine(it) }) { _, _ -> }
        server.shouldNotBeNull()
        server.stop()
        ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress()).use { busy ->
            startWebhookListener(home, "127.0.0.1", busy.localPort, 30, { out.appendLine(it) }) { _, _ -> }.shouldBeNull()
        }
        out.toString() shouldContain "Webhooks are off"
    }
})
