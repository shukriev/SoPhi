package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.ai.providers.LocalServerKind
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Asks
import dev.sophi.calendar.tools.CreateCalendarEventTool
import dev.sophi.calendar.tools.DeleteCalendarEventTool
import dev.sophi.calendar.tools.GetCalendarEventTool
import dev.sophi.calendar.tools.ListCalendarEventsTool
import dev.sophi.calendar.tools.ListCalendarsTool
import dev.sophi.calendar.tools.UpdateCalendarEventTool
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.AgentDefinitionLoader
import dev.sophi.core.agent.SubagentTool
import dev.sophi.core.agent.statusLine
import dev.sophi.core.dryrun.PLAN_TOOL_SERVER_SEPARATOR
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.AutoModeConfirmationPolicy
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.DEFAULT_DOCKER_IMAGE
import dev.sophi.core.tools.LlmRiskClassifier
import dev.sophi.core.tools.RiskClassifier
import dev.sophi.core.tools.SandboxMode
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.extensions.HookContext
import dev.sophi.extensions.HookPoint
import dev.sophi.extensions.PluginRegistry
import dev.sophi.hub.HubClient
import dev.sophi.hub.HubCommand
import dev.sophi.hub.HubEvent
import dev.sophi.hub.toHubEvent
import dev.sophi.learning.LearningConfig
import dev.sophi.learning.LearningPlugin
import dev.sophi.mcp.McpClientManager
import dev.sophi.mcp.config.McpConfigLoader
import dev.sophi.memory.BrowseFilter
import dev.sophi.memory.jane.JanesPalace
import dev.sophi.schedule.store.TaskStore
import dev.sophi.schedule.tools.ScheduleTaskTool
import dev.sophi.skills.SkillRegistry
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

internal data class EmbeddingChoice(val model: String?, val baseUrl: String?, val dimensions: Int)

/**
 * The embeddings --memory uses: the flags as given, or, when neither --embedding-model nor
 * --embedding-base-url was passed, the embedding model the local server already has: multilingual-e5-large-instruct
 * (1024 dims) when loaded, else nomic-embed (768 dims).
 */
/** --embedding-dimensions when not given: what the named embedding model returns, 1536 (OpenAI's) when unknown. */
internal fun defaultEmbeddingDimensions(model: String?): Int = when {
    model == null -> 1536
    model.contains("multilingual-e5-large-instruct", ignoreCase = true) -> 1024
    model.contains("nomic-embed", ignoreCase = true) -> 768
    else -> 1536
}

internal fun chooseEmbedding(
    memoryEnabled: Boolean, model: String?, baseUrl: String?, dimensions: Int?, resolved: ResolvedProvider
): EmbeddingChoice =
    if (memoryEnabled && model == null && baseUrl == null && resolved.embeddingModel != null)
        EmbeddingChoice(resolved.embeddingModel, resolved.baseUrl,
            dimensions ?: defaultEmbeddingDimensions(resolved.embeddingModel))
    else EmbeddingChoice(model, baseUrl, dimensions ?: defaultEmbeddingDimensions(model))

/** The release version stamped into the jar manifest; "dev" when run from classes. */
internal fun sophiVersion(): String = SophiCli::class.java.`package`?.implementationVersion ?: "dev"

class SophiCli(
    private val settingsFile: Path = DEFAULT_SETTINGS_FILE,
    /** Sent as the first turn of an interactive chat (`sophi artifacts build`). */
    private val firstMessage: String? = null,
    /** `~/.sophi/setups.json` unless a test points elsewhere. */
    private val setupsFile: Path = dev.sophi.sdk.DEFAULT_SETUPS_FILE,
) : CliktCommand(name = "sophi", help = "SoPhi — your AI agent, on your machine", invokeWithoutSubcommand = true) {
    private val settings = CliSettingsStore(settingsFile) { System.err.println(TextColors.yellow(it)) }
    init { readSettingsFrom(settings); versionOption(sophiVersion()) }

    private val sessionId: String? by option(
        "--session", "-s",
        help = "Session ID to resume (omit to start a new session)"
    )
    private val providerOptions by ProviderOptions()
    private val setupName: String? by option(
        "--setup",
        help = "Saved model setup to start with (sophi setup list); default: the `setup` setting"
    )
    private val maxTokens: Int by option(
        "--max-tokens",
        help = "Max completion tokens per turn. Raise this for local reasoning models — hidden " +
            "chain-of-thought counts against this budget, so a low value can exhaust it before " +
            "the model ever emits an answer or tool call (finish_reason=length, no visible output)."
    ).int().default(dev.sophi.core.agent.DEFAULT_MAX_TOKENS)
    private val sessionsDirStr: String by option(
        "--sessions-dir",
        help = "Directory for session JSONL files"
    ).default("${System.getProperty("user.home")}/.sophi/sessions")
    private val agentsDirStr: String by option(
        "--agents-dir",
        help = "Directory of subagent definition Markdown files"
    ).default("${System.getProperty("user.home")}/.sophi/agents")
    private val scheduleDirStr: String by option(
        "--schedule-dir",
        help = "Directory for scheduled/goal task definitions and run history"
    ).default("${System.getProperty("user.home")}/.sophi/schedule")
    private val reportsDirStr: String by option(
        "--reports-dir",
        help = "Where reports are saved and searched"
    ).default("${System.getProperty("user.home")}/.sophi/reports")
    @Suppress("unused") // a start flag only so it is a setting: scheduled runs read it from settings.json
    private val scheduleWorkdirStr: String? by option(
        "--schedule-workdir",
        help = "Where scheduled model runs (sophi schedule run-due) act and take undo checkpoints. " +
            "Default ~/.sophi/schedule/work; sophi schedule daemon keeps its own directory when unset."
    )
    private val alertChannels: String by option(
        "--alert-channels",
        help = "Comma-separated channels a new check alerts through when it names none: hub, desktop, discord, telegram (default hub)."
    ).default("hub")
    @Suppress("unused") // a start flag only so it is a setting: the scheduler reads the saved value, so the chat does too
    private val alertTelegramChat: String? by option(
        "--alert-telegram-chat",
        help = "Telegram chat id alerts go to; the bot token is the alert-telegram-token secret (sophi secret set) or SOPHI_ALERT_TELEGRAM_TOKEN."
    )
    private val plansDirStr: String by option(
        "--plans-dir",
        help = "Directory for /plan and decompose_goal plan history (one JSONL file per plan id)"
    ).default("${System.getProperty("user.home")}/.sophi/plans")
    private val systemPrompt: String? by option(
        "--system",
        help = "System prompt injected into every turn"
    )
    private val braveApiKeyOption: String? by option(
        "--brave-api-key",
        help = "Brave Search API key for the web_search tool (falls back to BRAVE_SEARCH_API_KEY; omit to disable web_search)"
    )
    private val mcpConfigPathStr: String by option(
        "--mcp-config",
        help = "Path to an MCP server config file (default: .sophi/mcp.json in the working directory)"
    ).default(".sophi/mcp.json")
    private val memoryEnabled: Boolean by option(
        "--memory",
        help = "Enable Jane's Theory long-term memory (experimental). Requires --embedding-model " +
            "and an OpenAI-compatible embeddings endpoint (Ollama works: nomic-embed-text)."
    ).flag("--no-memory", default = false)
    private val osCalendar: Boolean by option(
        "--os-calendar",
        help = "Give the agent this machine's calendar (Calendar.app on macOS). --no-os-calendar leaves the calendar " +
            "tools out, for runs that must not touch the user's own calendar, such as evals."
    ).flag("--no-os-calendar", default = true)
    private val embeddingModel: String? by option(
        "--embedding-model",
        help = "Embedding model name for --memory, e.g. nomic-embed-text (Ollama) or text-embedding-3-small"
    )
    private val embeddingBaseUrl: String? by option(
        "--embedding-base-url",
        help = "Embeddings endpoint base URL (defaults to --base-url; e.g. http://localhost:11434/v1)"
    )
    private val embeddingDimensions: Int? by option(
        "--embedding-dimensions",
        help = "Embedding vector dimensions (768 for nomic-embed-text, 1536 for text-embedding-3-small; " +
            "default: 1024 for multilingual-e5-large-instruct, 768 for nomic-embed, else 1536)"
    ).int()
    private val tokenViewKey: String by option(
        "--token-view-key",
        help = "Keyboard shortcut to toggle token visibility during streaming (default: Ctrl+T; a printable key can no longer be typed into a steer)"
    ).default(DEFAULT_TOKEN_VIEW_KEY.toString())
    private val autoExitTokenView: Boolean by option(
        "--auto-exit-token-view",
        help = "Automatically exit token view when LLM finishes (default: true)"
    ).flag("--no-auto-exit-token-view", default = true)
    private val octopus: Boolean by option(
        "--octopus",
        help = "Show SoPhi's octopus beside the banner and while it works (default on)"
    ).flag("--no-octopus", default = true)
    private val updateCheck: Boolean by option(
        "--update-check",
        help = "Say when a newer SoPhi release is out (checks GitHub at most once a day; default on)"
    ).flag("--no-update-check", default = true)
    private val autoMode: Boolean by option(
        "--auto",
        help = "Start with auto mode enabled: low-risk tool calls (per rule + LLM classifier) run " +
            "without a confirmation prompt. Toggle anytime with /auto."
    ).flag("--no-auto", default = false)
    private val statusBar: Boolean by option(
        "--status-bar",
        help = "Pin a status line to the last row: what SoPhi is doing, the permission mode and the context used (default on; --no-status-bar hides it). Change it mid-session with /settings."
    ).flag("--no-status-bar", default = true)
    private val godMode: Boolean by option(
        "--god-mode",
        help = "Skip the LLM classifier entirely: trust only each tool's own rule checks. Prompts " +
            "only for calls a rule explicitly flags HIGH_RISK; everything else (including anything " +
            "a rule has no opinion on) runs unattended for the whole session. Fixed once set — no " +
            "/auto toggle while in this mode. Overrides --auto if both are passed."
    ).flag("--no-god-mode", default = false)
    private val guardian: Boolean by option(
        "--guardian",
        help = "Before a destructive call runs without your approval (allow rule, auto or god mode), the model " +
            "reviews it and may ask you or refuse it; every verdict goes to the audit log (default off)."
    ).flag("--no-guardian", default = false)
    private val guardianModel: String? by option(
        "--guardian-model",
        help = "Model the guardian reviews with (default: the session's model)."
    )
    private val readCheck: String? by option(
        "--read-check",
        help = "Judge web pages, search results and MCP replies for instructions aimed at the agent before it reads " +
            "them: off, shadow (record the verdict in the audit log, change nothing) or hold (keep a flagged one from " +
            "the model until you /release it). Judged with the guardian's model. Default: shadow with --guardian, else off."
    ).choice("off", "shadow", "hold")
    private val goalEscalationModel: String? by option(
        "--goal-escalation-model",
        help = "Stronger model /goal escalates a plan step to when its confidence is below " +
            "threshold. Omit to disable escalation (a low-confidence step just fails and " +
            "replans instead)."
    )
    private val hubPort: Int by option(
        "--hub-port",
        help = "Port a running sophi-companion's hub listens on. This session registers with " +
            "it automatically if reachable; unreachable is silent, not an error."
    ).int().default(8765)
    private val planFirstMode: String by option(
        "--plan-first",
        help = "When a task wants to change something, record it into a plan you approve first instead of doing it: " +
            "outside (default: changes in other systems, via MCP), every (any change, local too) or off."
    ).choice("outside", "every", "off").default("outside")
    private val trustReadOnlyHints: Boolean by option(
        "--trust-read-only-hints",
        help = "In plan-first tasks, run a lookup without asking when its MCP server marks it read-only (default on)."
    ).flag("--no-trust-read-only-hints", default = true)
    private val otherAgentSkills: Boolean by option(
        "--other-agent-skills",
        help = "Also offer skills written for other agents (<name>/SKILL.md in ~/.claude/skills, ~/.agents/skills " +
            "and this project's .claude/skills and .agents/skills), read only; a SoPhi skill with the same name wins (default on)."
    ).flag("--no-other-agent-skills", default = true)
    private val otherAgentHooks: Boolean by option(
        "--other-agent-hooks",
        help = "Also run this project's command hooks written for Claude Code (.claude/settings*.json) and Codex " +
            "(.codex/hooks.json), once trusted (sophi hooks trust); your own ~/.claude and ~/.codex hooks need --other-agent-user-hooks. " +
            "sophi hooks list shows what loads (default on)."
    ).flag("--no-other-agent-hooks", default = true)
    private val otherAgentUserHooks: Boolean by option(
        "--other-agent-user-hooks",
        help = "Also run your own Claude Code and Codex hooks (~/.claude/settings.json, ~/.codex/hooks.json) in SoPhi; " +
            "needs --other-agent-hooks (default off)."
    ).flag("--no-other-agent-user-hooks", default = false)
    private val subagentWorktrees: Boolean by option(
        "--subagent-worktrees",
        help = "Let the model run a subagent in its own git worktree off HEAD; its changes come back as a branch to review " +
            "and merge, and your working tree is never touched (default off)."
    ).flag("--no-subagent-worktrees", default = false)
    private val codeMode: Boolean by option(
        "--code-mode",
        help = "Offer code_mode: the model may run a sandboxed JavaScript snippet that chains tool calls in one step; " +
            "every call it makes is checked, confirmed and audited like a direct one (default off)."
    ).flag("--no-code-mode", default = false)
    private val taskBrief: Boolean by option(
        "--task-brief",
        help = "Before a task, SoPhi judges what it still needs: it asks you (in a terminal) or notes its assumptions (default on)."
    ).flag("--no-task-brief", default = true)
    private val resultPageChars: Int by option(
        "--result-page-chars",
        help = "The most of one tool result the model sees at once (default 8000, at most 20% of the context window); " +
            "the model reads the rest with result_read."
    ).int().default(dev.sophi.core.tools.DEFAULT_RESULT_PAGE_CHARS)
    private val sandboxMode: String by option(
        "--sandbox",
        help = "Where bash runs: off (default), native (this computer's own sandbox: seatbelt on macOS, " +
            "bubblewrap on Linux, a low-integrity token on Windows; writes only to the workspace, temp and tool caches), " +
            "seatbelt (the macOS one by name) or docker (a locked-down container sharing only the workspace). Change it " +
            "mid-session with /settings."
    ).choice("off", "native", "seatbelt", "docker").default("off")
    private val network: Boolean by option(
        "--network",
        help = "Let sandboxed bash use the network (default on; --no-network blocks it). No effect with --sandbox off."
    ).flag("--no-network", default = true)
    private val dockerImage: String by option(
        "--docker-image",
        help = "Image for --sandbox docker (default $DEFAULT_DOCKER_IMAGE: Debian with git, curl and ssh)."
    ).default(DEFAULT_DOCKER_IMAGE)
    private val noRemote: Boolean by option(
        "--no-remote",
        help = "Do not register this session with a running companion's hub — stays fully " +
            "local, same as every sophi-cli release before this flag existed."
    ).flag("--remote", default = false)
    private val openArtifacts: Boolean by option(
        "--open-artifacts",
        help = "Open a diagram, deck or page SoPhi makes in your browser (default on; --no-open-artifacts only prints its link)."
    ).flag("--no-open-artifacts", default = true)
    private val catalogRefresh: Boolean by option(
        "--catalog-refresh",
        help = "Refresh the model catalog (windows, prices, capabilities) from models.dev in the background, " +
            "at most once a day (default on; --no-catalog-refresh never goes online for it)."
    ).flag("--no-catalog-refresh", default = true)
    private val maxCostUsd: Double? by option(
        "--max-cost-usd",
        help = "Stop the session once its model requests have cost this many US dollars (cloud providers; 0 = no budget). " +
            "Change it mid-session with /settings max-cost-usd."
    ).double()
    private val fallbackModels: String by option(
        "--fallback-models",
        help = "Models to switch to, in order, for the rest of a turn when the model is unavailable (server down, model not " +
            "loaded): `name` on the same server, `name@http://host:port/v1` on another local server, `name@claude` for " +
            "Anthropic's API (billed). Comma-separated; none by default."
    ).default("")

    private val kbStores: List<String> by option(
        "--kb",
        help = "Search this knowledge store in the chat (search_knowledge cites file and page); repeatable. Add files with `sophi kb add`."
    ).multiple()
    private val profileName: String? by option(
        "--profile",
        help = "Start with an agent profile (sophi profile list): its model, prompt, tools, skills and rules. " +
            "It can only narrow what your own settings allow, never widen it."
    )
    /** Loaded in run(); read by the mode and plan-first below. */
    private var profile: dev.sophi.core.agent.AgentDefinition? = null
    private val permissionMode get() = dev.sophi.core.agent.narrowMode(userMode(autoMode, godMode), profile?.permissionMode)
    private val effectiveGod get() = permissionMode == dev.sophi.core.agent.PermissionMode.GOD
    private val effectiveAuto get() = autoMode && permissionMode >= dev.sophi.core.agent.PermissionMode.AUTO
    private val effectivePlanFirst get() = dev.sophi.core.agent.stricterPlanFirst(
        dev.sophi.core.dryrun.PlanFirst.valueOf(planFirstMode.uppercase()), profile?.planFirst)

    private val mode: String by option(
        "--mode",
        help = "interactive (default); rpc: JSON lines on stdin/stdout for programs (scripts, the eval playbook); " +
            "acp: the Agent Client Protocol on stdin/stdout, for editors such as Zed; see docs"
    ).choice("interactive", "rpc", "acp").default("interactive")

    private var resumeId: String? = null
    private var resumeSessionsDir: String? = null

    private fun cliOptions(model: String, contextWindowTokens: Int, embedding: EmbeddingChoice, resolved: ResolvedProvider) =
        CliOptions(
            model = model,
            maxTokens = maxTokens,
            contextWindowTokens = contextWindowTokens,
            systemPrompt = systemPrompt,
            sessionsDir = resumeSessionsDir ?: sessionsDirStr,
            agentsDir = agentsDirStr,
            scheduleDir = scheduleDirStr,
            reportsDir = reportsDirStr,
            plansDir = plansDirStr,
            mcpConfigPath = mcpConfigPathStr,
            alertChannels = alertDefaults(alertChannels),
            // The saved value, not this run's flag: run-due reads settings.json, so a chat-only id would accept telegram and never send there.
            alertTelegramChat = settings.saved()["alert-telegram-chat"]?.trim()?.takeIf { it.isNotEmpty() },
            usageLedger = dev.sophi.sdk.UsageLedger().path,
            planFirst = effectivePlanFirst,
            trustReadOnlyHints = trustReadOnlyHints,
            otherAgentSkills = otherAgentSkills,
            hookDirs = if (otherAgentHooks) HookDirs.default(otherAgentUserHooks) else null,
            subagentWorktrees = subagentWorktrees,
            codeMode = codeMode,
            taskBrief = taskBrief,
            resultPageChars = resultPageChars,
            braveApiKey = braveApiKeyOption,
            autoMode = effectiveAuto,
            godMode = effectiveGod,
            memoryEnabled = memoryEnabled,
            osCalendar = osCalendar,
            embeddingModel = embedding.model,
            embeddingBaseUrl = embedding.baseUrl,
            embeddingDimensions = embedding.dimensions,
            baseUrl = resolved.baseUrl,
            apiKey = providerOptions.apiKey,
            llmTimeoutSeconds = providerOptions.timeoutSeconds,
            hubPort = hubPort,
            noRemote = noRemote,
            openArtifacts = openArtifacts,
            sessionIdToResume = resumeId ?: sessionId,
            maxCostUsd = maxCostUsd,
            guardian = guardian,
            guardianModel = guardianModel?.takeIf { it.isNotBlank() },
            kbStores = kbStores,
            readCheck = readCheck?.let { if (it == "hold") dev.sophi.core.tools.GateMode.ENFORCE else dev.sophi.core.tools.GateMode.valueOf(it.uppercase()) },
            profile = profile,
        )

    override fun run() {
        val serve = currentContext.invokedSubcommand as? ServeCommand
        if (currentContext.invokedSubcommand != null && serve == null) return
        if (serve != null && !serve.openai) return System.err.println("Say what to serve: sophi serve --openai")
        startInteractive(null, null, serve)
    }

    /** Starts a session: a new one, --session's, or [resume] (`sophi resume <id>`), whose first turn is its resume message; or [serve]s. */
    internal fun startInteractive(resume: String?, sessionsDir: String?, serve: ServeCommand? = null) = runBlocking {
        resumeId = resume
        resumeSessionsDir = sessionsDir
        // In rpc and acp mode stdout is the protocol, so everything that prints (here and in the runtime) goes to stderr.
        // UTF-8 whatever the locale: the protocol is JSON, and tokens are often not ASCII.
        val protocolOut = java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, Charsets.UTF_8)
        if (mode != "interactive") System.setOut(System.err)
        val catalog = loadModelCatalog()
        // Off the critical path: this run uses what was loaded above; a fresh file applies from the next start.
        if (catalogRefresh) kotlin.concurrent.thread(isDaemon = true, name = "sophi-catalog-refresh") {
            dev.sophi.sdk.ModelCatalog.refreshIfStale(DEFAULT_MODELS_CACHE)
        }
        profile = profileName?.let { name ->
            val found = try { dev.sophi.core.agent.AgentProfiles().find(name) } catch (e: Exception) {
                throw com.github.ajalt.clikt.core.UsageError("profile $name can't be read: ${e.message}")
            }
            found ?: throw com.github.ajalt.clikt.core.UsageError("No profile named $name — see sophi profile list")
        }
        profileNotes(profile, userMode(autoMode, godMode)).forEach { System.err.println(it) }
        val argv = currentContext.originalArgv
        val flagged = listOf("provider", "model", "base-url").filter { origin(it, argv, settings) == "flag" }.toSet() +
            setOfNotNull("model".takeIf { "-m" in argv })
        val setup = setupName?.trim()?.takeIf { it.isNotEmpty() }
        val legacySaved = settings.saved().keys intersect setOf("provider", "base-url", "model")
        // Only a chosen setup opens the secret store, so a start without one never probes it.
        fun pickFor(setup: String?) = pickProvider(
            setup,
            dev.sophi.sdk.ModelSetups(
                setupsFile,
                credentials = setup?.let { dev.sophi.core.credentials.osCredentialStore(dev.sophi.sdk.MODEL_SETUPS_SERVICE) },
                onWarning = { System.err.println(it) },
            ),
            providerOptions.type, providerOptions.baseUrl, providerOptions.model,
            // With a setup only a real --api-key beats its stored token; SOPHI_API_KEY comes after it.
            if (setup != null && origin("api-key", argv, settings) != "flag") null else providerOptions.apiKey,
            flagged, legacySaved,
            warn = { System.err.println(it) },
            profile = profile,
        )
        fun resolve(p: ProviderPick) = resolveProvider(p.type, p.baseUrl, p.model, providerOptions.contextWindowTokens, catalog)
        var pick = pickFor(setup)
        // A var: `/models` can move the session to another setup's server, and later `/model <id>` must use that one.
        var resolved = try { resolve(pick) } catch (e: com.github.ajalt.clikt.core.UsageError) {
            // Only when nothing at all is configured, at a terminal: a configured setup that fails stays an error.
            val wizard = if (wizardAllowed(mode, serve != null, nothingConfigured(setup, flagged, legacySaved, profile), consoleIsTerminal(System.console())))
                terminalSetupWizard(setupsFile, settings) else null
            val made = wizard?.run() ?: throw withSetupHint(e, pick.setup)
            pick = pickFor(made.name)
            resolve(pick)
        }.also { r -> r.warnings.forEach { System.err.println(it) } }
        val apiKey = pick.apiKey
        if (resolved.info?.tools == false) System.err.println(
            "${resolved.model}: the model catalog says it has no tool calling, so SoPhi's tools may not work with it"
        )
        val model = resolved.model
        val contextWindowTokens = resolved.contextWindowTokens
        // One metered provider for everything this session asks a model: chat, /goal, /plan, /compact, the
        // auto-mode classifier. So all of it counts toward --max-cost-usd and follows /model. The meter sits
        // under System 1, so a judgment the local student answers is never billed or refused.
        var metered: dev.sophi.sdk.MeteredProvider? = null
        val provider = buildProvider(resolved, apiKey, providerOptions.timeoutSeconds, providerOptions.maxRetries) { plain ->
            dev.sophi.sdk.MeteredProvider.wrap(plain, model, catalog, resolved.cloud, resolved.catalogProvider).also { metered = it }
        }
        val fallbacks = fallbackChain(fallbackModels, resolved, catalog, { System.err.println(it) }, build = { type, url, m ->
            // The session's key goes only to the API it was given for, never to another server.
            val key = if (type == "claude" && resolved.type == "claude") apiKey else null
            dev.sophi.ai.providers.buildProviderFromType(
                type, key, url, m, java.time.Duration.ofSeconds(providerOptions.timeoutSeconds), providerOptions.maxRetries,
            )
        })
        val embedding = chooseEmbedding(memoryEnabled, embeddingModel, embeddingBaseUrl, embeddingDimensions, resolved)
        // Picking it silently can move an existing palace to another model (a full re-embed): say which.
        if (embeddingModel == null && embedding.model != null)
            System.err.println("Memory uses ${embedding.model} (${embedding.dimensions} dims) from the local server.")
        // The key was read before any runtime existed, so it joins each runtime's mask once built; later setup tokens join as they're read.
        fun CliRuntime.maskingKey() = also { c -> apiKey?.let { c.runtime.secretMask?.add(it) } }
        if (serve != null) return@runBlocking serveOpenAi(exitOnBadPermissionRules { buildCliRuntime(
            // Nobody sits at a terminal for API calls: a call that needs a yes is refused, and stdin is never read.
            opts = cliOptions(model, contextWindowTokens, embedding, resolved).copy(noRemote = true),
            provider = provider, metered = metered, fallbacks = fallbacks,
            terminal = Terminal(), input = NoOpInputSource, onWarning = { System.err.println(it) },
            manualConfirmation = dev.sophi.core.tools.ConfirmationPolicy.DENY_ALL,
        ).maskingKey() }, serve)
        if (mode != "interactive") return@runBlocking runRpc(
            build = { manual, onWarning, input ->
                exitOnBadPermissionRules { buildCliRuntime(
                    // No hub in rpc mode, as with --no-remote.
                    opts = cliOptions(model, contextWindowTokens, embedding, resolved).copy(noRemote = true),
                    provider = provider, metered = metered, fallbacks = fallbacks,
                    terminal = Terminal(), input = input, onWarning = onWarning, manualConfirmation = manual,
                ).maskingKey() }
            },
            switchModel = { cli, id -> switchModelTo(resolved, catalog, cli, id) },
            stdin = System.`in`, stdout = protocolOut, acp = mode == "acp",
        )
        val mordantTerminal = Terminal()
        val sophiTerminal = SophiTerminal.create()
        palette = if (sophiTerminal.isInteractive) Palette.detect(mordantTerminal.info) else Palette(Palette.Level.NONE)
        val inputSource: InputSource =
            if (sophiTerminal.isInteractive) JLineInputSource(sophiTerminal) else LegacyReadLineInputSource()

        // Only a terminal someone sits at gets a bar; its mode text reads the runtime that is built next.
        var cliRef: CliRuntime? = null
        val bar = if (sophiTerminal.isInteractive) StatusBar(
            sophiTerminal.jlineTerminal, statusBar,
            { if (effectiveGod) "God mode" else if (cliRef?.autoModeToggle?.autoModeEnabled == true) "Auto · low-risk runs" else "Ask before writes" },
            effectivePlanFirst.name.lowercase(),
        ) else null
        val cli = exitOnBadPermissionRules { buildCliRuntime(
            opts = cliOptions(model, contextWindowTokens, embedding, resolved),
            provider = provider,
            statusBar = bar,
            metered = metered,
            fallbacks = fallbacks,
            interactive = sophiTerminal.isInteractive,
            terminal = mordantTerminal,
            input = inputSource,
            // Encoding runs fire-and-forget on AFTER_TURN (MemoryPlugin), so this warning can
            // arrive at any time relative to the next readLine() prompt — printAbove keeps it
            // from landing glued onto that prompt's line.
            onWarning = { msg ->
                if (sophiTerminal.isInteractive) sophiTerminal.printAbove(paint(Role.M, msg))
                else mordantTerminal.println(paint(Role.M, msg))
            }
        ).maskingKey() }
        cliRef = cli
        val session = cli.session
        val hubClient = cli.hubClient
        val learningPlugin = cli.runtime.learningPlugin
        val memoryPlugin = cli.runtime.memoryPlugin

        // Retries connect() on a timer rather than once at startup: a companion opened after
        // this CLI session already started must still be able to pick it up (and a companion
        // that restarts mid-session must be reconnected to), not just one whose hub was already
        // listening at the moment this process launched.
        if (hubClient != null) {
            launch {
                maintainHubConnection(hubClient, this) {
                    hubClient.publish(
                        HubEvent.SessionRegistered(
                            sessionId = session.id,
                            title = session.title,
                            pid = ProcessHandle.current().pid(),
                            cwd = System.getProperty("user.dir")
                        )
                    )
                }
            }
        }

        val home = System.getProperty("user.home")
        val cwd = System.getProperty("user.dir").let { if (it == home || it.startsWith("$home/")) "~" + it.removePrefix(home) else it }
        val counts = startupCounts(
            memory = { (memoryPlugin?.technique as? JanesPalace)?.browse(BrowseFilter())?.size },
            skills = { cli.skillRegistry.all().size },
            // ponytail: counts servers whose tools are registered at start; a late-connecting server is missed
            mcpServers = { cli.registry.names().filter { PLAN_TOOL_SERVER_SEPARATOR in it }.map { it.substringBefore(PLAN_TOOL_SERVER_SEPARATOR) }.distinct().size },
        )
        mordantTerminal.println(header(
            sophiVersion(), providerLabel(resolved), session.title?.let { "Session · $it" } ?: "New session · $cwd",
            counts, mordantTerminal.info.width, octopus,
        ))
        if (shouldCheckForUpdates(updateCheck, mode, sophiTerminal.isInteractive, sophiVersion())) {
            val check = UpdateCheck()
            check.notice(sophiVersion())?.let { mordantTerminal.println(it) }
            // a virtual thread never keeps the JVM alive; the result shows from the next start
            Thread.ofVirtual().start { check.refreshIfStale() }
        }
        @OptIn(dev.sophi.sdk.ExperimentalSophiApi::class)
        val resumeMessage = resume?.let { cli.runtime.resumeMessage(it) }
        @OptIn(dev.sophi.sdk.ExperimentalSophiApi::class)
        if (resume == null) interruptedStartLine(runCatching { cli.runtime.interruptedTurns().size }.getOrDefault(0))
            ?.let { mordantTerminal.println(paint(Role.M, it)) }
        else mordantTerminal.println(paint(Role.M,
            if (resumeMessage != null) "Resuming the turn that was cut off; SoPhi first checks what it already did."
            else "Session $resume has no interrupted turn any more; it opens as it is."))
        // A background subagent can end at any time relative to the prompt line: printAbove, as for warnings.
        cli.runtime.subagents?.onChange = { info ->
            if (info.status != dev.sophi.core.agent.BackgroundSubagents.Status.RUNNING) {
                val msg = "subagent ${info.id} (${info.type}) " +
                    if (info.status == dev.sophi.core.agent.BackgroundSubagents.Status.DONE) "done — subagent_result(\"${info.id}\")" else info.statusLine
                if (sophiTerminal.isInteractive) sophiTerminal.printAbove(paint(Role.M, msg)) else mordantTerminal.println(paint(Role.M, msg))
            }
        }
        // containers a killed sophi left behind; off the start path, since asking Docker can take seconds
        kotlin.concurrent.thread(isDaemon = true, name = "sophi-docker-orphans") {
            if (dev.sophi.core.tools.DockerSandbox.available) dev.sophi.core.tools.DockerSandbox.removeOrphans()
        }
        cli.runtime.bashSandbox?.let { sb ->
            val mode = SandboxMode.valueOf(sandboxMode.uppercase())
            if (mode == SandboxMode.DOCKER) mordantTerminal.println(paint(Role.F, "Starting a container (the first run pulls the image)…"))
            sb.set(mode, network, dockerImage)?.let { reason ->
                sb.set(SandboxMode.OFF, network, dockerImage) // kept, so a later switch uses them
                mordantTerminal.println(paint(Role.DEL, "sandbox: $reason — bash runs unsandboxed"))
            }
            if (sb.mode != SandboxMode.OFF) mordantTerminal.println(paint(Role.F, sandboxStatus(sb)))
        }
        if (effectiveGod) {
            if (effectiveAuto) {
                mordantTerminal.println(paint(Role.M, "--auto ignored: --god-mode is more permissive and already active"))
            }
            mordantTerminal.println(paint(Role.DEL,
                "God mode is on — only rule-flagged HIGH_RISK calls will prompt. " +
                    "Everything else runs unattended. Deny rules in permissions.json still apply."))
        } else if (effectiveAuto) {
            mordantTerminal.println(paint(Role.F, "Auto mode is on — low-risk tool calls run without asking. Toggle with /auto."))
        }
        cli.runtime.permissionRules?.untrusted?.size?.takeIf { it > 0 }?.let { n ->
            mordantTerminal.println(paint(Role.F,
                "$n allow rule(s) in .sophi/permissions.json are not trusted yet — /permissions to review, /permissions trust to use them."))
        }

        val liveRegionSink: Appendable = if (sophiTerminal.isInteractive) {
            java.io.PrintWriter(System.out, true)
        } else {
            object : Appendable {
                override fun append(csq: CharSequence?): Appendable = this
                override fun append(csq: CharSequence?, start: Int, end: Int): Appendable = this
                override fun append(c: Char): Appendable = this
            }
        }
        val liveRegion = LiveRegion(liveRegionSink, height = { sophiTerminal.jlineTerminal.height.takeIf { it > 0 } ?: 40 }) { consoleWidth(sophiTerminal.width) }
        // A resize is only marked on JLine's signal thread; the thread that writes next (this region, or readLine's own handler) redraws the bar.
        liveRegion.beforeWrite = { bar?.redrawIfResized() }
        sophiTerminal.afterResize = { bar?.refresh() }
        sophiTerminal.afterResume = { bar?.resume() }
        sophiTerminal.onIdle = { bar?.redrawIfResized() } // a prompt waiting for a key polls here, off the signal thread
        // Plugin hooks fire from AgentLoop itself, so this only has to mirror events out to a connected companion.
        val onEvent: suspend (dev.sophi.core.agent.TurnEvent) -> Unit = { event ->
            event.toHubEvent(session.id)?.let { hubClient?.publish(it) }
        }
        val switchModel: suspend (String) -> String? = { id -> switchModelTo(resolved, catalog, cli, id) }
        var activeSetup = pick.setup
        var sessionKey = apiKey
        val setupStore by lazy {
            dev.sophi.sdk.ModelSetups.default(setupsFile, cli.runtime.secretMask) { msg ->
                mordantTerminal.println(paint(Role.M, msg))
            }
        }
        val settingsCtl = SettingsController(
            settings, currentContext.originalArgv, effectiveValues(),
            registeredOptions().associate { o -> o.names.maxBy { it.length }.removePrefix("--") to o.optionHelp(currentContext) },
            cli.runtime.bashSandbox, cli.autoModeToggle, interactive = sophiTerminal.isInteractive,
            costMeter = cli.runtime.costMeter, currentModel = { cli.runtime.config.model }, switchModel = switchModel, statusBar = bar,
            modelSetup = { activeSetup }, saveModelToSetup = { name, id -> setupStore.setModel(name, id) },
            warn = { mordantTerminal.println(paint(Role.M, it)) },
            setupNames = { setupStore.list().map { it.name } },
        )
        val modelsHost = object : ModelsHost {
            override suspend fun list() = setupModels(setupStore, catalog, resolved, sessionKey, current = activeSetup)
            override fun current() = activeSetup to cli.runtime.config.model
            override suspend fun switch(setup: String, model: String) = switchToSetup(
                setup, model, activeSetup, setupStore, cli.runtime, catalog,
                sameEndpoint = switchModel,
                asModelCommand = { id -> settingsCtl.commit(CLI_SETTINGS.single { it.key == "model" }, id) },
                resolve = { t, url, m -> resolveProvider(t, url, m, null, catalog) },
                build = { r, key ->
                    dev.sophi.ai.providers.buildProviderFromType(
                        r.type, key, r.baseUrl, r.model, java.time.Duration.ofSeconds(providerOptions.timeoutSeconds), providerOptions.maxRetries,
                    )
                },
                switched = { name, r, key ->
                    activeSetup = name; resolved = r; sessionKey = key
                    r.warnings.forEach { mordantTerminal.println(paint(Role.M, it)) }
                },
                warn = { mordantTerminal.println(paint(Role.M, it)) },
            )
        }
        val planFirstHost = cli.runtime.planFirst?.let { PlanFirstHost(cli.runtime, inputSource, bar) { mordantTerminal.println(it) } }
        val goalController = dev.sophi.cli.goal.GoalController(
            cli.runtime, cli.planLog,
            input = inputSource, liveRegion = liveRegion, interactive = sophiTerminal.isInteractive,
            tokenViewKey = tokenViewKey.singleOrNull() ?: DEFAULT_TOKEN_VIEW_KEY, autoExitTokenView = autoExitTokenView,
            escalationModel = goalEscalationModel,
            onEvent = onEvent,
            planFirst = planFirstHost,
            statusBar = bar,
        ) { mordantTerminal.println(it) }
        val slashHandler = SlashHandler(
            cli.runtime.sessionManager, cli.runtime, cli.runtime.config, learningPlugin,
            scheduleDir = Path.of(scheduleDirStr), memoryPlugin = memoryPlugin,
            reports = cli.runtime.reportStore,
            day = {
                dayText(Path.of(scheduleDirStr), cli.runtime.reportStore, System.currentTimeMillis(), { provider to cli.runtime.config.model },
                    { cli.calendarProvider },
                    { runCatching { memoryPlugin?.palace()?.openCommitments()?.sortedByDescending { it.createdAt }?.map { it.text }.orEmpty() }.getOrDefault(emptyList()) })
            },
            skillRegistry = cli.skillRegistry,
            provider = provider, calendarProvider = cli.calendarProvider, confirmationPolicy = cli.confirmationPolicy,
            autoModeToggle = cli.autoModeToggle,
            askProfile = profile?.takeIf { it.permissionMode == dev.sophi.core.agent.PermissionMode.ASK }?.name,
            toolRegistry = cli.registry,
            planLog = cli.planLog,
            fileRestorer = cli.runtime.fileRestorer,
            auditSink = cli.runtime.auditSink,
            permissions = cli.runtime.permissionRules,
            checkpoints = cli.runtime.checkpointStore,
            jobs = cli.runtime.jobs,
            subagents = cli.runtime.subagents,
            update = { progress ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    updateSophi(
                        UpdateCheck(), installKind(runningJar(), dev.sophi.core.tools.HostOs.current, launcherHome(), System.getenv("LOCALAPPDATA")), dev.sophi.core.tools.HostOs.current,
                        sophiVersion(), ::httpDownload, Path.of(System.getProperty("user.home"), "Downloads"), ::openDetached,
                        inSession = true, progress = progress,
                    )
                }
            },
            mcp = { action, server ->
                mcpAuth(action, server, Path.of(mcpConfigPathStr),
                    login = { c -> cli.runtime.mcpLogin(c, openInBrowser) }, logout = { cli.runtime.mcpLogout(it) })
            },
            settings = settingsCtl,
            contextWindowTokens = contextWindowTokens,
            live = { cli.runtime.config to cli.runtime.contextWindowTokens },
            liveRegion = liveRegion,
            onEvent = onEvent,
            input = inputSource,
            goalController = goalController,
            planFirst = planFirstHost,
            scheduleAlerts = chatAlertNotifiers(settings.saved(), cli.runtime, cli.secretStore),
            flowSave = { sessionId, name ->
                val plans = runCatching { cli.runtime.plans() }.getOrElse { return@SlashHandler "Plan-first is off, so there are no approved plans to save." }
                saveLastPlanAsFlow(plans, sessionId, dev.sophi.artifacts.ArtifactStore(), name)
            },
            models = modelsHost,
        ) { mordantTerminal.println(it) }
        if (tokenViewKey.length != 1) {
            mordantTerminal.println(paint(Role.F,
                "token view: --token-view-key must be a single character, got \"$tokenViewKey\" — using default Ctrl+T"))
        }
        val turnController = TurnController(
            cli.runtime, inputSource, liveRegion, onEvent = onEvent,
            tokenViewKey = tokenViewKey.singleOrNull() ?: DEFAULT_TOKEN_VIEW_KEY,
            autoExitTokenView = autoExitTokenView,
            usageLine = true, cloud = { resolved.cloud }, // /models can move to a cloud setup or off one
            planFirst = planFirstHost, statusBar = bar, octopus = octopus,
        ) {
            mordantTerminal.println(it)
        }
        sophiTerminal.thinking = { turnController.lastThinking }
        val hubMessages = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        if (hubClient != null) {
            launch {
                hubClient.commands
                    .filterIsInstance<HubCommand.SendMessage>()
                    .collect { hubMessages.trySend(it.text) }
            }
        }
        val windows = dev.sophi.core.tools.HostOs.current == dev.sophi.core.tools.HostOs.WINDOWS
        val appPath = System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }
        val relaunch = {
            relaunchCommand(
                System.getenv("SOPHI_LAUNCHER")?.takeIf { it.isNotBlank() }, appPath,
                ProcessHandle.current().info().command().orElse(null), runningJar(),
                java.lang.management.ManagementFactory.getRuntimeMXBean().inputArguments, currentContext.originalArgv, session.id,
                registeredOptions().filter { it.nvalues.first > 0 }.flatMap { it.names }.toSet(),
            )
        }
        val engine = TuiEngine(
            turnController, slashHandler, inputSource, hubMessages.takeIf { hubClient != null }, bar,
            asks = Asks(ArtifactStore.DEFAULT_ROOT), mask = cli.runtime::maskSecrets,
            restartAllowed = {
                val now = System.currentTimeMillis()
                val running = cli.runtime.jobs?.list().orEmpty().filter { it.status == "running" }.map { jobLine(it, now) } +
                    cli.runtime.subagents?.list().orEmpty()
                        .filter { it.status == dev.sophi.core.agent.BackgroundSubagents.Status.RUNNING }.map { subagentLine(it, now) }
                running.isEmpty() || bar.asking("restart") {
                    mordantTerminal.println(restartQuestion(running))
                    restartConfirmed(inputSource)
                }
            },
            canRestart = { (windows && PendingInstall.msi != null) || canRelaunch(relaunch()) },
        )

        var exit = EngineExit.END
        try {
            bar?.update { it }
            exit = engine.run(session, resumeMessage ?: firstMessage, firstBrief = resumeMessage == null)
        } finally {
            // The hub reconnect loop and command collector never finish on their own; runBlocking would wait on them forever.
            coroutineContext.cancelChildren()
            // TuiEngine.run returns on both exit paths (exit/quit and EOF); record the outcome once.
            // A restart is not an end: the restarted SoPhi records it, so here only the hub lets go (no SessionClosed).
            if (exit == EngineExit.RESTART) runCatching { cli.hubClient?.close() } else endSession(cli) { mordantTerminal.println(it) }
            bar?.close()
            sophiTerminal.close() // restores the terminal and leaves raw mode, for the SoPhi started next
            cli.runtime.close() // memory, background jobs and subagents: the next SoPhi opens its own
        }
        if (exit == EngineExit.RESTART) restart(cli, windows, appPath, relaunch) { mordantTerminal.println(it) }
        mordantTerminal.println(paint(Role.F, "\nSession ${session.id} ended."))
    }
}

internal class LegacyReadLineInputSource : InputSource {
    override suspend fun readLine(prefill: String, hints: Boolean): String? = kotlin.io.readLine()
    override suspend fun awaitEsc() {
        kotlinx.coroutines.delay(Long.MAX_VALUE)
    }
    override suspend fun awaitControlKeys(toggleKey: Char, onToggle: suspend () -> Unit, onKey: (suspend (TurnKey) -> Unit)?) {
        kotlinx.coroutines.delay(Long.MAX_VALUE)
    }
    // No raw-mode reader loop is running in this (non-interactive) mode, so a plain, independent
    // stdin read is safe here — unlike JLineInputSource, there's nothing for it to race against.
    override suspend fun awaitYesNo(): Boolean =
        kotlin.io.readlnOrNull()?.trim()?.equals("y", ignoreCase = true) == true

    override suspend fun awaitConfirmation(options: List<ConfirmAnswer>): ConfirmAnswer {
        val line = kotlin.io.readlnOrNull()?.trim()?.lowercase()
        return when {
            line == "y" && ConfirmAnswer.YES in options -> ConfirmAnswer.YES
            line?.length == 1 && line[0] in 'a'..'z' -> options.getOrNull(line[0] - 'a') ?: ConfirmAnswer.NO
            else -> ConfirmAnswer.NO
        }
    }
}

/** Switches the running session to [id]; returns why it could not, or null. */
private suspend fun switchModelTo(resolved: ResolvedProvider, catalog: dev.sophi.sdk.ModelCatalog, cli: CliRuntime, id: String): String? {
    val switch = modelSwitchWindow(resolved, catalog, id, cli.runtime.contextWindowTokens)
    switch.window?.let { window -> cli.runtime.switchModel(id, window) }
    return switch.error
}

/**
 * After `/restart` closed this session's terminal and runtime: on Windows with a downloaded `.msi`, a helper installs it
 * once this process is gone and reopens the chat in a new window; otherwise [relaunch] runs in this terminal and this
 * JVM only waits, exiting with its code. Returns only when the new SoPhi could not start, after ending the session here.
 */
private suspend fun restart(cli: CliRuntime, windows: Boolean, appPath: String?, relaunch: () -> List<String>?, say: (String) -> Unit) {
    val id = cli.session.id
    val msi = PendingInstall.msi
    val child = try {
        if (windows && msi != null) {
            openDetached(windowsInstallHelper(ProcessHandle.current().pid(), msi, appPath ?: "sophi", id)) // nobody reads its output once this JVM exits
            say("Installing SoPhi — it reopens in a new window and continues this chat.\nIf it doesn't, run: sophi --session $id")
            exitProcess(0)
        }
        ProcessBuilder(relaunch() ?: error("no way to start SoPhi again found")).inheritIO().start()
    } catch (e: Exception) {
        say("Couldn't restart: ${e.message ?: e.javaClass.simpleName}. Continue with: sophi --session $id")
        return endSession(cli, say = say)
    }
    // Ctrl+C reaches the whole foreground group; only the new SoPhi should act on it. Set after start(),
    // since an ignored signal stays ignored in the child. Ctrl+Z keeps its default, so both stop and `fg` resumes both.
    runCatching { sun.misc.Signal.handle(sun.misc.Signal("INT"), sun.misc.SignalHandler.SIG_IGN) }
    val code = child.waitFor()
    // a child that quit at once (a usage error, a copied debug flag whose port this JVM holds) printed only why
    if (startMayHaveFailed(code)) say("If SoPhi didn't start, run: sophi --session $id")
    exitProcess(code)
}

/** The end of every session: record its outcome, tell the hub, consolidate and close memory, close the runtime's resources. */
private suspend fun endSession(cli: CliRuntime, current: String = cli.session.id, say: (String) -> Unit) {
    val session = cli.session
    // Goes through SophiRuntime.recordSessionEnd, not learningPlugin directly, so memory's
    // outcome-driven forgetting gets the same signal without this host wiring it itself.
    runCatching { cli.runtime.recordSessionEnd(current) }
    runCatching {
        cli.hubClient?.publish(HubEvent.SessionClosed(session.id)) // no-op if never connected
        cli.hubClient?.close()
    }
    runCatching {
        cli.runtime.memoryPlugin?.let { mp ->
            mp.consolidateIfDue()?.let { report ->
                if (report.total > 0) say(
                    "memory: consolidated (merged=${report.merged} strengthened=${report.strengthened} " +
                    "compressed=${report.compressed} pruned=${report.pruned} purged=${report.purged} " +
                    "classified=${report.classified})")
            }
            mp.close()
        }
    }
}

/**
 * `--mode rpc`, or `--mode acp` when [acp] (the same server behind the Agent Client Protocol): [stdin] lines are
 * commands, [stdout] gets only protocol lines. [build] makes the runtime
 * around the RPC confirmations (its manual policy), reports setup warnings to its second argument and
 * gets an input source that never reads stdin (a read would swallow a client command; a tripped loop guard just stops the turn).
 */
internal suspend fun runRpc(
    build: suspend (ConfirmationPolicy, (String) -> Unit, InputSource) -> CliRuntime,
    switchModel: suspend (CliRuntime, String) -> String?,
    stdin: java.io.InputStream,
    stdout: java.io.PrintStream,
    acp: Boolean = false,
) = coroutineScope {
    lateinit var server: dev.sophi.sdk.rpc.RpcServer
    val confirmations = dev.sophi.sdk.rpc.RpcConfirmations { server.emit(it) }
    val memoryWarning = java.util.concurrent.atomic.AtomicReference<String?>() // onWarning can fire from another thread
    // A runtime that cannot start is the only non-zero exit, announced by one `error` line.
    val cli = try {
        build(confirmations, { msg ->
            System.err.println(msg)
            if (msg.startsWith("memory:")) memoryWarning.set(msg)
        }, NoOpInputSource)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        // ACP has no line for this: stderr already says why.
        if (!acp) stdout.println(dev.sophi.sdk.rpc.encodeRpcEvent(dev.sophi.sdk.rpc.RpcEvent.Error(e.message ?: "SoPhi could not start; see stderr")))
        stdout.flush()
        throw e as? com.github.ajalt.clikt.core.ProgramResult ?: com.github.ajalt.clikt.core.ProgramResult(1)
    }
    val memoryOn = cli.runtime.memoryPlugin != null
    val write: (String) -> Unit = { stdout.println(it); stdout.flush() }
    lateinit var acpServer: dev.sophi.sdk.acp.AcpServer
    server = dev.sophi.sdk.rpc.RpcServer(
        cli.runtime, cli.session, confirmations,
        dev.sophi.sdk.rpc.MemoryStatus(memoryOn, memoryWarning.get().takeUnless { memoryOn }),
        { switchModel(cli, it) }, if (acp) { line -> acpServer.relay(line) } else write, cli.planLog, brief = acp,
    )
    if (acp) acpServer = dev.sophi.sdk.acp.AcpServer(server, { System.err.println(it) }, write)
    val lines = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    kotlin.concurrent.thread(isDaemon = true, name = "sophi-rpc-stdin") {
        stdin.bufferedReader().useLines { it.forEach(lines::trySend) }
        lines.close()
    }
    try {
        if (acp) acpServer.run(lines) else server.run(lines)
    } finally {
        // The server's current session: an earlier one (ACP session/new) was ended when it was replaced.
        endSession(cli, server.sessionId) { System.err.println(it) }
        cli.runtime.close()
    }
}

/** "local · qwen3-30b-a3b on LM Studio": where the model runs, its id, and the server when known. */
internal fun providerLabel(resolved: ResolvedProvider): String {
    val on = when (resolved.server?.kind) {
        LocalServerKind.LM_STUDIO -> " on LM Studio"
        LocalServerKind.LLAMA_CPP -> " on llama.cpp"
        LocalServerKind.OLLAMA -> " on Ollama"
        null -> resolved.baseUrl?.let { runCatching { java.net.URI(it).host }.getOrNull() }?.let { " on $it" }.orEmpty()
    }
    return "${if (resolved.cloud) "cloud" else "local"} · ${resolved.model}$on"
}

/** The header's counts; a source that throws or reports nothing leaves its part out rather than abort startup. */
internal fun startupCounts(memory: () -> Int?, skills: () -> Int?, mcpServers: () -> Int?): List<String> = listOfNotNull(
    runCatching(memory).getOrNull()?.let { "Memory · $it facts" },
    runCatching(skills).getOrNull()?.takeIf { it > 0 }?.let { "Skills · $it" },
    runCatching(mcpServers).getOrNull()?.takeIf { it > 0 }?.let { "MCP · $it servers connected" },
)
