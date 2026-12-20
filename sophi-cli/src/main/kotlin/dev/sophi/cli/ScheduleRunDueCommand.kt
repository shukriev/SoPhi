package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import dev.sophi.schedule.engine.ScheduleEngine
import dev.sophi.schedule.notify.CrossPlatformNotifier
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.TaskStore
import dev.sophi.sdk.SCHEDULER_LOG
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

class ScheduleRunDueCommand(
    /** The alert channels for these saved settings (tests swap in their own). */
    private val alerts: (Map<String, String>) -> Map<String, Notifier> = { alertNotifiers(it, alertCredentialStore()) },
    /** Where an alert goes when no channel took it. */
    private val alertFallback: Notifier = CrossPlatformNotifier(),
    private val settingsFile: Path = DEFAULT_SETTINGS_FILE,
) : CliktCommand(
    name = "run-due",
    help = "Run any scheduled/goal tasks that are currently due, then exit. Intended to be invoked by launchd/cron."
) {
    private val provider by ProviderOptions()
    private val options by ScheduleRunOptions()

    override fun run() = runBlocking {
        // stderr is the scheduler log (launchd's StandardErrorPath, cron's 2>&1): every line here is timestamped,
        // and every run ends with a tick line, so `sophi doctor` sees when the problems stopped.
        val report = TickReport()
        try {
            // In place, not replaced: launchd's (or cron's `>>`) handle on the log is this process's own stderr.
            dev.sophi.schedule.store.trimToTail(defaultScheduleDir().resolve(SCHEDULER_LOG), 1_000_000)
            // launchd calls this every minute: only probe for a model server when a task is actually due.
            val now = System.currentTimeMillis()
            val due = TaskStore(Path.of(options.scheduleDirStr).resolve("tasks.json")).list()
                .any { it.enabled && (it.nextRunAtMs ?: Long.MAX_VALUE) <= now }
            // A flow run waiting for a time that has come, or left mid-step by a stopped process, needs a runtime too.
            val flowsDue = FlowHome(FlowHome.DEFAULT).runs.unfinished().any { r ->
                r.waitingUntilMs.values.any { it <= now } || r.results.values.any { it.status == "started" }
            }
            if (!due && !flowsDue) return@runBlocking report.tick(emptyList())
            val settings = CliSettingsStore(settingsFile, onWarning = report::warn)
            val saved = settings.saved()
            val workdir = scheduleWorkdir(saved, daemon = false)!!
            // Resolution's warnings are standing facts (printed, not counted); no model server is worth a look.
            val scheduled = options.scheduled(provider, settings, workdir, report::warn, report::note, alerts(saved), alertFallback)
            report.tick(scheduled.engine.tickOnce(now))
            scheduled.flowTick()
        } catch (e: Throwable) {
            // Bad permission rules land here too: the log is the only place anyone will look.
            System.err.println(schedulerLine("crashed: ${e.message ?: e::class.simpleName} at ${e.stackTrace.firstOrNull()}"))
            throw ProgramResult(1)
        }
    }
}

/** The options and engine wiring `run-due` and `schedule run` share, so a run started by hand is handled like a scheduled one. */
internal class ScheduleRunOptions : OptionGroup() {
    val scheduleDirStr: String by option("--schedule-dir")
        .default("${System.getProperty("user.home")}/.sophi/schedule")
    private val sessionsDirStr: String by option("--sessions-dir")
        .default("${System.getProperty("user.home")}/.sophi/sessions")
    private val agentsDirStr: String by option("--agents-dir")
        .default("${System.getProperty("user.home")}/.sophi/agents")
    private val braveApiKeyOption: String? by option("--brave-api-key")
    private val taskTimeoutSeconds: Long by option(
        "--task-timeout-seconds",
        help = "Hard cap on one task's run (all iterations combined for goal tasks). " +
            "There's no one watching an unattended run to Ctrl-C a hang, so it fails as " +
            "RunOutcome.Failed instead of blocking forever. Raise this for slow local models."
    ).long().default(300)
    private val maxTokens: Int by option(
        "--max-tokens",
        help = "Max completion tokens per turn. Raise this for local reasoning models — hidden " +
            "chain-of-thought counts against this budget, so a low value can exhaust it before " +
            "the model ever emits an answer or tool call."
    ).int().default(4096)

    /** No model server is [warn]ed and every model call fails with it (checks still run); resolution's own warnings go to [note]. */
    fun engine(
        provider: ProviderOptions, settings: CliSettingsStore, workdir: Path,
        warn: (String) -> Unit, note: (String) -> Unit, alerts: Map<String, Notifier>, alertFallback: Notifier,
    ): ScheduleEngine = scheduled(provider, settings, workdir, warn, note, alerts, alertFallback).engine

    /** [engine] plus the flow scheduler that shares its runtime (`run-due` also advances flow runs). */
    fun scheduled(
        provider: ProviderOptions, settings: CliSettingsStore, workdir: Path,
        warn: (String) -> Unit, note: (String) -> Unit, alerts: Map<String, Notifier>, alertFallback: Notifier,
    ) = run {
        val (resolved, unavailable) = provider.resolveForSchedule(note, loadModelCatalog(note))
        unavailable?.let(warn)
        val (planFirst, trustHints) = savedPlanFirst(settings)
        buildScheduleEngine(
            resolved, provider.apiKey,
            Path.of(scheduleDirStr), Path.of(sessionsDirStr), Path.of(agentsDirStr), braveApiKeyOption,
            taskTimeoutSeconds, maxTokens,
            onWarning = warn,
            llmTimeoutSeconds = provider.timeoutSeconds, llmMaxRetries = provider.maxRetries,
            mcpConfigPath = defaultScheduleMcpConfig(),
            planFirst = planFirst, trustReadOnlyHints = trustHints,
            reportsDir = savedReportsDir(settings),
            workspaceRoot = workdir,
            unavailable = unavailable,
            alertChannels = alerts,
            alertFallback = alertFallback,
        )
    }
}
