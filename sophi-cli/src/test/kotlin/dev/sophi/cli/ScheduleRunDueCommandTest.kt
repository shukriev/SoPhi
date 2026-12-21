package dev.sophi.cli

import com.github.ajalt.clikt.core.ProgramResult
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import dev.sophi.schedule.model.Probe
import dev.sophi.schedule.model.Threshold
import dev.sophi.schedule.notify.Notifier
import dev.sophi.sdk.SCHEDULER_LOG
import dev.sophi.sdk.checkScheduler
import dev.sophi.sdk.isCleanTick
import dev.sophi.sdk.isIdleTick
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

class ScheduleRunDueCommandTest : FunSpec({
    /**
     * Runs run-due with a temp home (its workdir, MCP config and log default under it) and a temp settings file and returns its
     * stderr lines. `--provider claude` without `--model` fails at resolution, so it shows whether run-due resolved at all.
     */
    fun runDueOrThrow(
        scheduleDir: Path,
        settings: String? = null,
        command: ScheduleRunDueCommand? = null,
    ): Pair<List<String>, Throwable?> {
        val home = createTempDirectory("run-due-home")
        val settingsFile = home.resolve("settings.json").also { f -> settings?.let { Files.writeString(f, it) } }
        val cmd = command ?: ScheduleRunDueCommand(
            alerts = { mapOf("hub" to Notifier { _, _ -> }) }, alertFallback = Notifier { _, _ -> }, settingsFile = settingsFile)
        val err = ByteArrayOutputStream()
        val oldHome = System.getProperty("user.home")
        val oldErr = System.err
        System.setProperty("user.home", home.toString())
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        val thrown = try {
            cmd.parse(listOf("--schedule-dir", scheduleDir.toString(), "--provider", "claude")); null
        } catch (e: Throwable) { e } finally {
            System.setErr(oldErr)
            System.setProperty("user.home", oldHome)
        }
        return err.toString(Charsets.UTF_8).lines().filter { it.isNotBlank() } to thrown
    }
    fun runDue(scheduleDir: Path, command: ScheduleRunDueCommand? = null): List<String> =
        (if (command == null) runDueOrThrow(scheduleDir) else runDueOrThrow(scheduleDir, command = command)).let { (lines, e) -> if (e != null) throw e; lines }

    test("nothing due: no provider is resolved, and the idle tick line is still written") {
        val dir = createTempDirectory("run-due-idle")
        TaskStore(dir.resolve("tasks.json")).add(ScheduledTask(
            name = "later", trigger = Trigger.Once(System.currentTimeMillis() + 3_600_000), mode = TaskMode.Recurring, prompt = "p"
        ))
        val lines = runDue(dir)
        lines shouldHaveSize 1
        lines.single() shouldEndWith " run-due: 0 due, 0 failed"
        isIdleTick(lines.single()) shouldBe true
    }

    test("a due task resolves the provider; no model is a counted warning and a skip, not a crash") {
        val dir = createTempDirectory("run-due-due")
        TaskStore(dir.resolve("tasks.json")).add(ScheduledTask(
            name = "now", trigger = Trigger.Once(System.currentTimeMillis() - 1000), mode = TaskMode.Recurring, prompt = "p"
        ))
        val lines = runDue(dir)
        lines.first() shouldContain " run-due: --model is required"
        lines.last() shouldEndWith " run-due: 1 due, 0 failed, 1 warning"
        (RunLog(dir.resolve("runs.jsonl")).readAll().single().outcome is RunOutcome.Skipped) shouldBe true
    }

    test("a failed alert send is counted on the tick line, and doctor reports it") {
        val dir = createTempDirectory("run-due-alert")
        TaskStore(dir.resolve("tasks.json")).add(ScheduledTask(
            name = "disk", trigger = Trigger.Once(System.currentTimeMillis() - 1000), prompt = "check", alertVia = listOf("telegram"),
            toolGrants = setOf("bash"), // what manage_scheduled_task gives a command check
            mode = TaskMode.Check(Probe.Command("echo 95"), Threshold(">", 90.0), confirmRuns = 1, explain = false),
        ))
        val fallback = mutableListOf<String>()
        val lines = runDue(dir, ScheduleRunDueCommand(
            alerts = { mapOf("telegram" to Notifier { _, _ -> error("telegram answered 401") }) },
            alertFallback = Notifier { _, r -> fallback += r.summary },
            settingsFile = createTempDirectory("run-due-settings").resolve("settings.json"),
        ))
        lines.any { it.contains(" run-due: alert via telegram failed for ") && it.endsWith("telegram answered 401") } shouldBe true
        // two: the failed send, and no model (`--provider claude` without `--model`; the check needs none)
        lines.last() shouldEndWith " run-due: 1 due, 0 failed, 2 warnings"
        fallback.single() shouldContain "Alert firing: disk"
        Files.createDirectories(dir.resolve(SCHEDULER_LOG).parent)
        Files.write(dir.resolve(SCHEDULER_LOG), lines)
        checkScheduler(dir, dir.resolve("none.plist"), os = "Linux").single().ok shouldBe false
    }

    test("a schedule-workdir that isn't an existing absolute folder is a crash line and exit 1") {
        val dir = createTempDirectory("run-due-workdir")
        TaskStore(dir.resolve("tasks.json")).add(ScheduledTask(
            name = "now", trigger = Trigger.Once(System.currentTimeMillis() - 1000), mode = TaskMode.Recurring, prompt = "p"
        ))
        val (lines, thrown) = runDueOrThrow(dir, settings = """{"schedule-workdir":"relative/work"}""")
        (thrown as ProgramResult).statusCode shouldBe 1
        lines.last() shouldContain " run-due: crashed: schedule-workdir relative/work is not an existing absolute folder at "
    }

    test("a malformed settings.json is one warning per tick, not one per read") {
        val dir = createTempDirectory("run-due-settings")
        TaskStore(dir.resolve("tasks.json")).add(ScheduledTask(
            name = "now", trigger = Trigger.Once(System.currentTimeMillis() - 1000), mode = TaskMode.Recurring, prompt = "p"
        ))
        val (lines, thrown) = runDueOrThrow(dir, settings = "{nope")
        thrown shouldBe null
        lines.count { "isn't valid JSON" in it } shouldBe 1
        // two: the broken settings file, and no model (`--provider claude` without `--model`)
        lines.last() shouldEndWith " run-due: 1 due, 0 failed, 2 warnings"
    }

    test("an uncaught exception is one timestamped crashed line and exit 1") {
        val dir = createTempDirectory("run-due-broken")
        Files.writeString(dir.resolve("tasks.json"), "{not json")
        val (lines, thrown) = runDueOrThrow(dir)
        (thrown as ProgramResult).statusCode shouldBe 1
        lines.single() shouldContain " run-due: crashed: "
        lines.single() shouldContain " at "
        isCleanTick(lines.single()) shouldBe false
    }
})
