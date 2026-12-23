package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.ai.api.UnavailableProvider
import dev.sophi.ai.providers.LocalServer
import dev.sophi.ai.providers.discoverLocalServer
import dev.sophi.ai.api.LLMProvider
import dev.sophi.calendar.provider.CalendarProvider
import dev.sophi.calendar.tools.buildCalendarProvider
import dev.sophi.core.credentials.CredentialStore
import dev.sophi.core.credentials.osCredentialStore
import dev.sophi.core.tools.HostOs
import dev.sophi.core.tools.oneLine
import dev.sophi.memory.MemoryPlugin
import dev.sophi.schedule.engine.ScheduleEngine
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.notify.ALERT_DISCORD_ENV
import dev.sophi.schedule.notify.ALERT_DISCORD_SECRET
import dev.sophi.schedule.notify.ALERT_TELEGRAM_ENV
import dev.sophi.schedule.notify.ALERT_TELEGRAM_SECRET
import dev.sophi.schedule.notify.CrossPlatformNotifier
import dev.sophi.schedule.notify.DiscordWebhookNotifier
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.notify.TelegramNotifier
import dev.sophi.schedule.notify.alertSecret
import dev.sophi.sdk.ModelCatalog
import dev.sophi.sdk.Sophi
import dev.sophi.sdk.SophiRuntime
import dev.sophi.sdk.TournamentTool
import dev.sophi.sdk.schedulerTickLine
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal data class ScheduleRuntime(
    val engine: ScheduleEngine,
    val memoryPlugin: MemoryPlugin?,
    val runtime: dev.sophi.sdk.SophiRuntime,
    /** Flow runs: the scheduler fires flow tasks through it; call [flowTick] each round for waits and restarts. */
    val flows: dev.sophi.flows.FlowScheduler,
    val flowEngine: dev.sophi.flows.Engine,
    /** The timers and watches of every approved flow ([dev.sophi.flows.flowTimerStore]), shared with the app. */
    val flowTimers: ScheduleEngine,
) {
    /**
     * Flow timers and watches, runs a stopped process left, and runs whose wait is over — only when no other process
     * (the app, while it is open) holds the flow timer lease. Held for this round only, so an app that opens takes over.
     */
    suspend fun flowTick() {
        dev.sophi.flows.FlowTimerLease().use { flows.tickTimers(it, flowTimers) }
    }
}

internal fun buildScheduleEngine(
    resolved: ResolvedProvider,
    apiKeyOption: String?,
    scheduleDir: Path,
    sessionsDir: Path,
    agentsDir: Path,
    braveApiKeyOption: String?,
    taskTimeoutSeconds: Long = 300,
    maxTokens: Int = 4096,
    memoryHome: Path? = null,
    embeddingModel: String? = null,
    embeddingBaseUrl: String? = null,
    embeddingApiKey: String? = null,
    embeddingDimensions: Int = 1536,
    onWarning: (String) -> Unit = { System.err.println(it) },
    versioningHome: Path = defaultVersioningHome,
    evalsDir: Path = Path.of("evals"),
    llmTimeoutSeconds: Long = 60,
    llmMaxRetries: Int = 2,
    /** Scheduled runs connect these MCP servers (secrets from the Keychain, stored sign-ins); null = none. */
    mcpConfigPath: Path? = null,
    planFirst: dev.sophi.core.dryrun.PlanFirst = dev.sophi.core.dryrun.PlanFirst.OUTSIDE,
    trustReadOnlyHints: Boolean = true,
    /** Where scheduled runs' file tools act and what their checkpoints cover: the process's working directory. */
    workspaceRoot: Path = Path.of("").toAbsolutePath(),
    /** Why no model server answered ([resolveForSchedule]); set = every model call fails with it, checks still run. */
    unavailable: String? = null,
    /** Alert channels by name ([alertNotifiers]); empty = every notification goes to the hub (or desktop). */
    alertChannels: Map<String, Notifier> = emptyMap(),
    /** Where an alert goes when none of [alertChannels] took it. */
    alertFallback: Notifier = CrossPlatformNotifier(),
    /** Where scheduled runs' reports go and `my_day` reads them from (the `reports-dir` setting). */
    reportsDir: Path,
    /** `my_day`'s calendar; read when asked, and `my_day` shows the day without events when it can't be read. */
    calendar: () -> CalendarProvider = ::buildCalendarProvider,
    /** The model provider; null = built from [resolved] (or the unavailable placeholder). */
    provider: LLMProvider? = null,
): ScheduleRuntime {
    val model = resolved.model
    // One meter for every model call here, run_tournament's included, so `sophi usage` counts them all.
    val modelCatalog = loadModelCatalog(onWarning)
    val metered = dev.sophi.sdk.MeteredProvider.wrap(
        provider ?: unavailable?.let(::UnavailableProvider) ?: buildProvider(resolved, apiKeyOption, llmTimeoutSeconds, llmMaxRetries), model, modelCatalog, resolved.cloud, resolved.catalogProvider
    )
    val contextWindowTokens = resolved.contextWindowTokens
    val registry = dev.sophi.core.tools.ToolRegistry()
    registry.register(
        TournamentTool(
            provider = metered, model = model, contextWindowTokens = contextWindowTokens,
            sessionsDir = sessionsDir, versioningHome = versioningHome, evalsDir = evalsDir
        )
    )
    val proposalStore = dev.sophi.schedule.store.ProposalStore(scheduleDir.resolve("proposals.jsonl"))
    val runtime = Sophi.runtime {
        this.provider = metered
        this.metered = metered
        this.model = model
        this.sessionsDir = sessionsDir
        contextWindowTokens(contextWindowTokens)
        toolRegistry(registry)
        // Same as an interactive session (CliRuntime): scheduled file changes are undoable.
        builtinTools(root = workspaceRoot, braveApiKey = braveApiKeyOption)
        checkpoints(onWarning = onWarning)
        agentsDir(agentsDir)
        auditLog()
        // Priced like an interactive session, so `sophi usage` shows what scheduled runs cost.
        priced = resolved.cloud
        catalogProvider = resolved.catalogProvider
        this.modelCatalog = modelCatalog
        usageLedger(dev.sophi.sdk.UsageLedger(onWarning = onWarning))
        permissionRules(workspaceRoot)
        reports(reportsDir.also { d -> reportsDirWarning(d)?.let(onWarning) }, { from, to -> calendarDayEvents(calendar(), from, to) }, scheduleDir = scheduleDir)
        tool(dev.sophi.schedule.tools.ProposeImprovementTool())
        plugin(dev.sophi.schedule.tools.ProposalPlugin(proposalStore))
        if (mcpConfigPath != null && mcpConfigPath.toFile().exists()) {
            credentials()
            onMcpSignInNeeded { server -> onWarning(dev.sophi.mcp.auth.signInNotice(server)) }
            mcpConfig(mcpConfigPath)
        }
        if (planFirst != dev.sophi.core.dryrun.PlanFirst.OFF) planFirst(planFirst, trustReadOnlyHints)
        if (memoryHome != null) {
            this.memoryHome = memoryHome
            if (embeddingModel == null || embeddingBaseUrl == null) {
                onWarning("memory: disabled — --memory needs --embedding-model and --embedding-base-url")
            } else {
                memory(embeddingModel, embeddingBaseUrl, embeddingApiKey, embeddingDimensions, onWarning)
            }
        }
    }
    // launchd starts in /, cron in the home folder: both too broad to snapshot, so say so now, not silently per run.
    runtime.checkpointStore?.refusal?.let(onWarning)
    // Flows (artifacts of kind flow) run through this runtime; their tasks live in the same task list.
    val flowHome = FlowHome(FlowHome.DEFAULT)
    val flowEngine = flowHome.engine(dev.sophi.flows.RuntimeEffects(runtime, flowHome.flows))
    val flows = flowHome.scheduler(flowEngine)
    // Flow tasks this schedule held from before flow timers were shared move to the flows' own store.
    flows.adopt(dev.sophi.schedule.store.TaskStore(scheduleDir.resolve("tasks.json")))
    val engine = runtime.scheduleEngine(
        taskStore = dev.sophi.schedule.store.TaskStore(scheduleDir.resolve("tasks.json")),
        runLog = dev.sophi.schedule.store.RunLog(scheduleDir.resolve("runs.jsonl")),
        // With channels, desktop is the fallback (the hub is a channel of its own) and a failed send reaches onWarning.
        notifier = if (alertChannels.isEmpty()) HubFallbackNotifier() else alertFallback,
        alertChannels = alertChannels,
        onAlertError = onWarning,
        taskTimeoutMs = taskTimeoutSeconds * 1000,
        maxTokens = maxTokens,
        runFlow = flows::fireScheduled,
        providerName = resolved.type,
    )
    val flowTimers = runtime.scheduleEngine(
        taskStore = flowHome.tasks,
        runLog = dev.sophi.flows.flowTimerLog(flowHome.root),
        notifier = if (alertChannels.isEmpty()) HubFallbackNotifier() else alertFallback,
        alertChannels = alertChannels,
        onAlertError = onWarning,
        taskTimeoutMs = taskTimeoutSeconds * 1000,
        maxTokens = maxTokens,
        runFlow = flows::fireScheduled,
        providerName = resolved.type,
    )
    return ScheduleRuntime(engine, runtime.memoryPlugin, runtime, flows, flowEngine, flowTimers)
}

/** Scheduled runs start from launchd, not a project directory: their MCP servers are the user-wide ones. */
internal fun defaultScheduleMcpConfig(): Path = Path.of(System.getProperty("user.home"), ".sophi", "mcp.json")

/** The plan-first choices saved with /settings, for scheduled runs (they take no start flags). */
internal fun savedPlanFirst(store: CliSettingsStore = CliSettingsStore {}): Pair<dev.sophi.core.dryrun.PlanFirst, Boolean> {
    val saved = store.saved()
    val mode = saved["plan-first"]?.let { v -> dev.sophi.core.dryrun.PlanFirst.entries.firstOrNull { it.name.equals(v, ignoreCase = true) } }
    return (mode ?: dev.sophi.core.dryrun.PlanFirst.OUTSIDE) to (saved["trust-read-only-hints"]?.toBooleanStrictOrNull() ?: true)
}

internal fun defaultScheduleDir(): Path = Path.of(System.getProperty("user.home"), ".sophi", "schedule")

/**
 * Where scheduled model runs act: the `schedule-workdir` setting, else `~/.sophi/schedule/work` (created); the daemon
 * keeps its cwd (null) when unset. A set value must be an existing absolute folder (`~/` allowed): a relative one
 * would resolve against launchd's or cron's cwd, and a missing one would quietly give every run an empty root.
 */
internal fun scheduleWorkdir(saved: Map<String, String>, daemon: Boolean, home: Path = Path.of(System.getProperty("user.home")), label: String = "schedule-workdir"): Path? {
    val set = saved["schedule-workdir"]?.trim()?.takeIf { it.isNotEmpty() }
    if (set != null) {
        val path = runCatching { if (set == "~" || set.startsWith("~/")) home.resolve(set.removePrefix("~").removePrefix("/")) else Path.of(set) }.getOrNull()
        // A UsageError: the daemon prints it as a plain Clikt error; run-due's catch-all logs it as a crashed line.
        if (path == null || !path.isAbsolute || !Files.isDirectory(path)) throw UsageError("$label ${oneLine(set)} is not an existing absolute folder")
        return path
    }
    if (daemon) return null
    return Files.createDirectories(home.resolve(".sophi/schedule/work"))
}

/** The OS secret store; without one, alert secrets come from env vars only. */
internal fun alertCredentialStore(os: HostOs = HostOs.current): CredentialStore? = osCredentialStore(os = os)

/** Every alert channel the scheduler can send to; telegram only once `alert-telegram-chat` is set. Secrets are read at send time. */
internal fun alertNotifiers(saved: Map<String, String>, store: CredentialStore?, getenv: (String) -> String? = System::getenv): Map<String, Notifier> = buildMap {
    put("hub", HubFallbackNotifier(hubPort = saved["hub-port"]?.toIntOrNull() ?: 8765))
    put("desktop", CrossPlatformNotifier())
    put("discord", DiscordWebhookNotifier(alertSecret(ALERT_DISCORD_SECRET, ALERT_DISCORD_ENV, store, getenv)))
    saved["alert-telegram-chat"]?.trim()?.takeIf { it.isNotEmpty() }?.let { chat ->
        put("telegram", TelegramNotifier(alertSecret(ALERT_TELEGRAM_SECRET, ALERT_TELEGRAM_ENV, store, getenv), chat))
    }
}

/**
 * [alertNotifiers] for a chat session, reading [store] (the one the session already probed): every secret they read,
 * secret store or env, joins [runtime]'s mask, so the transcript can't keep it.
 */
internal fun chatAlertNotifiers(
    saved: Map<String, String>,
    runtime: SophiRuntime,
    store: CredentialStore?,
    getenv: (String) -> String? = System::getenv,
): Map<String, Notifier> {
    val mask = runtime.secretMask
    val masked = store?.let { s -> object : CredentialStore by s {
        override fun get(name: String, actor: String) = s.get(name, actor)?.also { mask?.add(it) }
    } }
    return alertNotifiers(saved, masked) { name -> getenv(name)?.also { mask?.add(it) } }
}

/** Whether a check may name [channel] in `alert_via`: hub and desktop always; discord with its webhook; telegram with a token and a chat. */
internal fun alertChannelConfigured(
    saved: Map<String, String>,
    store: CredentialStore?,
    getenv: (String) -> String? = System::getenv,
): (String) -> Boolean = { channel ->
    when (channel) {
        "hub", "desktop" -> true
        "discord" -> alertSecret(ALERT_DISCORD_SECRET, ALERT_DISCORD_ENV, store, getenv)() != null
        "telegram" -> !saved["alert-telegram-chat"].isNullOrBlank() && alertSecret(ALERT_TELEGRAM_SECRET, ALERT_TELEGRAM_ENV, store, getenv)() != null
        else -> false
    }
}

/** The `alert-channels` setting: comma-separated channel names a new check alerts through; blank = hub. */
internal fun alertDefaults(value: String?): List<String> =
    value.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("hub") }

/**
 * [resolve] for scheduled runs: no model server is not fatal, so checks still probe and alert. Returns the
 * provider (a placeholder when none answered, never a cloud model) and the reason, if any, for the caller to report;
 * [log] gets resolution's own warnings.
 */
internal fun ProviderOptions.resolveForSchedule(
    log: (String) -> Unit,
    catalog: ModelCatalog = loadModelCatalog(),
    discover: () -> LocalServer? = { discoverLocalServer() },
): Pair<ResolvedProvider, String?> = try {
    resolve(catalog, discover).also { r -> r.warnings.forEach(log) } to null
} catch (e: UsageError) {
    val reason = e.message ?: "no model server"
    ResolvedProvider("local", null, model ?: "unavailable", 8192, null, emptyList()) to reason
}

private val SCHEDULER_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")

/** One scheduler-log line: `2026-12-17T10:55:00 run-due: <msg>`, on one line whatever [msg] holds. */
internal fun schedulerLine(msg: String, now: LocalDateTime = LocalDateTime.now()): String =
    "${now.format(SCHEDULER_TIME)} run-due: ${oneLine(msg).removePrefix("run-due: ")}"


/** One run-due tick in the scheduler log (stderr): each warning as it comes, then the tick line that counts them. */
internal class TickReport(private val print: (String) -> Unit = { System.err.println(it) }) {
    // Tasks run concurrently, and a failed alert send warns from whichever one sent it.
    private val warnings = java.util.concurrent.atomic.AtomicInteger()

    fun warn(msg: String) { warnings.incrementAndGet(); print(schedulerLine(msg)) }

    /** Printed, not counted: a standing fact (say, an unreadable context window) that would keep every tick unclean. */
    fun note(msg: String) = print(schedulerLine(msg))

    fun tick(records: List<RunRecord>) {
        val failed = records.mapNotNull { r -> (r.outcome as? RunOutcome.Failed)?.let { "${r.taskId}: ${it.error.lineSequence().first()}" } }
        print(schedulerLine(schedulerTickLine(records.size, failed, warnings.get())))
    }
}
