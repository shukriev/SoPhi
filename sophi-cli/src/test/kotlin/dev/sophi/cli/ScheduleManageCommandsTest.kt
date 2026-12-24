package dev.sophi.cli

import com.github.ajalt.clikt.testing.test
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.schedule.model.AlertEvent
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import dev.sophi.schedule.model.Probe
import dev.sophi.schedule.model.Threshold
import dev.sophi.schedule.notify.Notifier
import dev.sophi.sdk.Sophi
import io.mockk.mockk
import java.nio.file.Path
import java.time.ZoneId

class ScheduleManageCommandsTest : FunSpec({
    test("ScheduleList renders task id, state, and name") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        store.add(ScheduledTask(name = "monitor", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val out = StringBuilder()
        ScheduleList(home) { out.appendLine(it) }.run()
        out.toString() shouldContain "monitor"
        out.toString() shouldContain "enabled"
    }

    test("ScheduleList reports when there are no tasks") {
        val home = tempdir().toPath()
        val out = StringBuilder()
        ScheduleList(home) { out.appendLine(it) }.run()
        out.toString() shouldContain "No scheduled tasks"
    }

    test("SchedulePause disables a task; SchedulePause on unknown id reports failure") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val task = store.add(ScheduledTask(name = "t", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p"))
        val out = StringBuilder()
        SchedulePause(home, task.id) { out.appendLine(it) }.run()
        store.get(task.id)!!.enabled shouldBe false
        val out2 = StringBuilder()
        SchedulePause(home, "no-such-id") { out2.appendLine(it) }.run()
        out2.toString() shouldContain "No task found"
    }

    test("ScheduleResume re-enables a task") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val task = store.add(ScheduledTask(name = "t", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p"))
        store.setEnabled(task.id, false)
        val out = StringBuilder()
        ScheduleResume(home, task.id) { out.appendLine(it) }.run()
        store.get(task.id)!!.enabled shouldBe true
    }

    test("ScheduleRemove deletes a task; reports failure for unknown id") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val task = store.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val out = StringBuilder()
        ScheduleRemove(home, task.id) { out.appendLine(it) }.run()
        store.list() shouldBe emptyList()
        val out2 = StringBuilder()
        ScheduleRemove(home, "no-such-id") { out2.appendLine(it) }.run()
        out2.toString() shouldContain "No task found"
    }

    test("ScheduleLog renders run records, optionally filtered by task id") {
        val home = tempdir().toPath()
        val log = RunLog(home.resolve("runs.jsonl"))
        log.append(RunRecord("t1", 1L, 2L, RunOutcome.Succeeded, "did stuff"))
        log.append(RunRecord("t2", 3L, 4L, RunOutcome.Succeeded, "other"))
        val out = StringBuilder()
        ScheduleLog(home, taskId = "t1", tail = 10) { out.appendLine(it) }.run()
        out.toString() shouldContain "did stuff"
        (out.toString().contains("other")) shouldBe false
    }

    test("ScheduleLog shows plan counts for goal runs and omits them for recurring ones") {
        val home = tempdir().toPath()
        val log = RunLog(home.resolve("runs.jsonl"))
        log.append(RunRecord("t1", 1L, 2L, RunOutcome.GoalExhausted, "gave up",
            replans = 2, decompositions = 1))
        log.append(RunRecord("t2", 3L, 4L, RunOutcome.Succeeded, "plain recurring run"))
        val out = StringBuilder()
        ScheduleLog(home, taskId = null, tail = 10) { out.appendLine(it) }.run()

        val lines = out.toString().trim().lines()
        // Without this, a probation review of the replan search has to parse runs.jsonl by hand.
        lines.first { it.startsWith("t1") } shouldContain "replans=2"
        lines.first { it.startsWith("t1") } shouldContain "decompositions=1"
        // A recurring run has no plan, so it must not gain a misleading "replans=0".
        (lines.first { it.startsWith("t2") }.contains("replans")) shouldBe false
    }

    test("--schedule-dir on the list/log/pause/resume/remove commands points at a non-default directory") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val task = store.add(ScheduledTask(name = "custom-dir-task", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p"))
        RunLog(home.resolve("runs.jsonl")).append(RunRecord(task.id, 1L, 2L, RunOutcome.Succeeded, "custom dir run"))

        val listResult = ScheduleListCommand().test("--schedule-dir \"$home\"")
        listResult.output shouldContain "custom-dir-task"

        val logResult = ScheduleLogCommand().test("--schedule-dir \"$home\"")
        logResult.output shouldContain "custom dir run"

        SchedulePauseCommand().test("--schedule-dir \"$home\" ${task.id}")
        store.get(task.id)!!.enabled shouldBe false

        ScheduleResumeCommand().test("--schedule-dir \"$home\" ${task.id}")
        store.get(task.id)!!.enabled shouldBe true

        ScheduleRemoveCommand().test("--schedule-dir \"$home\" ${task.id}")
        store.list() shouldBe emptyList()
    }
    fun check(name: String, id: String = name, confirmRuns: Int = 1, alertVia: List<String> = listOf("discord")) = ScheduledTask(
        id = id, name = name, trigger = Trigger.Interval(60), prompt = "check", alertVia = alertVia, toolGrants = setOf("bash"),
        mode = TaskMode.Check(Probe.Command("echo 95"), Threshold(">", 90.0), confirmRuns = confirmRuns, explain = false))
    fun reading(state: CheckState, event: AlertEvent? = null) = CheckReading(state, null, if (state == CheckState.OK) "HTTP 200 in 80ms" else "HTTP 503", event)

    test("list shows ok, bad 1/2 and firing since for checks only") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val log = RunLog(home.resolve("runs.jsonl"))
        store.add(ScheduledTask(id = "digest", name = "digest", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        store.add(check("up", confirmRuns = 2)); store.add(check("flaky", confirmRuns = 2)); store.add(check("down", confirmRuns = 2))
        log.append(RunRecord("digest", 1L, 2L, RunOutcome.Succeeded, "done"))
        log.append(RunRecord("up", 1L, 2L, RunOutcome.Succeeded, "", check = reading(CheckState.OK)))
        log.append(RunRecord("flaky", 1L, 2L, RunOutcome.Succeeded, "", check = reading(CheckState.BAD)))
        val at = java.time.Instant.parse("2026-12-17T10:55:00Z").toEpochMilli()
        log.append(RunRecord("down", at, at + 1, RunOutcome.Succeeded, "", check = reading(CheckState.BAD)))
        log.append(RunRecord("down", at + 60_000, at + 60_001, RunOutcome.Succeeded, "", check = reading(CheckState.BAD, AlertEvent.FIRING)))
        val out = mutableListOf<String>()
        ScheduleList(home, ZoneId.of("UTC")) { out += it }.run()
        out.single { it.startsWith("digest") } shouldEndWith "(Recurring)"
        out.single { it.startsWith("up") } shouldEndWith "(Check)  ok"
        out.single { it.startsWith("flaky") } shouldEndWith "(Check)  bad 1/2"
        out.single { it.startsWith("down") } shouldEndWith "(Check)  firing since 10:55"
    }

    /** Runs [cmd] with a temp home (its workdir and MCP config default under it) and returns its output. */
    fun inHome(cmd: com.github.ajalt.clikt.core.CliktCommand, argv: String): com.github.ajalt.clikt.testing.CliktCommandTestResult {
        val old = System.getProperty("user.home")
        System.setProperty("user.home", kotlin.io.path.createTempDirectory("schedule-home").toString())
        try { return cmd.test(argv) } finally { System.setProperty("user.home", old) }
    }
    fun dirs(home: Path) = "--schedule-dir \"$home\" --sessions-dir \"${home.resolve("s")}\" --agents-dir \"${home.resolve("a")}\""

    test("schedule run prints the record and alerts like a scheduled run") {
        val home = tempdir().toPath()
        TaskStore(home.resolve("tasks.json")).add(check("disk"))
        val sent = mutableListOf<String>()
        val fallback = mutableListOf<String>()
        val settings = tempdir().toPath().resolve("settings.json")
        // --provider claude without --model: no model server, which a check doesn't need (same as run-due).
        val result = inHome(ScheduleRunCommand(alerts = { mapOf("discord" to Notifier { _, r -> sent += r.summary }) },
            alertFallback = Notifier { _, r -> fallback += r.summary }, settingsFile = settings),
            "${dirs(home)} --provider claude disk")
        result.statusCode shouldBe 0
        result.stdout.lines().first() shouldBe "disk  Succeeded  Alert firing: disk · 95 (breached > 90)"
        sent.single() shouldContain "Alert firing: disk"
        fallback shouldBe emptyList()
        RunLog(home.resolve("runs.jsonl")).forTask("disk").single().check!!.event shouldBe AlertEvent.FIRING
        inHome(ScheduleRunCommand(alerts = { emptyMap() }, settingsFile = settings), "${dirs(home)} --provider claude nope").stdout shouldContain "No task found with id nope"
    }

    test("schedule test writes nothing and sends nothing") {
        val home = tempdir().toPath()
        TaskStore(home.resolve("tasks.json")).add(check("disk"))
        val log = RunLog(home.resolve("runs.jsonl"))
        log.append(RunRecord("disk", 1L, 2L, RunOutcome.Succeeded, "", check = reading(CheckState.OK)))
        val result = inHome(ScheduleTestCommand(settingsFile = tempdir().toPath().resolve("settings.json")), "--schedule-dir \"$home\" disk")
        result.stdout.trim() shouldBe "bad · 95 (breached > 90) · would fire"
        log.readAll().size shouldBe 1
    }

    test("scheduleTestLine says what the run would do") {
        scheduleTestLine(CheckReading(CheckState.BAD, 503.0, "HTTP 503 in 1184ms (expected 2xx)", AlertEvent.FIRING)) shouldBe
            "bad · HTTP 503 in 1184ms (expected 2xx) · would fire"
        scheduleTestLine(CheckReading(CheckState.OK, null, "HTTP 200 in 80ms", AlertEvent.RESOLVED)) shouldBe "ok · HTTP 200 in 80ms · would resolve"
        scheduleTestLine(CheckReading(CheckState.OK, null, "HTTP 200\u001b[31m in\n80ms")) shouldBe "ok · HTTP 200 in 80ms · no change"
    }

    test("scheduleRunLines puts later summary lines under the first, on one line each") {
        val task = check("disk")
        scheduleRunLines(task, RunRecord("disk", 1L, 2L, RunOutcome.Succeeded, "Alert firing: disk · 95\nDisk filled by\u001b[2J logs\nrunbook x: ok")) shouldBe
            listOf("disk  Succeeded  Alert firing: disk · 95", "  Disk filled by logs", "  runbook x: ok")
        scheduleRunLines(task, RunRecord("disk", 1L, 2L, RunOutcome.Failed("bash\nis not available"), "")) shouldBe
            listOf("disk  Failed  bash is not available")
    }

    /** The chat runtime a slash command builds its engine from. */
    fun chatRuntime() = Sophi.runtime {
        provider = mockk(); model = "test-model"; contextWindowTokens(100_000)
        sessionsDir = tempdir().toPath()
        builtinTools(root = tempdir().toPath())
        confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
    }

    test("/schedule test in chat sends nothing and writes nothing") {
        val home = tempdir().toPath()
        TaskStore(home.resolve("tasks.json")).add(check("disk"))
        val sent = mutableListOf<String>()
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), chatRuntime(), AgentConfig(model = "test-model"), scheduleDir = home,
            scheduleAlerts = mapOf("discord" to Notifier { _, r -> sent += r.summary }, "desktop" to Notifier { _, r -> sent += r.summary })) { out += it }
        handler.handle("/schedule test disk", AgentSession(id = "s1"))
        out shouldBe listOf("bad · 95 (breached > 90) · would fire")
        sent shouldBe emptyList()
        java.nio.file.Files.exists(home.resolve("runs.jsonl")) shouldBe false
    }

    test("/schedule run in chat alerts, and the secret it read is masked from then on") {
        val home = tempdir().toPath()
        TaskStore(home.resolve("tasks.json")).add(check("disk"))
        val secret = "http://127.0.0.1:1/api/webhooks/42/s3cret-webhook-token"
        val runtime = chatRuntime()
        runtime.maskSecrets(secret) shouldBe secret
        val fallback = mutableListOf<String>()
        val alerts = chatAlertNotifiers(emptyMap(), runtime, store = null, getenv = { if (it == "SOPHI_ALERT_DISCORD_WEBHOOK") secret else null }) +
            ("desktop" to Notifier { _, r -> fallback += r.summary })
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), runtime, AgentConfig(model = "test-model"), scheduleDir = home,
            scheduleAlerts = alerts) { out += it }
        handler.handle("/schedule run disk", AgentSession(id = "s1"))
        // port 1 refuses: the discord send fails over to desktop, and the failure line names no secret
        out shouldBe listOf("alert via discord failed for disk: discord send failed: ConnectException", "disk  Succeeded  Alert firing: disk · 95 (breached > 90)")
        fallback.single() shouldContain "Alert firing: disk"
        out.joinToString("\n") shouldNotContain "s3cret"
        runtime.maskSecrets("posted to $secret") shouldNotContain secret
    }

    test("a secret chat alerts read from the session's secret store is masked from then on") {
        val home = tempdir().toPath()
        TaskStore(home.resolve("tasks.json")).add(check("disk"))
        val secret = "http://127.0.0.1:1/api/webhooks/42/st0red-webhook-token"
        val runtime = chatRuntime()
        val store = object : dev.sophi.core.credentials.CredentialStore {
            override fun get(name: String, actor: String) = secret
            override fun set(name: String, value: String, actor: String) {}
            override fun remove(name: String, actor: String) {}
            override fun names(actor: String) = emptyList<String>()
        }
        val alerts = chatAlertNotifiers(emptyMap(), runtime, store, getenv = { null }) + ("desktop" to Notifier { _, _ -> })
        SlashHandler(mockk<SessionManager>(relaxed = true), runtime, AgentConfig(model = "test-model"), scheduleDir = home,
            scheduleAlerts = alerts) { }.handle("/schedule run disk", AgentSession(id = "s1"))
        runtime.maskSecrets("posted to $secret") shouldNotContain secret
    }

    test("/schedule run and test need an id; unknown subcommands list them") {
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "test-model"), scheduleDir = tempdir().toPath()) { out += it }
        handler.handle("/schedule run", AgentSession(id = "s1"))
        handler.handle("/schedule banana", AgentSession(id = "s1"))
        out shouldBe listOf("Usage: /schedule run <task-id>", "Unknown /schedule subcommand: banana  Available: list log run test pause resume remove")
    }
    test("schedule test says why there was no reading, and looks at the id before building anything") {
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        store.add(check("gone").copy(cwd = "/no/such/dir"))
        store.add(ScheduledTask(id = "digest", name = "digest", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val ok = tempdir().toPath().resolve("settings.json")
        inHome(ScheduleTestCommand(settingsFile = ok), "--schedule-dir \"$home\" gone").stdout.trim() shouldBe "gone: cwd /no/such/dir is not a directory"
        // A bad schedule-workdir fails the runtime build: an unknown id or a non-check must be answered before it.
        val bad = tempdir().toPath().resolve("settings.json").also { java.nio.file.Files.writeString(it, """{"schedule-workdir":"relative/work"}""") }
        inHome(ScheduleTestCommand(settingsFile = bad), "--schedule-dir \"$home\" nope").let { it.statusCode shouldBe 0; it.stdout.trim() shouldBe "No task found with id nope" }
        inHome(ScheduleTestCommand(settingsFile = bad), "--schedule-dir \"$home\" digest").stdout.trim() shouldBe "digest is not a check; only checks can be tested"
    }
})
