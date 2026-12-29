package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.ai.api.LLMProvider
import dev.sophi.calendar.provider.CalendarProvider
import dev.sophi.calendar.provider.UnsupportedCalendarProvider
import dev.sophi.calendar.tools.buildCalendarProvider
import dev.sophi.calendar.tools.calendarTools
import dev.sophi.artifacts.ArtifactEditsPlugin
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.tools.artifactTools
import dev.sophi.core.tools.SystemDesktop
import dev.sophi.office.officeTools
import dev.sophi.context.ContextEngine
import dev.sophi.core.agent.AgentLoop
import dev.sophi.core.credentials.osCredentialStore
import dev.sophi.core.agent.LoopGuardPolicy
import dev.sophi.core.agent.plan.PlanLog
import dev.sophi.core.session.AgentSession
import dev.sophi.sdk.Sophi
import dev.sophi.sdk.SophiRuntime
import dev.sophi.sdk.loadPermissionRules
import dev.sophi.core.tools.AutoModeConfirmationPolicy
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.LlmRiskClassifier
import dev.sophi.core.tools.RiskClassifier
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.extensions.PluginRegistry
import dev.sophi.hub.HubClient
import dev.sophi.learning.LearningConfig
import dev.sophi.skills.SkillRegistry
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.time.Duration.Companion.seconds

/**
 * Everything `sophi` needs from its command-line flags to build a runtime. A plain value object
 * rather than the Clikt command itself, so the wiring can be built and asserted on in a test
 * without parsing a command line or starting a terminal.
 */
data class CliOptions(
    val model: String,
    val maxTokens: Int,
    val contextWindowTokens: Int,
    val systemPrompt: String?,
    val sessionsDir: String,
    val agentsDir: String,
    val scheduleDir: String,
    val plansDir: String,
    val mcpConfigPath: String,
    /** Where reports are saved and searched. */
    val reportsDir: String = "${System.getProperty("user.home")}/.sophi/reports",
    /** Overridable so tests don't write to the real ~/.sophi/learning. */
    val learningHome: Path = Path.of(System.getProperty("user.home"), ".sophi", "learning"),
    /** Overridable so tests don't open the real ~/.sophi/db. */
    val contextRoot: Path = ContextEngine.defaultRoot(),
    /** Overridable so tests don't write background-job logs to the real ~/.sophi/jobs. */
    val jobsHome: Path = Path.of(System.getProperty("user.home"), ".sophi", "jobs"),
    /** Where each model call is recorded for `sophi usage`; null = nowhere. Null by default so tests never write the real ledger. */
    val usageLedger: Path? = null,
    /** Tests turn this off: no index host (ArcadeDB keeps a JVM shutdown hook per server) and no indexing of the repo they run in. */
    val startContext: Boolean = true,
    /** `--kb`: knowledge stores this session may search with search_knowledge (none = no tool). */
    val kbStores: List<String> = emptyList(),
    val braveApiKey: String? = null,
    val autoMode: Boolean = false,
    val godMode: Boolean = false,
    val memoryEnabled: Boolean = false,
    /** false: no calendar tools and no OS calendar (Calendar.app on macOS), as on an OS without one. */
    val osCalendar: Boolean = true,
    val embeddingModel: String? = null,
    val embeddingBaseUrl: String? = null,
    val embeddingDimensions: Int = 1536,
    val baseUrl: String? = null,
    val apiKey: String? = null,
    val llmTimeoutSeconds: Long = 60,
    val hubPort: Int = 8765,
    val noRemote: Boolean = false,
    val sessionIdToResume: String? = null,
    /** Session budget in USD; null or 0 = none. */
    val maxCostUsd: Double? = null,
    val planFirst: dev.sophi.core.dryrun.PlanFirst = dev.sophi.core.dryrun.PlanFirst.OUTSIDE,
    val trustReadOnlyHints: Boolean = true,
    /** Also read Claude Code's and `.agents` `<name>/SKILL.md` skills (read only). */
    val otherAgentSkills: Boolean = true,
    /** Run Claude Code and Codex command hooks from these places (`--other-agent-hooks`); null = off. */
    val hookDirs: HookDirs? = null,
    /** Review destructive calls nobody approved with [guardianModel] (null = the session's model). */
    val guardian: Boolean = false,
    val guardianModel: String? = null,
    /** Null = the SDK's default: shadow with [guardian], else off. Judged with [guardianModel]. */
    val readCheck: dev.sophi.core.tools.GateMode? = null,
    /** Subagents may get their own git worktree (`delegate_to_subagent` `worktree: true`). */
    val subagentWorktrees: Boolean = false,
    /** Offer `code_mode`: scripts that chain tool calls, each checked like a direct call. */
    val codeMode: Boolean = false,
    /** Before a task, judge it, ask what is missing (only with a terminal) or note assumptions. */
    val taskBrief: Boolean = true,
    /** The most of one tool result the model sees at once; `result_read` pages the rest. */
    val resultPageChars: Int = dev.sophi.core.tools.DEFAULT_RESULT_PAGE_CHARS,
    /** Where a new check alerts when it names no channel (`--alert-channels`). */
    val alertChannels: List<String> = listOf("hub"),
    /** The Telegram chat alerts go to; null = telegram isn't a usable channel. */
    val alertTelegramChat: String? = null,
    /** Open a new artifact in the browser (`--no-open-artifacts` only prints its link). Interactive terminals only. */
    val openArtifacts: Boolean = true,
    /** `--profile`: narrows tools, prompt, rules, plan-first and skills; mode and model are already applied to the fields above. */
    val profile: dev.sophi.core.agent.AgentDefinition? = null,
)

/**
 * The assembled CLI runtime: the agent wiring plus the collaborators `run()` and [SlashHandler]
 * still need directly.
 */
class CliRuntime(
    val runtime: SophiRuntime,
    val registry: ToolRegistry,
    val confirmationPolicy: ConfirmationPolicy,
    val autoModeToggle: ToggleableConfirmationPolicy?,
    val skillRegistry: SkillRegistry,
    val planLog: PlanLog,
    val calendarProvider: CalendarProvider,
    val session: AgentSession,
    val hubClient: HubClient?,
    private val contextEngine: ContextEngine,
    /** The OS secret store probed once at build (null: none), for whatever else in the session reads secrets. */
    val secretStore: dev.sophi.core.credentials.CredentialStore? = null,
) : AutoCloseable {
    /** Stops the context index host (tests; the CLI process exits instead). */
    override fun close() = contextEngine.close()
}

/**
 * Builds the whole agent runtime for an interactive `sophi` session.
 *
 * [onWarning] receives non-fatal setup messages (memory's, and skills left out because they no longer match their pin) so this function does
 * not need to know whether the caller has a raw-mode terminal to print above.
 */
internal suspend fun buildCliRuntime(
    opts: CliOptions,
    provider: LLMProvider,
    terminal: Terminal,
    input: InputSource,
    onWarning: (String) -> Unit = {},
    /** The cost meter already inside [provider] (under System 1); null = the runtime meters [provider] itself. */
    metered: dev.sophi.sdk.MeteredProvider? = null,
    /** Tried in order when the model is unavailable (`--fallback-models`); empty = no fallback. */
    fallbacks: List<dev.sophi.sdk.FallbackModel> = emptyList(),
    /** A real terminal someone sits at: registers ask_user and the desktop tools. Off in piped runs and tests by default. */
    interactive: Boolean = false,
    /** Replaces the terminal prompt as the manual confirmation policy (rpc mode asks its client); god/auto wrap it as usual. */
    manualConfirmation: ConfirmationPolicy? = null,
    /** The pinned status bar the terminal prompts report to; null = none. */
    statusBar: StatusBar? = null,
): CliRuntime {
    // Assigned once the runtime exists (below). The confirmation policy reads them lazily, which
    // is what breaks the cycle: the policy must exist before the runtime that owns the
    // SessionManager, but the session — and the hub client keyed to it — cannot exist before that.
    var session: AgentSession? = null
    var hubClient: HubClient? = null

    val registry = ToolRegistry()
    // Loaded before anything else starts: a malformed rules file throws PermissionRulesException (R5), and the
    // confirmation policy needs the same instance the runtime enforces.
    val permissionRules = loadPermissionRules(Path.of("").toAbsolutePath())
    val manualConfirmationPolicy: ConfirmationPolicy = manualConfirmation ?: RemoteAwareConfirmationPolicy(
        TerminalConfirmationPolicy(terminal, input, permissionRules, statusBar),
        { hubClient },
        { requireNotNull(session) { "confirmation requested before the session was created" }.id }
    )
    val toggleableConfirmationPolicy: ToggleableConfirmationPolicy? = if (opts.godMode) null else {
        val autoModePolicy = AutoModeConfirmationPolicy(
            registry,
            LlmRiskClassifier(
                provider, opts.model, maxTokens = opts.maxTokens,
                timeout = opts.llmTimeoutSeconds.seconds
            ),
            manualConfirmationPolicy
        )
        ToggleableConfirmationPolicy(
            autoModePolicy, manualConfirmationPolicy, autoModeEnabled = opts.autoMode
        )
    }
    val confirmationPolicy: ConfirmationPolicy = toggleableConfirmationPolicy
        ?: AutoModeConfirmationPolicy(registry, RiskClassifier.ALWAYS_LOW_RISK, manualConfirmationPolicy, classifierRule = "allow-all")
    val loopGuardPolicy = TerminalLoopGuardPolicy(terminal, input, statusBar)

    val agentsDir = Path.of(opts.agentsDir)

    val foreignSkillDirs = if (opts.otherAgentSkills)
        SkillRegistry.foreignDirs(Path.of(System.getProperty("user.home")), Path.of("")) else emptyList()
    val skillRegistry = SkillRegistry.load(
        globalDir = Path.of(System.getProperty("user.home"), ".sophi", "skills"),
        projectDir = Path.of(".sophi", "skills"),
        foreignDirs = foreignSkillDirs,
        onWarning = onWarning
    ).also { it.refused.forEach(onWarning) }

    // The builtin file/shell/search/date tools and the schedule tool are both registered by the
    // builder below (builtinTools()/schedule()), into this same registry.
    val calendarProvider = if (opts.osCalendar) buildCalendarProvider() else UnsupportedCalendarProvider
    if (opts.osCalendar) calendarTools(calendarProvider).forEach { registry.register(it) }
    // Cards print where warnings do (above the live region); the viewer server starts with the first artifact.
    val artifactStore = ArtifactStore()
    artifactTools(
        artifactStore,
        CliArtifactListener(artifactStore, interactive && opts.openArtifacts, SystemDesktop.detect(), onWarning),
        registry::names, // read when a flow is saved, so tools registered later (MCP, builtins) count
    ).forEach { registry.register(it) }
    officeTools().forEach { registry.register(it) }

    val mcpConfigPath = Path.of(opts.mcpConfigPath)

    val contextEngine = ContextEngine(opts.contextRoot).let { if (opts.startContext) it.start() else it }
    val cwd = Path.of("").toAbsolutePath()
    // Background: registration needs the store, which opens asynchronously — never delay startup.
    Thread({ if (opts.startContext && contextEngine.awaitReady(5_000)) registerCwd(contextEngine, cwd, onWarning) }, "sophi-context-register")
        .apply { isDaemon = true }.start()

    val kbConfig = opts.kbStores.takeIf { it.isNotEmpty() }?.let { stores ->
        dev.sophi.context.KnowledgeBase(opts.contextRoot, kbReader, kbEmbedder(listOf(opts.embeddingBaseUrl, opts.baseUrl))).let { if (opts.startContext) it.start() else it }.also { kb ->
            Thread({
                if (opts.startContext && kb.awaitReady(5_000)) {
                    val known = kb.sources()?.map { it.store }?.toSet() ?: return@Thread
                    stores.filter { it !in known }.forEach { onWarning("kb: no knowledge store named $it — add files with: sophi kb add $it <file|folder>") }
                }
            }, "sophi-kb-check").apply { isDaemon = true }.start()
        } to stores
    }

    val secretStore = osCredentialStore() // probed once, shared by the alert check, the MCP secrets and the chat alerts
    val runtime = try { Sophi.runtime {
        this.provider = provider
        this.metered = metered
        fallback(*fallbacks.toTypedArray())
        jobsHome = opts.jobsHome
        model = opts.model
        maxTokens = opts.maxTokens
        contextWindowTokens(opts.contextWindowTokens)
        opts.maxCostUsd?.takeIf { it > 0 }?.let { budget(it) }
        sessionsDir = Path.of(opts.sessionsDir)
        resultPageChars = opts.resultPageChars
        // The learning and memory prompt sections are both appended by the builder; only the
        // caller's own system prompt goes here.
        systemPrompt = opts.systemPrompt
        toolRegistry(registry)
        // Your edits in this chat's artifacts reach SoPhi at the start of its next turn.
        plugin(ArtifactEditsPlugin(artifactStore))
        builtinTools(root = Path.of("").toAbsolutePath(), braveApiKey = opts.braveApiKey)
        checkpoints(onWarning = onWarning)
        auditLog(onWarning = onWarning)
        opts.usageLedger?.let { usageLedger(dev.sophi.sdk.UsageLedger(it, onWarning)) }
        permissions(permissionRules)
        context(contextEngine) { _ -> contextEngine.projectContaining(cwd)?.id }
        kbConfig?.let { (kb, stores) -> knowledge(kb) { _ -> stores } }
        agentsDir(agentsDir, onWarning)
        // nobody can answer for a background subagent: only --god-mode lets its calls through
        subagentDelegation(worktrees = opts.subagentWorktrees, backgroundPolicy = if (opts.godMode) confirmationPolicy else ConfirmationPolicy.DENY_ALL)
        if (opts.codeMode) codeMode()
        taskBrief(opts.taskBrief)
        goalDecomposition(Path.of(opts.plansDir))
        skillTools(foreignSkillDirs = foreignSkillDirs)
        loopGuard(loopGuardPolicy)
        if (interactive) { askUser(TerminalUserAsker(terminal, input, statusBar)); desktop() }
        confirmationPolicy(confirmationPolicy)
        learning(LearningConfig(home = opts.learningHome, sessionModel = opts.model))
        schedule(Path.of(opts.scheduleDir))
        reports(reportsDirOf(opts.reportsDir).also { d -> reportsDirWarning(d)?.let(onWarning) }, { from, to -> calendarDayEvents(calendarProvider, from, to) })
        // ponytail: SophiRuntime has no public secret mask to join; the secret is only checked for presence here, never shown.
        alertChannels(alertChannelConfigured(listOfNotNull(opts.alertTelegramChat?.let { "alert-telegram-chat" to it }).toMap(), secretStore), opts.alertChannels)
        // mcpConfig throws on a missing file; sophi-web guards identically today.
        // ${secret:name} in mcp.json from the OS secret store; remote servers sign in with `sophi mcp login` or /mcp login.
        secretStore?.let { credentials(it) }
        onMcpSignInNeeded { server -> onWarning(dev.sophi.mcp.auth.signInNotice(server)) }
        if (mcpConfigPath.exists()) mcpConfig(mcpConfigPath)
        planFirst(opts.planFirst, opts.trustReadOnlyHints)
        opts.hookDirs?.let { dirs ->
            val loaded = loadForeignHooks(dirs)
            loaded.notice?.let(onWarning)
            if (loaded.hooks.isNotEmpty()) plugin(dev.sophi.extensions.hooks.ForeignHooksPlugin(loaded.hooks, dirs.cwd, onWarning))
        }
        opts.profile?.let { profile(it) }
        if (opts.guardian) guardian(opts.guardianModel, opts.llmTimeoutSeconds.seconds)
        opts.readCheck?.let { readCheck(it, opts.guardianModel, opts.llmTimeoutSeconds.seconds) }
        // Memory (Jane's Theory, experimental): resolve --memory's dependent flags here, but
        // delegate building/probing the embedding provider and JanesPalace to the shared
        // RuntimeBuilder.memory(), which sophi-companion also calls.
        if (opts.memoryEnabled) {
            val embBase = opts.embeddingBaseUrl ?: opts.baseUrl
            val embModel = opts.embeddingModel
            if (embBase == null || embModel == null) {
                onWarning(
                    "memory: disabled — --memory needs --embedding-model and --embedding-base-url (or --base-url), " +
                        "or a multilingual-e5-large-instruct or nomic-embed model loaded on the local server"
                )
            } else {
                memory(embModel, embBase, opts.apiKey, opts.embeddingDimensions, onWarning)
            }
        }
    } } catch (e: Throwable) { contextEngine.close(); kbConfig?.first?.close(); throw e }
    val currentSession = (opts.sessionIdToResume?.let { runtime.sessionManager.load(it) }
        ?: runtime.sessionManager.create()).also { session = it }
    runtime.sessionStarted(currentSession.id)
    hubClient = if (opts.noRemote) null else HubClient(opts.hubPort, currentSession.id)
    runCatching {
        runtime.sessionManager.saveConfigSnapshot(
            currentSession.id, opts.model, runtime.config.systemPrompt
        )
    }

    val planLog = PlanLog(Path.of(opts.plansDir))

    return CliRuntime(
        runtime = runtime,
        registry = registry,
        confirmationPolicy = confirmationPolicy,
        autoModeToggle = toggleableConfirmationPolicy,
        skillRegistry = skillRegistry,
        planLog = planLog,
        calendarProvider = calendarProvider,
        session = currentSession,
        hubClient = hubClient,
        contextEngine = contextEngine,
        secretStore = secretStore,
    )
}
