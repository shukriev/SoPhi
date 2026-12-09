package dev.sophi.cli

import dev.sophi.memory.MemoryPlugin
import dev.sophi.schedule.engine.ScheduleEngine
import dev.sophi.sdk.Sophi
import dev.sophi.sdk.TournamentTool
import java.nio.file.Path

internal data class ScheduleRuntime(val engine: ScheduleEngine, val memoryPlugin: MemoryPlugin?, val runtime: dev.sophi.sdk.SophiRuntime)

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
): ScheduleRuntime {
    val provider = buildProvider(resolved, apiKeyOption, llmTimeoutSeconds, llmMaxRetries)
    val model = resolved.model
    val contextWindowTokens = resolved.contextWindowTokens
    val registry = dev.sophi.core.tools.ToolRegistry()
    registry.register(
        TournamentTool(
            provider = provider, model = model, contextWindowTokens = contextWindowTokens,
            sessionsDir = sessionsDir, versioningHome = versioningHome, evalsDir = evalsDir
        )
    )
    val proposalStore = dev.sophi.schedule.store.ProposalStore(scheduleDir.resolve("proposals.jsonl"))
    val runtime = Sophi.runtime {
        this.provider = provider
        this.model = model
        this.sessionsDir = sessionsDir
        contextWindowTokens(contextWindowTokens)
        toolRegistry(registry)
        // Same as an interactive session (CliRuntime): scheduled file changes are undoable.
        builtinTools(root = workspaceRoot, braveApiKey = braveApiKeyOption)
        checkpoints(onWarning = onWarning)
        agentsDir(agentsDir)
        auditLog()
        permissionRules(Path.of("").toAbsolutePath())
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
    val engine = runtime.scheduleEngine(
        taskStore = dev.sophi.schedule.store.TaskStore(scheduleDir.resolve("tasks.json")),
        runLog = dev.sophi.schedule.store.RunLog(scheduleDir.resolve("runs.jsonl")),
        notifier = HubFallbackNotifier(),
        taskTimeoutMs = taskTimeoutSeconds * 1000,
        maxTokens = maxTokens
    )
    return ScheduleRuntime(engine, runtime.memoryPlugin, runtime)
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
