package dev.sophi.sdk

import dev.sophi.core.context.CompactionMode
import dev.sophi.core.context.ContextCompactor
import dev.sophi.core.context.Summariser
import dev.sophi.context.ContextBudget
import dev.sophi.context.ContextEngine
import dev.sophi.context.HintGate
import dev.sophi.context.HintPlugin
import dev.sophi.context.Orientation
import dev.sophi.context.ProjectOf
import dev.sophi.context.normalizeKnob
import dev.sophi.context.OrientationPlugin
import dev.sophi.context.ContextPlugin
import dev.sophi.context.tools.contextTools
import dev.sophi.ai.api.EmbeddingProvider
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.probeEmbeddingProvider
import dev.sophi.ai.providers.buildOpenAiCompatEmbeddingProvider
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.AgentDefinitionLoader
import dev.sophi.core.agent.AgentLoop
import dev.sophi.core.agent.LoopGuardPolicy
import dev.sophi.core.agent.BackgroundSubagents
import dev.sophi.core.agent.SubagentCancelTool
import dev.sophi.core.agent.SubagentResultTool
import dev.sophi.core.agent.SubagentTool
import dev.sophi.core.agent.plan.DecomposeGoalTool
import dev.sophi.core.agent.plan.PlanLog
import dev.sophi.core.agent.plan.PlanProgressEvent
import dev.sophi.core.audit.AuditSink
import dev.sophi.core.audit.JsonlAuditSink
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.core.undo.CheckpointStore
import dev.sophi.extensions.PluginRegistry
import dev.sophi.extensions.SophiPlugin
import dev.sophi.learning.LearningConfig
import dev.sophi.learning.LearningPlugin
import dev.sophi.learning.system1FromHome
import dev.sophi.mcp.McpClientManager
import dev.sophi.mcp.config.DEFAULT_DEFER_TOOLS_OVER
import dev.sophi.mcp.config.McpConfigLoader
import dev.sophi.memory.MemoryPlugin
import dev.sophi.memory.MemoryPromptSection
import dev.sophi.memory.jane.JanesPalace
import dev.sophi.memory.jane.JanesPalaceConfig
import dev.sophi.memory.tools.ListActionablePatternsTool
import dev.sophi.memory.tools.ListHabitsTool
import dev.sophi.memory.tools.ListOpenCommitmentsTool
import dev.sophi.schedule.store.TaskStore
import dev.sophi.schedule.tools.ScheduleTaskTool
import dev.sophi.skills.SkillInvocationStore
import dev.sophi.skills.SkillRegistry
import dev.sophi.versioning.VersionStore
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.nio.file.Path

public class RuntimeBuilder {
    public var provider: LLMProvider? = null
    /** Opt-in JSONL usage log (numbers only, never content): input = all prompt tokens, cacheRead = the part served from cache. Internal experiment knob. */
    public var usageLogPath: Path? = System.getenv("SOPHI_USAGE_LOG")?.let(Path::of)
    /** Internal experiment knobs (SOPHI_CONTEXT_HINT, SOPHI_CONTEXT_ORIENTATION, SOPHI_CONTEXT_TOOLS); tests override. */
    public var contextKnobs: Map<String, String> = System.getenv()
    /** Case-insensitive knob lookup; an unset or unknown value falls back to [default]. */
    private fun knob(name: String, default: String, vararg others: String): String =
        normalizeKnob(contextKnobs[name], default, *others)
    /** Global instructions file for the orientation section; null = none. */
    public var contextGlobalInstructions: Path? = Orientation.defaultGlobal()
    /** Required before [build]: SoPhi never picks a model for you. */
    public var model: String? = null
    /** Prices, windows and capabilities; with [priced] true, each request's cost is counted from it. */
    @ExperimentalSophiApi
    public var modelCatalog: ModelCatalog? = null
    /** Whether this provider bills (a cloud API); false for a local server, whose requests cost nothing. */
    @ExperimentalSophiApi
    public var priced: Boolean = false
    /** The catalog provider to prefer when an id is listed by several (`anthropic`, `openrouter`, …). */
    @ExperimentalSophiApi
    public var catalogProvider: String? = null
    private var maxUsd: Double? = null
    /**
     * A meter the host already put under its own wrappers (e.g. System 1, so locally served judgments
     * aren't billed): [provider] is then used as is and this one counts. Null = the builder wraps [provider].
     */
    @ExperimentalSophiApi
    public var metered: MeteredProvider? = null
    /** Stops the session's work once it has cost [maxUsd] dollars: the turn ends with TurnStopReason.BudgetExceeded. */
    public fun budget(maxUsd: Double): RuntimeBuilder = apply { this.maxUsd = maxUsd }
    private var usageLedger: UsageLedger? = null
    /** Writes one line per model request (tokens, cost when priced, time, session, chat/schedule/subagent) to [ledger]. Off by default. */
    @ExperimentalSophiApi
    public fun usageLedger(ledger: UsageLedger = UsageLedger()): RuntimeBuilder = apply { usageLedger = ledger }
    private var fallbacks: List<FallbackModel> = emptyList()
    /**
     * Models to try, in order, when the session's model is unavailable (server down, model not loaded, 5xx):
     * the rest of that turn runs on the next one, and the turn reports it (TurnEvent.ModelFallback).
     * None by default. Only what is listed here is ever tried, so a cloud model is used only if you list one.
     */
    public fun fallback(vararg models: FallbackModel): RuntimeBuilder = apply { fallbacks = models.toList() }

    private var maskForCloud: ((String) -> Boolean)? = null
    /**
     * Opt-in: before a request goes to a model [isCloud] says is in the cloud, personal data (email, phone, IBAN,
     * card, national IDs) is replaced by placeholders (`[EMAIL_1]`), and replies and tool calls come back with the real
     * values. A model [isCloud] says is local is never masked; `isLocalBaseUrl` helps decide. Covers the session's
     * provider and each fallback's own; with [metered] set the host wraps its own provider in `MaskingProvider` instead.
     */
    public fun maskPersonalData(isCloud: (model: String) -> Boolean): RuntimeBuilder = apply { maskForCloud = isCloud }
    private var heldBack: List<dev.sophi.core.tools.ToolGroup> = emptyList()

    /** Holds these tool groups back behind tool_search; a keyword in the user's message loads a whole group. */
    public fun holdBack(groups: List<dev.sophi.core.tools.ToolGroup>): RuntimeBuilder = apply { heldBack = groups }
    public var maxTokens: Int = 4096
    public var temperature: Double = 0.7
    public var systemPrompt: String? = null
    /** The prompt that comes first, before [systemPrompt]. Defaults to [DefaultPrompt.BASE]; a host with fewer tools replaces it. */
    public var basePrompt: String = DefaultPrompt.BASE
    public var sessionsDir: Path = Path.of(System.getProperty("user.home"), ".sophi", "sessions")
    /** The most of one tool result the model sees at once; the rest is paged with `result_read`. A small window shrinks it to 20% of the window. */
    public var resultPageChars: Int = dev.sophi.core.tools.DEFAULT_RESULT_PAGE_CHARS
    public var skillsDir: Path = Path.of(System.getProperty("user.home"), ".sophi", "skills")
    /** Plugins installed by `sophi install git:...`; each loads only while its jar matches its pin (see [InstalledPlugins]). */
    public var pluginsDir: Path = InstalledPlugins.DEFAULT_DIR
    public var memoryHome: Path = JanesPalaceConfig.DEFAULT_HOME
    /** The shared server root memory lives on; null = shared only when [memoryHome] is the default (ADR-041 M6),
     *  embedded at any other home. Tests set both to temp directories. */
    public var memorySharedRoot: Path? = null

    private val tools: MutableList<Tool> = mutableListOf()
    private val plugins: MutableList<SophiPlugin> = mutableListOf()
    private var confirmationPolicy: ConfirmationPolicy = ConfirmationPolicy.DENY_ALL
    private var grants: Set<String> = emptySet()
    private var mcpConfigPath: Path? = null
    private var deferToolsOver: Int = DEFAULT_DEFER_TOOLS_OVER
    private var system1Config: Pair<Path, (String) -> Unit>? = null
    private var mcpClientManager: McpClientManager? = null
    private var credentialStore: dev.sophi.core.credentials.CredentialStore? = null
    private val secretMask = dev.sophi.core.credentials.SecretMask()
    private var onMcpSignInNeeded: (String) -> Unit = { System.err.println(dev.sophi.mcp.auth.signInNotice(it)) }
    private var mcpWiring: Triple<dev.sophi.mcp.McpConnector, dev.sophi.mcp.McpConnector, dev.sophi.mcp.auth.McpOAuth?>? = null
    private var providedRegistry: ToolRegistry? = null
    private var loopGuardPolicy: LoopGuardPolicy = LoopGuardPolicy.NEVER_CONTINUE
    private var learningConfig: LearningConfig? = null
    private var autoTitles: ((String, String) -> Unit)? = null

    /** Names untitled sessions after their first turn with one short model call (see SessionTitlePlugin).
     *  [onTitled] is told when a title is set, e.g. to refresh a session list. */
    public fun autoTitleSessions(onTitled: (sessionId: String, title: String) -> Unit = { _, _ -> }): RuntimeBuilder =
        apply { autoTitles = onTitled }
    private var learningEmbeddingProvider: EmbeddingProvider? = null
    private var scheduleDir: Path? = null
    private var planFirstSettings: PlanFirstSettings? = null

    /**
     * Plan-first turns: when a turn wants to change something [mode] covers, the change is recorded instead of made,
     * lookups still run, and the turn ends with a saved plan ([dev.sophi.core.agent.TurnEvent.PlanReady]) that
     * [SophiRuntime.approvePlan] / [SophiRuntime.runPlan] replay exactly. [trustReadOnlyHints]: a tool its MCP server
     * calls read-only runs without asking in these turns.
     */
    public fun planFirst(
        mode: dev.sophi.core.dryrun.PlanFirst = dev.sophi.core.dryrun.PlanFirst.OUTSIDE,
        trustReadOnlyHints: Boolean = true,
        dir: Path = Path.of(System.getProperty("user.home"), ".sophi", "plans"),
    ): RuntimeBuilder = apply { planFirstSettings = PlanFirstSettings(mode, trustReadOnlyHints, dev.sophi.core.dryrun.ChangePlanStore(dir)) }
    private val defaultRunbooksDir: Path = Path.of(System.getProperty("user.home"), ".sophi", "runbooks")
    private var runbooksDir: Path = defaultRunbooksDir

    /** Where runbooks live (`<name>.yaml`, versions in `.versions`). They exist only with [planFirst]: a run ends at a pending plan. */
    @ExperimentalSophiApi
    public fun runbooks(dir: Path = defaultRunbooksDir): RuntimeBuilder = apply { runbooksDir = dir }
    private var contextWindowTokens: Int? = null
    private var memoryConfig: MemoryConfig? = null
    private var agentsDirConfig: AgentsDirConfig? = null
    private var builtinToolsConfig: BuiltinToolsConfig? = null
    /** Where background `bash` jobs write their output (per process, under its pid). */
    public var jobsHome: Path = Path.of(System.getProperty("user.home"), ".sophi", "jobs")
    private var checkpointsConfig: Pair<Path, (String) -> Unit>? = null
    private var auditSink: AuditSink? = null
    private var permissionRules: dev.sophi.core.permissions.PermissionRules? = null
    private var contextConfig: Triple<ContextEngine, ProjectOf, Boolean>? = null
    private var knowledgeConfig: Triple<dev.sophi.context.KnowledgeBase, dev.sophi.context.tools.StoresOf, Boolean>? = null
    private var subagentDelegationEnabled: Boolean = false
    private var subagentWorktrees: Boolean = false
    private var subagentBackgroundPolicy: ConfirmationPolicy = ConfirmationPolicy.DENY_ALL
    private var goalDecompositionPlansDir: Path? = null
    private var goalDecompositionOnProgress: suspend (PlanProgressEvent) -> Unit = {}
    private var skillToolsEnabled: Boolean = false
    private var includeAutoSkills: () -> Boolean = { true }
    private var foreignSkillDirs: List<Path> = emptyList()
    private var configVersionRef: Pair<String, VersionStore>? = null

    public fun tool(t: Tool): RuntimeBuilder = apply { tools.add(t) }
    /**
     * Gives the agent the context index (ADR-041): search_context, read_context, project_map, find_symbol, related (SOPHI_CONTEXT_TOOLS=all|core|none
     * picks all five, search + read only, or none), and
     * a rescan after it edits files. [project] returns the session's bound project id (null = unbound: only global projects are searched, no orientation).
     * With [owned] the runtime closes [engine] on [SophiRuntime.close].
     */
    public fun context(engine: ContextEngine, owned: Boolean = true, project: ProjectOf): RuntimeBuilder =
        apply { contextConfig = Triple(engine, project, owned) }

    /**
     * Gives the agent `search_knowledge` over named knowledge stores (roadmap C2). [stores] returns the stores a
     * session may search (a CLI `--kb`, a companion Mode). With [owned] the runtime closes [kb] on [SophiRuntime.close].
     */
    public fun knowledge(kb: dev.sophi.context.KnowledgeBase, owned: Boolean = true, stores: dev.sophi.context.tools.StoresOf): RuntimeBuilder =
        apply { knowledgeConfig = Triple(kb, stores, owned) }

    public fun plugin(p: SophiPlugin): RuntimeBuilder = apply { plugins.add(p) }
    public fun confirmationPolicy(policy: ConfirmationPolicy): RuntimeBuilder = apply { confirmationPolicy = policy }
    public fun grants(names: Set<String>): RuntimeBuilder = apply { grants = names }
    public fun mcpConfig(path: Path): RuntimeBuilder = apply { mcpConfigPath = path }
    /** Deferral threshold for MCP servers when no mcp.json is given (a loaded mcp.json's own value wins). */
    public fun deferToolsOver(n: Int): RuntimeBuilder = apply { deferToolsOver = n }
    public fun mcpClientManager(manager: McpClientManager): RuntimeBuilder = apply { mcpClientManager = manager }

    /**
     * Secrets for MCP servers: `${secret:name}` in mcp.json resolves from [store] (the OS secret store by default), and
     * remote servers can sign in (see [SophiRuntime.mcpLogin]). Every value is masked out of tool results and errors.
     * Ignored when the host passes its own [mcpClientManager].
     */
    public fun credentials(store: dev.sophi.core.credentials.CredentialStore? = null): RuntimeBuilder = apply {
        credentialStore = store ?: dev.sophi.core.credentials.osCredentialStore(mask = secretMask)
    }

    /** Told when an MCP server needs sign-in (none stored, or refresh refused), at connect or mid-session; once per failure streak. Default: stderr. */
    public fun onMcpSignInNeeded(callback: (server: String) -> Unit): RuntimeBuilder = apply { onMcpSignInNeeded = callback }

    /** Tests only: the connectors and sign-in the built manager uses. */
    internal fun mcpWiring(stdio: dev.sophi.mcp.McpConnector, http: dev.sophi.mcp.McpConnector, oauth: dev.sophi.mcp.auth.McpOAuth?) =
        apply { mcpWiring = Triple(stdio, http, oauth) }

    /**
     * Use [registry] instead of a privately created one. Pass your own when something built
     * *before* the runtime needs the same registry — a confirmation policy that inspects tools,
     * or a tool that dispatches to its siblings. Tools registered after [build] are picked up on
     * the next turn, the same way MCP tools connected at runtime are.
     */
    public fun toolRegistry(registry: ToolRegistry): RuntimeBuilder = apply { providedRegistry = registry }

    private var profile: dev.sophi.core.agent.AgentDefinition? = null

    /**
     * Narrows this runtime to an agent profile ([dev.sophi.core.agent.AgentProfiles]): only its tools (also MCP tools
     * that connect later), its prompt added to [systemPrompt], its deny/ask rules on top of [permissions], plan-first
     * at least as strict as its, only its skills; tasks scheduled from here carry its name. It never widens anything.
     * Its model, provider and permission mode are the host's to apply: the host builds the provider and the
     * confirmation policy ([dev.sophi.core.agent.narrowMode]).
     */
    public fun profile(p: dev.sophi.core.agent.AgentDefinition): RuntimeBuilder = apply { profile = p }

    public fun loopGuard(policy: LoopGuardPolicy): RuntimeBuilder = apply { loopGuardPolicy = policy }
    public fun learning(config: LearningConfig, embeddingProvider: EmbeddingProvider? = null): RuntimeBuilder =
        apply { learningConfig = config; learningEmbeddingProvider = embeddingProvider }
    public fun schedule(dir: Path): RuntimeBuilder = apply { scheduleDir = dir }

    private var reportsConfig: ReportsConfig? = null

    /**
     * Turns on reports: registers `save_report` and `my_day`, lets `session_search` find reports and `read_file` read [dir],
     * and lets scheduled tasks with `saveReport` leave one. [dayEvents] reads the host's calendar for `my_day` (empty by default).
     * `my_day` reads the schedule in [scheduleDir], else the one given to [schedule], else `~/.sophi/schedule`.
     */
    @ExperimentalSophiApi
    public fun reports(
        dir: Path = dev.sophi.core.reports.defaultReportsDir(),
        dayEvents: suspend (fromMs: Long, toMs: Long) -> List<DayEvent> = { _, _ -> emptyList() },
        scheduleDir: Path? = null,
    ): RuntimeBuilder = apply { reportsConfig = ReportsConfig(dir, dayEvents, scheduleDir) }

    private var alertChannelConfigured: (String) -> Boolean = { it == "hub" || it == "desktop" }
    private var defaultAlertVia: List<String> = listOf("hub")

    /** Which alert channels the schedule tool accepts ([configured]) and where a check alerts when it names none ([defaults]). */
    @ExperimentalSophiApi
    public fun alertChannels(configured: (String) -> Boolean, defaults: List<String>): RuntimeBuilder =
        apply { alertChannelConfigured = configured; defaultAlertVia = defaults }

    /** Wraps the provider with the System-1 tier from `[home]/system1.json` (ADR-042); no file, no change. */
    public fun system1(
        home: Path = Path.of(System.getProperty("user.home"), ".sophi"),
        onWarning: (String) -> Unit = { System.err.println(it) }
    ): RuntimeBuilder = apply { system1Config = home to onWarning }

    /**
     * Loads AgentDefinitions from [dir] (created if missing) for this runtime's scheduleEngine()
     * calls to enforce as an allowlist. [onWarning] fires — and definitions stay empty — if any
     * file in [dir] fails to parse; never throws (see AgentDefinitionLoader.loadOrWarn).
     */
    public fun agentsDir(dir: Path, onWarning: (String) -> Unit = { System.err.println(it) }): RuntimeBuilder =
        apply { agentsDirConfig = AgentsDirConfig(dir, onWarning) }

    /** Registers the standard file/shell/search/date tool set — see [buildBuiltinTools] — plus `session_search` over [sessionsDir]. */
    public fun builtinTools(root: Path, braveApiKey: String? = null, sandboxed: Boolean = false): RuntimeBuilder =
        apply { builtinToolsConfig = BuiltinToolsConfig(root, braveApiKey, sandboxed) }

    /**
     * Shadow-git snapshots of the [builtinTools] root before each round that changes files, so
     * [SophiRuntime.fileRestorer] can undo them. Needs [builtinTools]; [build] fails otherwise.
     * Snapshots live under [home], outside the workspace. [onWarning] fires when one can't be taken.
     */
    public fun checkpoints(
        enabled: Boolean = true,
        home: Path = Path.of(System.getProperty("user.home"), ".sophi", "checkpoints"),
        onWarning: (String) -> Unit = { System.err.println(it) }
    ): RuntimeBuilder = apply { checkpointsConfig = if (enabled) home to onWarning else null }

    /**
     * Appends every tool call, approved or denied, to a JSONL file with actor, rule and result
     * (secrets redacted). Scheduled tasks audit to the same sink. [onWarning] fires when a write fails.
     */
    public fun auditLog(
        path: Path = Path.of(System.getProperty("user.home"), ".sophi", "audit.jsonl"),
        onWarning: (String) -> Unit = { System.err.println(it) }
    ): RuntimeBuilder = audit(JsonlAuditSink(path, onWarning))

    /** Sends audit entries to a custom [sink] (retention, export). The last of [auditLog] and this wins. */
    public fun audit(sink: AuditSink): RuntimeBuilder = apply { auditSink = sink }

    /**
     * Loads permission rules from [home] (global) and [projectRoot]/.sophi (project); every loop the runtime builds
     * enforces them. Loads now, so a malformed file throws PermissionRulesException before [build] is reached.
     * The last of this and [permissions] wins.
     */
    public fun permissionRules(
        projectRoot: Path,
        home: Path = Path.of(System.getProperty("user.home"), ".sophi")
    ): RuntimeBuilder = permissions(loadPermissionRules(projectRoot, home))

    /** Enforces already-loaded [rules]. The last of [permissionRules] and this wins. */
    public fun permissions(rules: dev.sophi.core.permissions.PermissionRules): RuntimeBuilder = apply { permissionRules = rules }

    private var guardianConfig: Pair<String?, kotlin.time.Duration>? = null

    /**
     * Before a DESTRUCTIVE call runs without a person approving it (allow rule, grant, auto or god mode), [model]
     * reviews it and may hand it to a person or refuse it; a failed review hands it to a person. Verdicts go to
     * the audit log. Null [model] = the session's model (following a switchModel).
     */
    public fun guardian(model: String? = null, timeout: kotlin.time.Duration = 30.seconds): RuntimeBuilder =
        apply { guardianConfig = model to timeout }

    private var readCheckConfig: Triple<dev.sophi.core.tools.GateMode, String?, kotlin.time.Duration>? = null

    /**
     * Before the model reads outside text (`fetch_url`, `web_search`, MCP results), [model] judges whether it carries
     * instructions aimed at an AI agent. SHADOW records each verdict in the audit log and changes nothing; ENFORCE
     * ("hold") shows the model a stub for anything not clean, until the session's owner calls [SophiRuntime.releaseRead].
     * Without this call it is SHADOW when [guardian] is on, OFF otherwise. Null [model] = the guardian's, else the
     * session's; the guardian and the read check share one model.
     */
    public fun readCheck(mode: dev.sophi.core.tools.GateMode, model: String? = null, timeout: kotlin.time.Duration = 30.seconds): RuntimeBuilder =
        apply { readCheckConfig = Triple(mode, model, timeout) }

    private var userAsker: dev.sophi.core.tools.UserAsker? = null
    private var taskBrief = false
    private var briefAsker: dev.sophi.core.tools.UserAsker? = null

    /**
     * Before a task turn, judges the message (one extra model request, on the turn's model), asks the user what is missing
     * through [askUser]'s asker (at most 3 questions), and puts the brief in the turn. Without [askUser] nobody can be asked:
     * its questions become assumptions the turn states in its reply. Off unless called; a turn can skip it
     * with `streamTurn(brief = false)`. [asker], when given, asks the brief's questions instead of [askUser]'s, and
     * registers no `ask_user` tool (a host whose turns may not ask mid-task, but whose user can answer the brief).
     */
    public fun taskBrief(enabled: Boolean = true, asker: dev.sophi.core.tools.UserAsker? = null): RuntimeBuilder =
        apply { taskBrief = enabled; briefAsker = asker }

    /** The form before the brief-only asker, kept for binary compatibility. */
    @Deprecated("Use the overload with asker", ReplaceWith("taskBrief(enabled)"), level = DeprecationLevel.HIDDEN)
    public fun taskBrief(enabled: Boolean): RuntimeBuilder = taskBrief(enabled, null)

    /**
     * Registers `ask_user`, answered through [asker] (the CLI's terminal, the companion's bubble). Without it the tool
     * isn't registered, so a host nobody can answer from (MCP serve, a non-interactive run) never offers it.
     */
    public fun askUser(asker: dev.sophi.core.tools.UserAsker): RuntimeBuilder = apply { userAsker = asker }

    private var desktop: dev.sophi.core.tools.Desktop? = null

    /**
     * Registers `notify`, `clipboard_read`, `clipboard_write` and `open` for whatever [desktop] can do (by default this
     * machine's own commands). A host nobody sits at (a server, a scheduled daemon) leaves it off.
     */
    public fun desktop(desktop: dev.sophi.core.tools.Desktop = dev.sophi.core.tools.SystemDesktop.detect()): RuntimeBuilder =
        apply { this.desktop = desktop }

    /**
     * Registers a `delegate_to_subagent` tool built from whatever [agentsDir] loaded — a no-op
     * if [agentsDir] was never called or found no definitions, matching [SubagentTool]'s own
     * "definitions is empty" guard. Safe to call without [agentsDir]; just inert.
     * [worktrees]: the model may run a subagent in its own git worktree under `~/.sophi/worktrees`, with the
     * [builtinTools] rooted there (needs [builtinTools]; ignored without it).
     * [backgroundPolicy]: what a background subagent's calls that would ask get, since nobody can answer for it.
     */
    public fun subagentDelegation(worktrees: Boolean = false, backgroundPolicy: ConfirmationPolicy = ConfirmationPolicy.DENY_ALL): RuntimeBuilder =
        apply { subagentDelegationEnabled = true; subagentWorktrees = worktrees; subagentBackgroundPolicy = backgroundPolicy }

    private var codeModeEnabled = false

    /**
     * Registers `code_mode`: the model runs a sandboxed JavaScript snippet whose `tools.<name>(args)` calls go through
     * the same rules, confirmation, hooks, audit and undo as its own calls. Off by default.
     */
    public fun codeMode(): RuntimeBuilder = apply { codeModeEnabled = true }

    /** Registers a `decompose_goal` tool; every plan version is logged under [plansDir] ([PlanLog] creates it if missing). */
    public fun goalDecomposition(
        plansDir: Path,
        onProgress: suspend (PlanProgressEvent) -> Unit = {}
    ): RuntimeBuilder = apply {
        goalDecompositionPlansDir = plansDir
        goalDecompositionOnProgress = onProgress
    }

    /**
     * Registers `skill`, `install_skill` and `write_skill`. `skill` always registers and reloads
     * [skillsDir] plus this project's `.sophi/skills` on every use, so skills learned mid-session
     * (auto-learned ones) are usable at once. [includeAutoSkills] false hides `auto-*` skills.
     * [foreignSkillDirs]: other agents' skill dirs to read too, e.g. `SkillRegistry.foreignDirs(home, cwd)`
     * for Claude Code's and `.agents` skills; read only, and SoPhi's own skill wins a name clash.
     */
    public fun skillTools(
        includeAutoSkills: () -> Boolean = { true },
        foreignSkillDirs: List<Path> = emptyList()
    ): RuntimeBuilder = apply {
        skillToolsEnabled = true
        this.includeAutoSkills = includeAutoSkills
        this.foreignSkillDirs = foreignSkillDirs
    }

    /**
     * Loads the [HarnessConfig] recorded as [id] in [versionStore] and applies whichever of its
     * fields this builder can reach directly: [systemPrompt], [temperature], [maxTokens],
     * and — when [learning] is also active — [LearningConfig.maxRecalledLessons]. The remaining
     * `HarnessConfig` fields (`criticEnabled`, `topKSkills`, `toolDescriptionOverrides`) are read
     * by other integration points, not applied here — see [HarnessConfig]'s own doc comment.
     * An unknown [id] is silently ignored, leaving this builder's own fields in effect; omitting
     * this call entirely preserves today's exact default behavior.
     */
    public fun configVersion(id: String, versionStore: VersionStore): RuntimeBuilder = apply { configVersionRef = id to versionStore }

    /**
     * Total context window of [model], in tokens — required before [build]. Sophi compacts the
     * turn's earlier tool rounds once 80% of this is used. There is deliberately no per-model
     * lookup: you pick the model, so you state its window.
     */
    public fun contextWindowTokens(tokens: Int): RuntimeBuilder = apply { contextWindowTokens = tokens }

    private var supportsImagesFn: ((String) -> Boolean)? = null

    /**
     * Whether [model] can see images, asked for every request with the current model (so [SophiRuntime.switchModel]
     * applies at once). Default: the [modelCatalog]'s vision flag (by id, else a local build's base model); false without a catalog,
     * so a model nobody vouched for only ever gets the text.
     */
    public fun supportsImages(fn: (model: String) -> Boolean): RuntimeBuilder = apply { supportsImagesFn = fn }

    /**
     * Enables Jane's Theory long-term memory (experimental). [embeddingBaseUrl] is probed once at
     * [build] time; on failure [onWarning] fires and memory stays off for this runtime — it never
     * builds half-on (encoding without recall, or the reverse).
     *
     * [embeddingProvider] is a test seam: when set, [build] uses it instead of building an
     * OpenAI-compat embedding provider from [embeddingBaseUrl] — lets tests exercise the
     * probe-success and probe-failure paths without a real embeddings endpoint.
     */
    @ExperimentalSophiApi
    public fun memory(
        embeddingModel: String,
        embeddingBaseUrl: String,
        embeddingApiKey: String? = null,
        embeddingDimensions: Int = 1536,
        onWarning: (String) -> Unit = {},
        embeddingProvider: EmbeddingProvider? = null,
        /** Each turn's recalled memories, before they go into it; see [MemoryPlugin]'s `onRecall`. */
        onRecall: (sessionId: String, memories: List<dev.sophi.memory.MemoryView>) -> Unit = { _, _ -> },
        /** A new memory that looks like a household fact; see [MemoryPlugin]'s `onHouseholdCandidate`. */
        onHouseholdCandidate: (sessionId: String, memory: dev.sophi.memory.MemoryView) -> Unit = { _, _ -> },
        /** A new SENSITIVE/RESTRICTED memory, so the host can offer to forget it; see [MemoryPlugin]'s `onSensitiveStored`. */
        onSensitiveStored: (sessionId: String, memory: dev.sophi.memory.MemoryView) -> Unit = { _, _ -> },
    ): RuntimeBuilder = apply {
        memoryConfig = MemoryConfig(embeddingModel, embeddingBaseUrl, embeddingApiKey, embeddingDimensions, onWarning, embeddingProvider, onRecall, onHouseholdCandidate, onSensitiveStored)
    }

    private var householdMemory: JanesPalace? = null

    /** The household's shared memory, recalled next to this runtime's own. Ignored when [memory] is off; never closed here. */
    @ExperimentalSophiApi
    public fun householdMemory(palace: JanesPalace): RuntimeBuilder = apply { householdMemory = palace }

    public fun build(): SophiRuntime {
        val model = requireNotNull(model) { "model must be set before calling build()" }
        // Innermost of the wrappers, so a judgment System 1 serves locally is never billed or refused.
        val hostMeter = metered
        val vault = dev.sophi.core.privacy.PersonalDataVault()
        fun masked(p: LLMProvider) = maskForCloud?.takeIf { hostMeter == null }?.let { dev.sophi.core.privacy.MaskingProvider(p, it, vault) } ?: p
        val given = masked(requireNotNull(provider) { "provider must be set before calling build()" })
        // A budget nothing is priced against would never trip: say so now, not after the bill.
        if (maxUsd != null && hostMeter == null) {
            check(priced || fallbacks.any { it.price?.priced == true }) { "budget(maxUsd) needs priced = true: a provider that isn't priced costs nothing, so the budget never trips" }
            check(modelCatalog != null) { "budget(maxUsd) needs a modelCatalog to price requests against (ModelCatalog.bundled())" }
        }
        val metered = hostMeter ?: MeteredProvider.wrap(given, model, modelCatalog, priced, catalogProvider)
        maxUsd?.let { metered.meter.maxUsd = it }
        usageLedger?.let { metered.ledger = it }
        if (fallbacks.isNotEmpty()) metered.fallbacks = fallbacks.map { f -> f.copy(provider = f.provider?.let(::masked)) }
        val inner: LLMProvider = if (hostMeter != null) given else metered
        val p = inner.let { s2 -> system1Config?.let { (home, warn) -> system1FromHome(s2, home, warn) } ?: s2 }
        val window = requireNotNull(contextWindowTokens) {
            "contextWindowTokens must be set before calling build() — pass the total context " +
                "window (in tokens) of the model you configured"
        }
        val agentDefinitions = agentsDirConfig?.let { cfg ->
            AgentDefinitionLoader().loadOrWarn(cfg.dir, cfg.onWarning)
        } ?: emptyList()
        val registry = (providedRegistry ?: ToolRegistry()).also { r -> tools.forEach { r.register(it) } }
        profile?.allowedTools?.takeIf { it.isNotEmpty() }?.let { allowed -> registry.restrictTo { dev.sophi.core.agent.toolAllowedBy(allowed, it) } }
        profile?.rules?.takeIf { it.isNotEmpty() }?.let { permissionRules = (permissionRules ?: dev.sophi.core.permissions.PermissionRules.EMPTY).tightened(it) }
        profile?.planFirst?.let { want ->
            val now = planFirstSettings
            if (now == null) planFirst(want) else planFirstSettings = PlanFirstSettings(dev.sophi.core.agent.stricterPlanFirst(now.mode, want), now.trustReadOnlyHints, now.store)
        }
        val harnessConfig: HarnessConfig? = configVersionRef?.let { (id, store) ->
            store.get(id)?.let { v -> Json.decodeFromString<HarnessConfig>(v.content) }
        }
        val reportStore = reportsConfig?.let { dev.sophi.core.reports.ReportStore(it.dir) }
        // set on return: save_report reads the runtime's current model, which /model and RPC switchModel change
        var built: SophiRuntime? = null
        val readRoots = listOfNotNull(reportStore?.dir)
        val schedulesDir = scheduleDir ?: Path.of(System.getProperty("user.home"), ".sophi", "schedule")
        val jobs = builtinToolsConfig?.let { dev.sophi.core.tools.BashJobs(jobsHome) }
        val bashSandbox = builtinToolsConfig?.let { cfg ->
            dev.sophi.core.tools.BashSandbox(cfg.root).apply { if (cfg.sandboxed) set(dev.sophi.core.tools.SandboxMode.NATIVE) }
                .also { s -> buildBuiltinTools(cfg.root, cfg.braveApiKey, sandbox = s, jobs = jobs, readRoots = readRoots).forEach { registry.register(it) } }
        }
        contextConfig?.let { (engine, project, _) ->
            contextTools(engine, project, knob("SOPHI_CONTEXT_TOOLS", "all", "core", "none")).forEach { registry.register(it) }
            plugins.add(ContextPlugin(engine, project))
            val budget = ContextBudget(window)
            plugins.add(OrientationPlugin(engine, project, budget, knob("SOPHI_CONTEXT_ORIENTATION", "both", "instructions", "map", "off"),
                globalInstructions = contextGlobalInstructions))
            plugins.add(HintPlugin(engine, project, budget, HintGate(), knob("SOPHI_CONTEXT_HINT", "gated", "always", "off")))
        }
        knowledgeConfig?.let { (kb, stores, _) -> registry.register(dev.sophi.context.tools.searchKnowledgeTool(kb, stores = stores)) }
        userAsker?.let { registry.register(dev.sophi.core.tools.AskUserTool(it)) }
        if (codeModeEnabled) registry.register(dev.sophi.core.tools.CodeModeTool())
        desktop?.let { d -> dev.sophi.core.tools.desktopTools(d, builtinToolsConfig?.root ?: Path.of("").toAbsolutePath()).forEach { registry.register(it) } }
        if (skillToolsEnabled) {
            val loadSkills = skillRegistryLoader(skillsDir, Path.of(".sophi", "skills"), foreignSkillDirs,
                only = profile?.skills?.takeIf { it.isNotEmpty() }?.toSet(), includeAutoSkills = includeAutoSkills)
            registry.register(SkillTool(loadSkills, topK = harnessConfig?.topKSkills, listInDescription = false))
            plugins.add(SkillListPlugin(loadSkills, topK = harnessConfig?.topKSkills))
            registry.register(InstallSkillTool())
            registry.register(WriteSkillTool())
            // Recall is wired with the skill tools because it is useless without them: the pointer
            // it injects tells the model to call skill(name=...).
            plugins.add(SiteSkillRecallPlugin(loadSkills))
        }
        scheduleDir?.let { dir ->
            registry.register(ScheduleTaskTool(
                TaskStore(dir.resolve("tasks.json")),
                dev.sophi.schedule.store.RunLog(dir.resolve("runs.jsonl")),
                alertChannelConfigured, defaultAlertVia,
                modelPriced = { metered.meter.priced(metered.activeModel) },
                workingDir = builtinToolsConfig?.root ?: Path.of("").toAbsolutePath(),
                profile = profile?.name,
            ))
        }
        val mcp = mcpConfigPath?.let { McpConfigLoader().load(it) }
        val deferOver = mcp?.deferToolsOver ?: deferToolsOver
        val mcpServers = mcp?.servers?.filter { server -> server.enabled } ?: emptyList()
        val oauth = mcpWiring?.third ?: credentialStore?.takeIf { mcpClientManager == null }?.let { store ->
            dev.sophi.mcp.auth.McpOAuth(store, secretMask, dev.sophi.core.credentials.OAuthFlow(openBrowser = {
                error("only SophiRuntime.mcpLogin opens a browser")
            }), onSignInNeeded = onMcpSignInNeeded)
        }
        val manager = mcpClientManager ?: McpClientManager(
            stdioConnector = mcpWiring?.first ?: dev.sophi.mcp.StdioMcpConnector(),
            httpConnector = mcpWiring?.second ?: dev.sophi.mcp.StreamableHttpMcpConnector(auth = oauth),
            credentials = credentialStore, mask = secretMask,
        )
        manager.onToolsChanged = { added, removed ->
            removed.forEach { registry.unregister(it) }
            added.forEach { registry.register(it) }
            registry.registerToolSearchIfDeferred()
        }
        runBlocking { manager.connect(mcpServers, deferOver) }.forEach { registry.register(it) }
        registry.holdBack(heldBack)
        registry.registerToolSearchIfDeferred()
        val sm = FileSessionManager(sessionsDir)
        registry.register(dev.sophi.core.tools.ResultReadTool(dev.sophi.core.tools.ResultStore(sessionsDir, resultPageChars)))
        if (builtinToolsConfig != null) registry.register(dev.sophi.core.tools.SessionSearchTool(sm, secretMask, reportStore))
        val agentConfig = AgentConfig(
            model = model,
            maxTokens = harnessConfig?.maxTokens ?: maxTokens,
            temperature = harnessConfig?.temperature ?: temperature,
            systemPrompt = listOfNotNull(harnessConfig?.systemPrompt ?: systemPrompt, profile?.systemPrompt?.takeIf { it.isNotBlank() })
                .joinToString("\n\n").ifEmpty { null }
        )
        val effectiveLearningConfig = harnessConfig?.let { hc -> learningConfig?.copy(maxRecalledLessons = hc.maxRecalledLessons) } ?: learningConfig
        val compactionMode = when (knob("SOPHI_COMPACTION", "structured", "elide", "generic")) {
            "elide" -> CompactionMode.ELIDE
            "generic" -> CompactionMode.GENERIC
            else -> CompactionMode.STRUCTURED
        }
        val checkpointStore = checkpointsConfig?.let { (home, warn) ->
            val cfg = checkNotNull(builtinToolsConfig) { "checkpoints() needs builtinTools(root)" }
            CheckpointStore(cfg.root, home, onWarning = warn)
        }
        val pluginRegistry = PluginRegistry().also { r -> (plugins + InstalledPlugins.load(pluginsDir)).forEach { r.register(it) } }
        val reads = readCheckConfig?.first ?: if (guardianConfig != null) dev.sophi.core.tools.GateMode.SHADOW else dev.sophi.core.tools.GateMode.OFF
        // The start model's name: the metered provider sends it to the session's active model.
        val guardian = if (guardianConfig == null && reads == dev.sophi.core.tools.GateMode.OFF) null else dev.sophi.core.tools.LlmGuardian(
            p, readCheckConfig?.second ?: guardianConfig?.first ?: model, readCheckConfig?.third ?: guardianConfig?.second ?: 30.seconds,
            builtinToolsConfig?.root ?: Path.of("").toAbsolutePath(), reviewCalls = guardianConfig != null, reads = reads,
        )
        val reportUsage: (dev.sophi.ai.api.TokenUsage, String) -> Unit = usageLogPath?.let { path ->
            { u: dev.sophi.ai.api.TokenUsage, kind: String ->
                val line = """{"ts":${System.currentTimeMillis()},"model":${Json.encodeToString(metered.activeModel)},"kind":"$kind","input":${u.inputTokens},"output":${u.outputTokens},"cacheRead":${u.cacheReadTokens}}"""
                path.parent?.let { java.nio.file.Files.createDirectories(it) }
                java.nio.file.Files.writeString(path, line + "\n", java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)
            }
        } ?: { _, _ -> }
        val loop = AgentLoop(
            p, registry, sm,
            compactor = ContextCompactor(p, Summariser(p, compactionMode, window, dev.sophi.ai.system1.Judgments.COMPACTOR)), compaction = compactionMode,
            confirmationPolicy = confirmationPolicy, grants = grants,
            loopGuard = loopGuardPolicy,
            contextWindowTokens = window,
            onUsage = reportUsage,
            checkpoints = checkpointStore,
            audit = auditSink, permissions = permissionRules,
            supportsImages = {
                val current = metered.activeModel
                supportsImagesFn?.invoke(current)
                    ?: (modelCatalog?.find(current, catalogProvider)?.vision ?: modelCatalog?.base(current)?.vision ?: false)
            },
            hooks = pluginRegistry,
            guardian = guardian,
        )
        SkillInvocationPlugin(SkillInvocationStore(skillsDir.resolve(".invocations.jsonl")))
            .also { pluginRegistry.register(it) }
        autoTitles?.let { onTitled -> pluginRegistry.register(SessionTitlePlugin(p, model, sm, onTitled)) }

        val learningPlugin = effectiveLearningConfig?.let { cfg ->
            LearningPlugin(cfg.copy(sessionModel = agentConfig.model), model = agentConfig.model, provider = p,
                sessionManager = sm, embeddingProvider = learningEmbeddingProvider).also { plugin ->
                pluginRegistry.register(plugin)
            }
        }
        val learningSection = learningPlugin?.let { it.promptSections(effectiveLearningConfig!!.scope) }

        val memoryPlugin = memoryConfig?.let { mc ->
            val embeddingProvider = mc.embeddingProvider
                ?: buildOpenAiCompatEmbeddingProvider(mc.embeddingBaseUrl, mc.embeddingApiKey, mc.embeddingModel, mc.embeddingDimensions)
            val probeResult = runBlocking { probeEmbeddingProvider(embeddingProvider) }
            if (probeResult.isFailure) {
                mc.onWarning(
                    "memory: disabled — embeddings endpoint unreachable at ${mc.embeddingBaseUrl} " +
                        "(${mc.embeddingModel}): ${probeResult.exceptionOrNull()?.message ?: "unknown error"}"
                )
                null
            } else {
                // A memory database that can't open (an older Sophi holding unmigrated data, a schema
                // mismatch, corruption) degrades like a failed embeddings probe instead of crashing build().
                runCatching {
                    JanesPalace(
                        JanesPalaceConfig(
                            home = memoryHome, sessionModel = model,
                            autoPurgeEnabled = JanesPalaceConfig.autoPurgeEnabledFromEnv(),
                            encoderTelemetry = JanesPalaceConfig.encoderTelemetryFromEnv(),
                            sharedRoot = memorySharedRoot ?: JanesPalaceConfig.sharedRootFor(memoryHome)
                        ),
                        p, embeddingProvider, mc.embeddingModel, onWarning = mc.onWarning
                    )
                }.fold(
                    onSuccess = { palace -> MemoryPlugin(palace, onRecall = mc.onRecall, onHouseholdCandidate = mc.onHouseholdCandidate, onSensitiveStored = mc.onSensitiveStored, household = householdMemory).also { pluginRegistry.register(it) } },
                    onFailure = { e ->
                        mc.onWarning("memory: disabled — couldn't open the memory database at $memoryHome (${e.message ?: "unknown error"})")
                        null
                    }
                )
            }
        }
        memoryPlugin?.palace()?.let { palace -> registry.register(ListActionablePatternsTool(palace)) }
        memoryPlugin?.palace()?.let { palace -> registry.register(ListOpenCommitmentsTool(palace)) }
        memoryPlugin?.palace()?.let { palace -> registry.register(ListHabitsTool(palace)) }
        reportsConfig?.let { cfg ->
            val store = checkNotNull(reportStore)
            registry.register(SaveReportTool(store, { built?.config?.model ?: model }))
            registry.register(MyDayTool(cfg.scheduleDir ?: schedulesDir, planFirstSettings?.store ?: dev.sophi.core.dryrun.ChangePlanStore(), store, cfg.dayEvents) {
                memoryPlugin?.palace()?.openCommitments()?.sortedByDescending { it.createdAt }?.map { it.text }.orEmpty()
            })
        }
        memoryPlugin?.palace()?.let { palace -> registry.register(dev.sophi.memory.tools.ExplainMemoryTool(listOfNotNull(palace, householdMemory))) }
        val memorySection = if (memoryPlugin != null) MemoryPromptSection.TEXT else null

        val effectiveConfig = agentConfig.copy(
            systemPrompt = listOfNotNull(
                basePrompt, agentConfig.systemPrompt, learningSection, memorySection, dev.sophi.core.tools.DATA_FENCE_NOTE
            ).joinToString("\n\n")
        )

        val subagents = BackgroundSubagents().takeIf { subagentDelegationEnabled && agentDefinitions.isNotEmpty() }
        if (subagents != null) {
            registry.register(SubagentResultTool(subagents)).register(SubagentCancelTool(subagents))
            registry.register(
                SubagentTool(
                    definitions = agentDefinitions,
                    provider = p,
                    fullRegistry = registry,
                    sessionManager = sm,
                    parentConfig = effectiveConfig,
                    contextWindowTokens = window,
                    confirmationPolicy = confirmationPolicy,
                    currentWindow = { loop.contextWindowTokens },
                    worktrees = builtinToolsConfig?.takeIf { subagentWorktrees }?.let { cfg ->
                        val host = checkNotNull(bashSandbox)
                        dev.sophi.core.agent.SubagentWorktrees(cfg.root) { wt ->
                            // ponytail: no Docker in a worktree yet: its container would mount only the worktree and need closing
                            check(host.mode != dev.sophi.core.tools.SandboxMode.DOCKER) { "the Docker sandbox can't run in a worktree yet" }
                            val sandbox = dev.sophi.core.tools.BashSandbox(wt)
                            sandbox.set(host.mode, host.network)?.let { error(it) }
                            // no background jobs: one could outlive the worktree
                            buildBuiltinTools(wt, cfg.braveApiKey, sandbox = sandbox, jobs = null, readRoots = readRoots)
                        }
                    },
                    background = subagents,
                    backgroundPolicy = subagentBackgroundPolicy,
                )
            )
        }
        goalDecompositionPlansDir?.let { dir ->
            registry.register(
                DecomposeGoalTool(
                    provider = p,
                    fullRegistry = registry,
                    sessionManager = sm,
                    parentConfig = effectiveConfig,
                    contextWindowTokens = window,
                    planLog = PlanLog(dir),
                    confirmationPolicy = confirmationPolicy,
                    onProgress = goalDecompositionOnProgress,
                    currentWindow = { loop.contextWindowTokens },
                )
            )
        }

        val runbookService = planFirstSettings?.let { RunbookService(dev.sophi.core.runbook.RunbookStore(runbooksDir), runbooksDir.resolve(".versions"), it.trustReadOnlyHints, auditSink) }
        planFirstSettings?.takeIf { it.mode != dev.sophi.core.dryrun.PlanFirst.OFF && runbookService != null }?.let { pf ->
            registry.register(SaveRunbookTool(runbookService!!, pf.store))
            registry.register(RunRunbookTool(runbookService) { manager.mask.mask(it) })
        }

        // Applied last, after every other tool registration above, so an override reaches
        // whichever tool ends up registered under that name regardless of registration order.
        harnessConfig?.toolDescriptionOverrides?.forEach { (toolName, overrideDescription) ->
            registry.getOrNull(toolName)?.let { original ->
                registry.register(DescriptionOverrideTool(original, overrideDescription))
            }
        }

        return SophiRuntime(
            loop, sm, pluginRegistry, effectiveConfig, manager, learningPlugin, registry, p, window,
            skillsDir, memoryPlugin, agentDefinitions, schedulesDir, contextConfig?.takeIf { it.third }?.first, compactionMode,
            deferOver, checkpointStore, auditSink, permissionRules, bashSandbox, metered, jobs,
            credentialStore.takeIf { mcpClientManager == null }, oauth, planFirstSettings, subagents, guardian,
            runbookService, reportStore,
            knowledgeConfig?.takeIf { it.third }?.first,
            taskBrief = if (taskBrief) dev.sophi.core.brief.TaskBriefRunner(p, briefAsker ?: userAsker, onUsage = { reportUsage(it, "task-brief") }) else null,
        ).also { built = it }
    }
}

/** Substitutes [description] for [delegate]'s own, without changing the [Tool] SPI itself. */
private class DescriptionOverrideTool(private val delegate: Tool, override val description: String) : Tool by delegate

private class ReportsConfig(val dir: Path, val dayEvents: suspend (Long, Long) -> List<DayEvent>, val scheduleDir: Path?)

private data class AgentsDirConfig(val dir: Path, val onWarning: (String) -> Unit)

private data class BuiltinToolsConfig(val root: Path, val braveApiKey: String?, val sandboxed: Boolean)

private data class MemoryConfig(
    val embeddingModel: String,
    val embeddingBaseUrl: String,
    val embeddingApiKey: String?,
    val embeddingDimensions: Int,
    val onWarning: (String) -> Unit,
    val embeddingProvider: EmbeddingProvider? = null,
    val onRecall: (String, List<dev.sophi.memory.MemoryView>) -> Unit = { _, _ -> },
    val onHouseholdCandidate: (String, dev.sophi.memory.MemoryView) -> Unit = { _, _ -> },
    val onSensitiveStored: (String, dev.sophi.memory.MemoryView) -> Unit = { _, _ -> },
)

/**
 * Called on every use of the skill tool; re-parses only when a skill file was added, removed or
 * changed (or [includeAutoSkills] flipped), and drops `auto-*` skills while it says so.
 * A skill learned in another chat still changes the tool list mid-turn: one prompt-cache miss on
 * a local server, once per learned skill.
 */
internal fun skillRegistryLoader(
    globalDir: Path,
    projectDir: Path,
    foreignDirs: List<Path> = emptyList(),
    /** An agent profile's skills: the only ones loaded; null = every skill. */
    only: Set<String>? = null,
    includeAutoSkills: () -> Boolean
): () -> SkillRegistry {
    val lock = Any()
    var key: Any? = null
    var cached: SkillRegistry? = null
    return {
        val include = includeAutoSkills()
        val now = listOf(skillFiles(globalDir), skillFiles(projectDir), foreignDirs.map(::skillFiles), include)
        synchronized(lock) {
            cached?.takeIf { key == now } ?: SkillRegistry.load(globalDir, projectDir, foreignDirs = foreignDirs)
                .let { r -> if (include) r else r.filter { !isAutoSkillId(it) } }
                .let { r -> if (only == null) r else r.filter { it in only } }
                .also { cached = it; key = now }
        }
    }
}

/** Path, size and modification time of every skill file, two levels deep (flat skills and domain
 *  members). A listing that fails mid-change gets a fresh key, so the next load re-parses. */
private fun skillFiles(dir: Path): Any = runCatching {
    if (!java.nio.file.Files.isDirectory(dir)) emptyList()
    else java.nio.file.Files.walk(dir, 2).use { paths ->
        paths.filter { it.toString().endsWith(".md") && java.nio.file.Files.isRegularFile(it) }.toList()
    }.map { Triple(it.toString(), java.nio.file.Files.size(it), java.nio.file.Files.getLastModifiedTime(it).toInstant()) }
        .sortedBy { it.first }
}.getOrElse { Any() }
