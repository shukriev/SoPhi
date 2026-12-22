package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import dev.sophi.core.tools.oneLine
import dev.sophi.schedule.engine.ALERT_FIRING
import dev.sophi.schedule.engine.ALERT_RESOLVED
import dev.sophi.schedule.engine.CHECK_STEADY
import dev.sophi.schedule.engine.ScheduleEngine
import dev.sophi.schedule.engine.checkStatus
import dev.sophi.schedule.model.AlertEvent
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.notify.CrossPlatformNotifier
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId

class ScheduleList(private val home: Path, private val zone: ZoneId = ZoneId.systemDefault(), private val echo: (String) -> Unit) {
    fun run() {
        val tasks = TaskStore(home.resolve("tasks.json")).list()
        if (tasks.isEmpty()) { echo("No scheduled tasks."); return }
        val runs = RunLog(home.resolve("runs.jsonl")).readAll().groupBy { it.taskId }
        tasks.forEach {
            val state = if (it.enabled) "enabled" else it.pausedReason?.let { r -> "paused after repeated failures (${oneLine(r)})" } ?: "paused"
            // Checks only: where the check stands now, from its own runs.
            val check = checkStatus(it, runs[it.id].orEmpty())?.let { s -> "  " + s.label(zone).let { l -> if (s.firing) paint(Role.DEL, l) else l } }.orEmpty()
            echo("${it.id}  $state  ${oneLine(it.name)}  (${it.mode::class.simpleName})$check")
        }
    }
}

/** A run started by hand: the outcome and the summary's first line, then its later lines (an explanation, a runbook) under it. */
internal fun scheduleRunLines(task: ScheduledTask, record: RunRecord): List<String> {
    val outcome = record.outcome
    val why = (outcome as? RunOutcome.Failed)?.error ?: (outcome as? RunOutcome.Skipped)?.reason
    val lines = record.summary.lines().filter { it.isNotBlank() }.ifEmpty { listOfNotNull(why) }.map(::modelLine)
    val first = lines.firstOrNull()?.let { l ->
        val role = when {
            l.startsWith(ALERT_FIRING) || outcome is RunOutcome.Failed -> Role.DEL
            l.startsWith(ALERT_RESOLVED) -> Role.OK
            l.startsWith(CHECK_STEADY) -> Role.F
            else -> Role.T
        }
        "  " + paint(role, l)
    }.orEmpty()
    return listOf(paint(Role.M, task.id) + "  " + outcome::class.simpleName + first) + lines.drop(1).map { paint(Role.F, "  ") + it }
}

/** What `schedule test` saw: `bad · HTTP 503 in 1184ms (expected 2xx) · would fire`. */
internal fun scheduleTestLine(reading: CheckReading): String {
    val verdict = when (reading.event) { AlertEvent.FIRING -> "would fire"; AlertEvent.RESOLVED -> "would resolve"; null -> "no change" }
    return paint(if (reading.state == CheckState.BAD) Role.DEL else Role.OK, reading.state.name.lowercase()) +
        " · " + modelLine(reading.detail) + " · " + paint(Role.F, verdict)
}

/** Runs [id] now through [engine], logged and alerting like a scheduled run. */
internal suspend fun scheduleRun(engine: ScheduleEngine, store: TaskStore, id: String): List<String> {
    val task = store.get(id) ?: return listOf("No task found with id ${oneLine(id)}")
    return engine.runNow(id)?.let { scheduleRunLines(task, it) } ?: listOf("No task found with id ${oneLine(id)}")
}

/** Why [id] can't be tested (no such task, or not a check); null = it can. */
internal fun notTestable(store: TaskStore, id: String): String? {
    val task = store.get(id) ?: return "No task found with id ${oneLine(id)}"
    return if (task.mode !is TaskMode.Check) "${oneLine(id)} is not a check; only checks can be tested" else null
}

/** Probes check [id] once; writes and sends nothing. */
internal suspend fun scheduleTest(engine: ScheduleEngine, store: TaskStore, id: String): String {
    notTestable(store, id)?.let { return it }
    val (reading, stopped) = try { engine.testCheck(id) } catch (e: TimeoutCancellationException) { return "${oneLine(id)}: the probe timed out" }
        ?: return "No task found with id ${oneLine(id)}"
    if (reading != null) return scheduleTestLine(reading)
    val why = (stopped as? RunOutcome.Failed)?.error ?: (stopped as? RunOutcome.Skipped)?.reason ?: "the probe gave no reading"
    return "${oneLine(id)}: ${oneLine(why)}"
}

class ScheduleRunCommand(
    /** The alert channels for these saved settings (tests swap in their own). */
    private val alerts: (Map<String, String>) -> Map<String, Notifier> = { alertNotifiers(it, alertCredentialStore()) },
    /** Where an alert goes when no channel took it. */
    private val alertFallback: Notifier = CrossPlatformNotifier(),
    private val settingsFile: Path = DEFAULT_SETTINGS_FILE,
) : CliktCommand(name = "run", help = "Run one scheduled task now, as the scheduler would: it is logged, and a check alerts") {
    private val provider by ProviderOptions()
    private val options by ScheduleRunOptions()
    private val id by argument()

    override fun run() = runBlocking {
        val warn = { m: String -> echo(oneLine(m), err = true) }
        val store = TaskStore(Path.of(options.scheduleDirStr).resolve("tasks.json"))
        // Before resolving: no model server is probed for a typo.
        if (store.get(id) == null) return@runBlocking echo("No task found with id ${oneLine(id)}")
        val settings = CliSettingsStore(settingsFile, onWarning = warn)
        val saved = settings.saved()
        val engine = options.engine(provider, settings, scheduleWorkdir(saved, daemon = false)!!, warn, warn, alerts(saved), alertFallback)
        scheduleRun(engine, store, id).forEach { echo(it) }
    }
}

class ScheduleTestCommand(private val settingsFile: Path = DEFAULT_SETTINGS_FILE) : CliktCommand(
    name = "test", help = "Probe a check once and say what a run would do; logs nothing, sends nothing, calls no model"
) {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val id by argument()

    override fun run() = runBlocking {
        val warn = { m: String -> echo(oneLine(m), err = true) }
        val home = Path.of(scheduleDirStr)
        // Before building a runtime: a typo or a non-check needs none.
        notTestable(TaskStore(home.resolve("tasks.json")), id)?.let { return@runBlocking echo(it) }
        val saved = CliSettingsStore(settingsFile, onWarning = warn).saved()
        val sophi = Path.of(System.getProperty("user.home"), ".sophi")
        val (engine) = buildScheduleEngine(
            ResolvedProvider("local", null, "unavailable", 8192, null, emptyList()), null,
            home, sophi.resolve("sessions"), sophi.resolve("agents"), null,
            onWarning = warn, workspaceRoot = scheduleWorkdir(saved, daemon = false)!!,
            unavailable = "schedule test calls no model",
            reportsDir = reportsDirOf(saved["reports-dir"]),
        )
        echo(scheduleTest(engine, TaskStore(home.resolve("tasks.json")), id))
    }
}

class SchedulePause(private val home: Path, private val id: String, private val echo: (String) -> Unit) {
    fun run() {
        if (TaskStore(home.resolve("tasks.json")).setEnabled(id, false)) echo("Paused $id")
        else echo("No task found with id $id")
    }
}

class ScheduleResume(private val home: Path, private val id: String, private val echo: (String) -> Unit) {
    fun run() {
        if (TaskStore(home.resolve("tasks.json")).setEnabled(id, true)) echo("Resumed $id")
        else echo("No task found with id $id")
    }
}

class ScheduleRemove(private val home: Path, private val id: String, private val echo: (String) -> Unit) {
    fun run() {
        if (TaskStore(home.resolve("tasks.json")).remove(id)) echo("Removed $id")
        else echo("No task found with id $id")
    }
}

class ScheduleLog(
    private val home: Path,
    private val taskId: String?,
    private val tail: Int,
    private val echo: (String) -> Unit
) {
    fun run() {
        val log = RunLog(home.resolve("runs.jsonl"))
        val records = (taskId?.let { log.forTask(it) } ?: log.readAll()).takeLast(tail)
        if (records.isEmpty()) { echo("No run history."); return }
        records.forEach { r ->
            // Only goal runs have a plan, so the counts are appended only when present —
            // a recurring run must not read as "replans=0".
            val plan = r.replans?.let { "  [replans=$it decompositions=${r.decompositions ?: 0}]" } ?: ""
            echo("${r.taskId}  ${r.outcome::class.simpleName}  ${r.summary}$plan")
        }
    }
}

class ScheduleListCommand : CliktCommand(name = "list") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    override fun run() = ScheduleList(Path.of(scheduleDirStr)) { echo(it) }.run()
}

class ScheduleLogCommand : CliktCommand(name = "log") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val taskId: String? by option("--task-id")
    private val tail: Int by option("--tail").int().default(20)
    override fun run() = ScheduleLog(Path.of(scheduleDirStr), taskId, tail) { echo(it) }.run()
}

class SchedulePauseCommand : CliktCommand(name = "pause") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val id by argument()
    override fun run() = SchedulePause(Path.of(scheduleDirStr), id) { echo(it) }.run()
}

class ScheduleResumeCommand : CliktCommand(name = "resume") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val id by argument()
    override fun run() = ScheduleResume(Path.of(scheduleDirStr), id) { echo(it) }.run()
}

class ScheduleRemoveCommand : CliktCommand(name = "remove") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val id by argument()
    override fun run() = ScheduleRemove(Path.of(scheduleDirStr), id) { echo(it) }.run()
}

class ScheduleInstallCronCommand : CliktCommand(
    name = "install-cron",
    help = "Print the crontab line that runs 'sophi schedule run-due' every minute (Linux, or macOS without launchd)"
) {
    private val sophiBin: String? by option("--sophi-bin", help = "Absolute path to the sophi executable (default: the launcher that started this)")
    private val workdir: String? by option("--workdir", help = "Folder the scheduler runs in (default: schedule-workdir setting, else ~/.sophi/schedule/work)")

    override fun run() {
        val bin = launcherPath(sophiBin)
        val dir = installWorkdir(workdir)
        val log = schedulerLog()
        Files.createDirectories(log.parent)
        echo(oneLine(cronLine(bin, dir, System.getenv("PATH") ?: "", log)))
        echo("Add it with: crontab -e")
    }
}
