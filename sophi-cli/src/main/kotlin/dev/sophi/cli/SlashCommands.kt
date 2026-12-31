package dev.sophi.cli

import dev.sophi.ai.api.LLMProvider
import dev.sophi.calendar.provider.CalendarProvider
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.statusLine
import dev.sophi.core.agent.plan.PlanLog
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import dev.sophi.cli.goal.GoalController
import dev.sophi.cli.goal.GoalRunResult
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.core.tools.oneLine
import dev.sophi.core.audit.AuditSink
import dev.sophi.core.undo.CheckpointStore
import dev.sophi.core.undo.FileRestorer
import dev.sophi.core.undo.RestorePlan
import dev.sophi.learning.LearningPlugin
import dev.sophi.memory.BrowseFilter
import dev.sophi.memory.MemoryPlugin
import dev.sophi.memory.MemoryView
import dev.sophi.memory.ProfileAction
import dev.sophi.memory.jane.JanesPalace
import dev.sophi.sdk.SophiRuntime
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import dev.sophi.skills.SkillRegistry
import java.nio.file.Path

val SLASH_HELP: List<Pair<String, String>> = listOf(
    "/list" to "list saved sessions",
    "/search <words>" to "find past sessions that mention every word",
    "/export" to "write the session out as a file",
    "/branch" to "print the active branch (entry ids + roles)",
    "/checkout <entry-id> [--files]" to "jump to another point in the session tree; --files also restores the files",
    "/undo" to "restore the files the last tool round changed (asks first)",
    "/revert <entry-id>" to "restore the files changed from that entry on",
    "/timeline [n]" to "list this chat's turns, tool calls and file changes; n shows a row and offers to undo what changed after it",
    "/side <question>" to "ask a side question; it sees the recent chat but is not added to it",
    "/compact" to "summarize older turns to shrink context",
    "/good" to "rate the last reply as good",
    "/bad [reason]" to "rate the last reply as bad, optionally saying why",
    "/schedule [list|log|run|test|pause|resume|remove <id>]" to "manage scheduled and goal tasks",
    "/goal [--check \"<command>\"] <task>" to "explicit multi-step planning, with a preview before running",
    "/plan <goal>" to "break a goal into steps and run them one by one",
    "/calendar [list|get|create|delete|calendars]" to "manage calendar events (macOS)",
    "/skill [list|<id>]" to "list installed skills, or load one into the session",
    "/auto" to "toggle auto mode: low-risk tool calls run without asking",
    "/permissions [trust]" to "list permission rules; trust activates the project's allow rules",
    "/settings [key [value]]" to "open the settings menu, or show or set one setting",
    "/models [n|setup/model]" to "list every setup's models and switch to one, on any server",
    "/model [id]" to "show the model and its window, or switch to another one",
    "/jobs [kill <id>]" to "list background bash jobs, or stop one",
    "/subagents [cancel <id>]" to "list background subagents, or cancel one",
    "/mcp login|logout <server>" to "sign in to or out of an MCP server",
    "/plans [id [action]]" to "review plans the plan-first check saved",
    "/run <name> [input=value ...]" to "run a saved runbook: look things up, then review the plan",
    "/runbooks [list|show|save|remove]" to "saved runbooks; save turns the last plan into one",
    "/flow save [name]" to "save this chat's last approved plan as a flow you can run again",
    "/release [id]" to "list reads held by the read check, or release one",
    "/feedback [list|delete <id>]" to "inspect and manage explicit feedback records",
    "/lessons [list|archive <id>|forget <id>]" to "inspect and manage learned lessons",
    "/memory [list|show <id>|threads|profile|why]" to "browse Jane's Theory memory (needs --memory)",
    "/research <question>" to "research and save a report",
    "/reports [words]" to "list or search saved reports",
    "/day" to "what is still ahead today",
    "/update" to "install the newest SoPhi, then /restart to run it",
    "/restart" to "restart SoPhi, continuing this chat",
    "/help" to "show this list",
)

/** One `/jobs` row. */
internal fun jobLine(j: dev.sophi.core.tools.BashJobs.JobInfo, now: Long) = "${j.id}  ${j.status}  ${(now - j.startedAtMs) / 1000}s  ${j.command}"

/** One `/subagents` row. */
internal fun subagentLine(a: dev.sophi.core.agent.BackgroundSubagents.Info, now: Long): String {
    val s = (now - a.startedAtMs) / 1000
    return "${a.id}  ${a.status.name.lowercase()}  ${a.type}  ${if (s < 60) "${s}s" else "${s / 60}m"}  ${a.description}"
}

class SlashHandler(
    private val sessionManager: SessionManager,
    /** /branch, /checkout and /compact run on it; null = they report themselves unavailable. */
    private val runtime: SophiRuntime?,
    config: AgentConfig,
    private val learning: LearningPlugin? = null,
    private val scheduleDir: Path = Path.of(System.getProperty("user.home"), ".sophi", "schedule"),
    private val learningHome: Path = Path.of(System.getProperty("user.home"), ".sophi", "learning"),
    private val memoryPlugin: MemoryPlugin? = null,
    private val skillRegistry: SkillRegistry = SkillRegistry(emptyMap()),
    private val provider: LLMProvider? = null,
    private val calendarProvider: CalendarProvider? = null,
    private val confirmationPolicy: ConfirmationPolicy = ConfirmationPolicy.ALLOW_ALL,
    private val autoModeToggle: ToggleableConfirmationPolicy? = null,
    /** Name of the chat's profile when it is set to ask before writes: /auto still works, with a warning. */
    private val askProfile: String? = null,
    private val goalController: GoalController? = null,
    private val toolRegistry: ToolRegistry? = null,
    private val planLog: PlanLog? = null,
    private val fileRestorer: FileRestorer? = null,
    private val auditSink: AuditSink? = null,
    private val permissions: dev.sophi.core.permissions.PermissionRules? = null,
    private val checkpoints: CheckpointStore? = null,
    /** Background bash jobs for /jobs; null = not available. */
    private val jobs: dev.sophi.core.tools.BashJobs? = null,
    /** Background subagents for /subagents; null = not available. */
    private val subagents: dev.sophi.core.agent.BackgroundSubagents? = null,
    /** `/update`: runs the update, reporting progress as it goes; null = not available. */
    private val update: (suspend (progress: (String) -> Unit) -> UpdateOutcome)? = null,
    /** `/mcp login|logout <server>`: the host signs in and reconnects (see [mcpAuth]); null = not available. */
    private val mcp: (suspend (action: String, server: String) -> String)? = null,
    /** Null: `/settings` reports it isn't available (a handler built without the CLI's wiring). */
    private val settings: SettingsController? = null,
    /**
     * Total context window of `config.model`, in tokens. Optional here for the same reason
     * `provider` and `toolRegistry` are: a SlashHandler built without the full agent wiring
     * simply reports the affected commands as unavailable rather than guessing a value.
     */
    contextWindowTokens: Int? = null,
    /** The model and window turns run with now (after `/model`); null = the values given above. */
    private val live: (() -> Pair<AgentConfig, Int>)? = null,
    private val liveRegion: LiveRegion = LiveRegion(StringBuilder()) { 80 },
    private val onEvent: suspend (TurnEvent) -> Unit = {},
    private val input: InputSource = NoOpInputSource,
    /** /plan records outside changes into a change plan reviewed when it ends; null = off. */
    private val planFirst: PlanFirstHost? = null,
    /** Alert channels `/schedule run` sends through ([chatAlertNotifiers]); empty = the hub (or desktop) gets every alert. */
    private val scheduleAlerts: Map<String, Notifier> = emptyMap(),
    /** `/reports` and the report hits of `/search`; null = not available. */
    private val reports: dev.sophi.core.reports.ReportStore? = null,
    /** `/day`: the text of what is still ahead today; null = not available. */
    private val day: (suspend () -> String)? = null,
    /** `/flow save [name]`: saves the chat's last approved plan as a flow, returns what to tell you; null = not available. */
    private val flowSave: ((sessionId: String, name: String?) -> String)? = null,
    /** `/models`: every setup's models, and switching between them; null = not available. */
    private val models: ModelsHost? = null,
    private val output: (String) -> Unit
) {
    private val startConfig = config
    private val startWindow = contextWindowTokens
    private val config: AgentConfig get() = live?.invoke()?.first ?: startConfig
    private val contextWindowTokens: Int? get() = live?.invoke()?.second ?: startWindow

    private suspend fun handleMcp(arg: String?) {
        val words = arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty()
        val action = words.getOrNull(0)?.takeIf { it == "login" || it == "logout" }
        val server = words.getOrNull(1)
        if (action == null || server == null) return output("Usage: /mcp login <server> | /mcp logout <server>")
        val mcp = mcp ?: return output("MCP sign-in isn't available.")
        output(mcp(action, server))
    }

    /** Prints [text] where slash commands print; for commands the engine runs itself (/side). */
    fun say(text: String) = output(text)

    private fun handleJobs(arg: String?) {
        val jobs = jobs ?: return output("Background jobs aren't available.")
        val words = arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty()
        if (words.firstOrNull() == "kill") return output(words.getOrNull(1)?.let { jobs.kill(null, it) } ?: "Usage: /jobs kill <id>")
        val all = jobs.list()
        if (all.isEmpty()) return output("No background jobs.")
        val now = System.currentTimeMillis()
        all.forEach { output(jobLine(it, now)) }
    }

    private fun handleSubagents(arg: String?) {
        val bg = subagents ?: return output("Background subagents aren't available.")
        val words = arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty()
        if (words.firstOrNull() == "cancel") {
            val id = words.getOrNull(1) ?: return output("Usage: /subagents cancel <id>")
            val info = bg.cancel(null, id) ?: return output("No such subagent $id")
            return output(if (info.status == dev.sophi.core.agent.BackgroundSubagents.Status.CANCELLED) "cancelled $id" else info.statusLine)
        }
        val all = bg.list()
        if (all.isEmpty()) return output("No background subagents.")
        val now = System.currentTimeMillis()
        all.forEach { output(subagentLine(it, now)) }
    }

    /** `/release` lists what the read check held; `/release <id>` gives one to the model with the next message. */
    private fun handleRelease(arg: String?) {
        val rt = runtime ?: return output("The read check isn't available.")
        if (!arg.isNullOrEmpty()) {
            return output(if (rt.releaseRead(arg)) "Released $arg: it goes to SoPhi with your next message."
                else "No held read $arg (unknown, or already released).")
        }
        val held = rt.heldReads()
        if (held.isEmpty()) return output("No held reads.")
        held.forEach { output("${it.id}  ${it.tool}  ${it.args.take(80)}  ${it.reason}") }
    }

    suspend fun handle(line: String, session: AgentSession): AgentSession {
        val parts = line.trimStart('/').split(" ", limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim()
        return when (cmd) {
            "list" -> {
                val sessions = sessionManager.list()
                if (sessions.isEmpty()) output("No saved sessions.")
                else sessions.forEach { output("${it.id}  ${it.entryCount} entries") }
                session
            }
            "search" -> {
                if (arg.isNullOrEmpty()) output("Usage: /search <words>")
                else {
                    val hits = dev.sophi.core.session.searchSessions(sessionManager, arg)
                    val reportHits = reports?.let { dev.sophi.core.session.searchReports(it, arg, 10) }.orEmpty()
                    if (hits.isEmpty() && reportHits.isEmpty()) output(if (reports == null) "No sessions mention: $arg" else "No past sessions or reports mention: $arg")
                    else {
                        if (hits.isNotEmpty()) output(dev.sophi.core.tools.formatSessionHits(hits))
                        if (reportHits.isNotEmpty()) output(dev.sophi.core.tools.formatReportHits(reportHits))
                    }
                }
                session
            }
            "reports" -> {
                val store = reports
                if (store == null) output("Reports aren't available.")
                else reportsAction(store, arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty(), output, ::paintReportLine)
                session
            }
            "day" -> {
                val text = day?.invoke()
                if (text == null) output("My day isn't available.") else paintDay(text).forEach(output)
                session
            }
            // `/research <question>` is a turn, run by TuiEngine before it gets here; a bare `/research` lands here.
            "research" -> { output("Usage: /research <question>"); session }
            "export" -> {
                // Turns are saved by the runtime, so the file on disk is the current session.
                val words = arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty()
                val out = words.firstOrNull { it != "--force" }?.let { Path.of(it) }
                output(runCatching { "Wrote ${dev.sophi.sdk.exportSessionHtml(sessionManager, session.id, out, "--force" in words)}" }
                    .getOrElse { "Export failed: ${it.message}" })
                session
            }
            "branch" -> {
                val entries = runtime?.branch(session) ?: session.branch()
                if (entries.isEmpty()) output("(empty)")
                else entries.forEachIndexed { i, e ->
                    output("${i + 1}. [${e.role}] ${e.id}  ${e.content.take(60)}")
                }
                session
            }
            "checkout" -> {
                if (arg != null && "--files" in arg.split(" ")) return handleCheckoutFiles(arg, session)
                if (runtime == null) {
                    output("Checkout is not available.")
                } else if (arg.isNullOrEmpty()) {
                    output("Usage: /checkout <entry-id>")
                } else {
                    try {
                        runtime.checkout(session, arg)
                        output("Checked out entry $arg")
                    } catch (e: Exception) {
                        output("Error: ${e.message}")
                    }
                }
                session
            }
            "undo" -> withRestorer(session) { restorer, current ->
                restorer.plan(current)?.let { confirmAndApply(restorer, current, it) } ?: output("Nothing to undo.")
            }
            "revert" -> withRestorer(session) { restorer, current ->
                if (arg.isNullOrEmpty()) output("Usage: /revert <entry-id>")
                else try {
                    restorer.plan(current, arg)?.let { confirmAndApply(restorer, current, it) } ?: output("Nothing to undo.")
                } catch (e: IllegalArgumentException) {
                    output("Error: ${e.message}")
                }
            }
            "timeline" -> handleTimeline(arg, session)
            "compact" -> {
                if (runtime?.provider == null) {
                    output("No compactor configured.")
                    session
                } else {
                    val compacted = runtime.compact(session)
                    output("Compacted to ${compacted.branch().size} entries.")
                    compacted
                }
            }
            "good", "bad" -> {
                if (learning == null) { output("Learning is not enabled."); session }
                else {
                    val target = session.entries.indexOfLast {
                        it.role == EntryRole.ASSISTANT && it.metadata["replay"] != "false"
                    }
                    if (target < 0) output("Nothing to rate yet.")
                    else {
                        learning.recordExplicitFeedback(
                            session.id, target,
                            if (cmd == "good") "positive" else "negative",
                            arg?.takeIf { it.isNotBlank() })
                        output("Noted.")
                    }
                    session
                }
            }
            "schedule" -> { handleSchedule(arg); session }
            "calendar" -> { handleCalendar(arg); session }
            "feedback" -> {
                if (learning == null) output("Learning is not enabled.") else handleFeedback(arg)
                session
            }
            "lessons" -> {
                if (learning == null) output("Learning is not enabled.") else handleLessons(arg)
                session
            }
            "memory" -> {
                val palace = memoryPlugin?.technique as? JanesPalace
                if (palace == null) output("Memory is not enabled.") else handleMemory(palace, arg)
                session
            }
            "skill" -> { handleSkill(arg, session); session }
            "plan" -> handlePlan(arg, session)
            "goal" -> {
                val controller = goalController
                if (controller == null) {
                    output("Goal mode is not available.")
                    session
                } else {
                    when (val result = controller.run(session, arg)) {
                        is GoalRunResult.Ran -> result.session
                        is GoalRunResult.Declined -> result.session
                    }
                }
            }
            "auto" -> { handleAuto(); session }
            "permissions" -> { handlePermissions(arg); session }
            "settings" -> { handleSettings(arg); session }
            "model" -> { handleModel(arg); session }
            "models" -> { handleModels(arg); session }
            "jobs" -> { handleJobs(arg); session }
            "flow" -> {
                val words = arg.orEmpty().split(" ", limit = 2)
                when {
                    words[0] != "save" -> output("Usage: /flow save [name]  (other flow commands: sophi flow)")
                    flowSave == null -> output("Saving flows isn't available here.")
                    else -> output(flowSave.invoke(session.id, words.getOrNull(1)?.trim()))
                }
                session
            }
            "subagents" -> { handleSubagents(arg); session }
            "release" -> { handleRelease(arg); session }
            "update" -> {
                if (update == null) output("Updating isn't available here.")
                else {
                    val outcome = update { output(it) }
                    outcome.lines.forEach { output(if (outcome.failed) paint(Role.WARN, it) else it) }
                    outcome.pendingMsi?.let { PendingInstall.msi = it }
                }
                session
            }
            "mcp" -> { handleMcp(arg); session }
            "plans" -> {
                val words = arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty()
                planFirst?.command(words.getOrNull(0), words.getOrNull(1)) ?: output("Plan-first is off in this session.")
                session
            }
            "run" -> {
                val name = arg?.trim()?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
                if (name == null) output("Usage: /run <name> [input=value ...]")
                else planFirst?.runbook(name, parseInputs(arg.trim().substringAfter(' ', "")), session) ?: output("Plan-first is off in this session.")
                session
            }
            "runbooks" -> {
                planFirst?.runbooks(arg?.split(" ")?.filter { it.isNotBlank() }.orEmpty(), session.id) ?: output("Plan-first is off in this session.")
                session
            }
            "help" -> {
                val w = SLASH_HELP.maxOf { it.first.length } + 2
                SLASH_HELP.forEach { (c, h) -> output(paint(Role.T, c.padEnd(w)) + paint(Role.M, h)) }
                session
            }
            else -> { output("Unknown command: /$cmd  Type /help for the list."); session }
        }
    }

    /** Reloads the session (turns are saved by the runtime, so [session] may be stale) and runs [block] on it. */
    private suspend fun withRestorer(session: AgentSession, block: suspend (FileRestorer, AgentSession) -> Unit): AgentSession {
        val restorer = fileRestorer
        if (restorer == null) { output("Undo is not available."); return session }
        val current = sessionManager.load(session.id)
        block(restorer, current)
        return current
    }

    private suspend fun handleCheckoutFiles(arg: String, session: AgentSession): AgentSession =
        withRestorer(session) { restorer, current ->
            val id = arg.split(" ").firstOrNull { it.isNotEmpty() && !it.startsWith("--") }
            if (id == null) { output("Usage: /checkout <entry-id> [--files]"); return@withRestorer }
            if (runtime == null) { output("Checkout is not available."); return@withRestorer }
            try {
                // The plan has to come first: after the checkout the later rounds are off the branch.
                val plan = runtime.checkoutPlan(current, id)
                runtime.checkout(current, id)
                output("Checked out entry $id")
                if (plan != null) confirmAndApply(restorer, current, plan)
            } catch (e: Exception) {
                output("Error: ${e.message}")
            }
        }

    private suspend fun handleTimeline(arg: String?, session: AgentSession): AgentSession {
        val zone = java.time.ZoneId.systemDefault()
        if (arg.isNullOrEmpty()) {
            val rows = timelineRows(session.branch(), zone)
            if (rows.isEmpty()) output("Nothing in this chat yet.")
            val w = rows.size.toString().length
            rows.forEachIndexed { i, r -> output("${(i + 1).toString().padStart(w)}  ${r.line}") }
            if (rows.isNotEmpty()) output(paint(Role.F, "/timeline <n> shows a row and offers to undo the file changes after it"))
            return session
        }
        val n = arg.toIntOrNull() ?: return session.also { output("Usage: /timeline [n]") }
        return withRestorer(session) { restorer, current ->
            val branch = current.branch()
            val row = timelineRows(branch, zone).getOrNull(n - 1) ?: return@withRestorer output("No row $n. /timeline lists them.")
            val at = branch.indexOfFirst { it.id == row.entryId }
            output("$n  ${row.line}")
            branch[at].content.trim().takeIf { it.isNotEmpty() }?.let { output(it.take(500) + if (it.length > 500) "…" else "") }
            output(paint(Role.F, "/checkout ${row.entryId} continues the chat from here"))
            val plan = branch.getOrNull(at + 1)?.let { restorer.plan(current, it.id) }
            if (plan == null) output("No file changes after this point.") else confirmAndApply(restorer, current, plan)
        }
    }

    private suspend fun confirmAndApply(restorer: FileRestorer, session: AgentSession, plan: RestorePlan) {
        output(plan.diffStat.ifBlank { null }?.let { "Restoring will change:\n$it" } ?: "No workspace file changes.")
        plan.moves.forEach { output("  restore ${it.from} (from ${it.to})") }
        plan.warnings.forEach { output("  can't undo: $it") }
        output("Restore these files? (y/n)")
        if (!input.awaitYesNo()) { output("Left as is."); return }
        try {
            restorer.apply(session, plan).forEach { output(it) }
            output("Restored.")
        } catch (e: IllegalStateException) {
            output("Error: ${e.message}")
        }
        // Saved even when the restore threw: the moves were already reversed.
        sessionManager.save(session)
    }

    private suspend fun handleSchedule(arg: String?) {
        val parts = (arg ?: "list").trim().ifEmpty { "list" }.split(" ", limit = 2)
        val sub = parts[0].lowercase()
        val subArg = parts.getOrNull(1)?.trim()
        when (sub) {
            "list" -> ScheduleList(scheduleDir, echo = output).run()
            "log" -> ScheduleLog(scheduleDir, subArg, 20, output).run()
            "run", "test" -> if (subArg.isNullOrEmpty()) output("Usage: /schedule $sub <task-id>") else {
                val rt = runtime ?: return output("Scheduled runs aren't available.")
                val store = TaskStore(scheduleDir.resolve("tasks.json"))
                // Like run-due: with channels, desktop is the fallback (the hub is a channel of its own).
                val engine = rt.scheduleEngine(store, RunLog(scheduleDir.resolve("runs.jsonl")),
                    notifier = scheduleAlerts["desktop"] ?: HubFallbackNotifier(), alertChannels = scheduleAlerts,
                    onAlertError = { output(paint(Role.F, rt.maskSecrets(oneLine(it)))) })
                if (sub == "run") scheduleRun(engine, store, subArg).forEach(output) else output(scheduleTest(engine, store, subArg))
            }
            "pause" -> if (subArg.isNullOrEmpty()) output("Usage: /schedule pause <task-id>")
                else SchedulePause(scheduleDir, subArg, output).run()
            "resume" -> if (subArg.isNullOrEmpty()) output("Usage: /schedule resume <task-id>")
                else ScheduleResume(scheduleDir, subArg, output).run()
            "remove" -> if (subArg.isNullOrEmpty()) output("Usage: /schedule remove <task-id>")
                else ScheduleRemove(scheduleDir, subArg, output).run()
            else -> output("Unknown /schedule subcommand: $sub  Available: list log run test pause resume remove")
        }
    }

    private suspend fun handleCalendar(arg: String?) {
        val calProvider = calendarProvider
        val llmProvider = provider
        val window = contextWindowTokens
        if (calProvider == null || llmProvider == null || window == null) {
            output("Calendar is not enabled."); return
        }
        val parts = (arg ?: "list").trim().ifEmpty { "list" }.split(" ", limit = 2)
        val sub = parts[0].lowercase()
        val subArg = parts.getOrNull(1)?.trim()
        when (sub) {
            "list" -> CalendarList(calProvider, subArg?.toIntOrNull() ?: 7, output).run()
            "get" -> {
                if (subArg.isNullOrEmpty()) output("Usage: /calendar get <event-id> [calendar-id]")
                else subArg.split(" ", limit = 2).let { CalendarGet(calProvider, it[0], it.getOrNull(1), output).run() }
            }
            "delete" -> {
                if (subArg.isNullOrEmpty()) output("Usage: /calendar delete <event-id> [calendar-id]")
                else subArg.split(" ", limit = 2).let { CalendarDelete(calProvider, it[0], it.getOrNull(1), output).run() }
            }
            "calendars" -> CalendarCalendars(calProvider, output).run()
            "create" -> {
                if (subArg.isNullOrEmpty()) output("Usage: /calendar create <description>")
                else CalendarCreate(
                    llmProvider, calProvider, sessionManager, confirmationPolicy, config,
                    window, subArg, auditSink, permissions, output
                ).run()
            }
            else -> output("Unknown /calendar subcommand: $sub  Available: list get delete calendars create")
        }
    }

    private fun handleFeedback(arg: String?) {
        val parts = (arg ?: "list").trim().ifEmpty { "list" }.split(" ", limit = 2)
        val sub = parts[0].lowercase()
        val subArg = parts.getOrNull(1)?.trim()
        when (sub) {
            "list" -> FeedbackList(learningHome, subArg ?: System.getProperty("user.dir"), output).run()
            "delete" -> if (subArg.isNullOrEmpty()) output("Usage: /feedback delete <id>")
                else FeedbackDelete(learningHome, subArg, output).run()
            else -> output("Unknown /feedback subcommand: $sub  Available: list delete")
        }
    }

    private fun handleLessons(arg: String?) {
        val parts = (arg ?: "list").trim().ifEmpty { "list" }.split(" ", limit = 2)
        val sub = parts[0].lowercase()
        val subArg = parts.getOrNull(1)?.trim()
        when (sub) {
            "list" -> LessonsList(learningHome, subArg ?: System.getProperty("user.dir"), output).run()
            "archive" -> if (subArg.isNullOrEmpty()) output("Usage: /lessons archive <id>")
                else LessonsArchive(learningHome, subArg, output).run()
            "forget" -> if (subArg.isNullOrEmpty()) output("Usage: /lessons forget <id>")
                else LessonsForget(learningHome, subArg, output).run()
            else -> output("Unknown /lessons subcommand: $sub  Available: list archive forget")
        }
    }

    private fun handleSkill(arg: String?, session: AgentSession) {
        val parts = (arg ?: "list").trim().ifEmpty { "list" }.split(" ", limit = 2)
        val sub = parts[0]
        if (sub == "list") {
            if (skillRegistry.all().isEmpty()) output("No skills installed.")
            else skillRegistry.all().forEach { (id, s) -> output("$id: ${s.metadata.description}") }
            return
        }
        val skill = skillRegistry.get(sub)
        if (skill == null) {
            output("Unknown skill: $sub. Run /skill list to see available skills.")
        } else {
            session.append(EntryRole.TOOL_RESULT, skill.body)
            sessionManager.save(session)
            output("Injected skill: $sub")
        }
    }

    private suspend fun handlePlan(arg: String?, session: AgentSession): AgentSession {
        if (arg.isNullOrBlank()) {
            output("Usage: /plan <goal>")
            return session
        }
        val registry = toolRegistry
        val llm = provider
        val window = contextWindowTokens
        if (registry == null || llm == null || window == null) {
            output("Planning is not available (no tools configured).")
            return session
        }
        return PlanCommand(
            provider = llm, registry = registry, sessionManager = sessionManager, config = config,
            contextWindowTokens = window, confirmationPolicy = confirmationPolicy, planLog = planLog,
            onEvent = onEvent, liveRegion = liveRegion, input = input, checkpoints = checkpoints, audit = auditSink, permissions = permissions,
            planFirst = planFirst, echo = output
        ).run(arg, session)
    }

    private suspend fun handleSettings(arg: String?) {
        val ctl = settings ?: return output("Settings are not available in this session.")
        val parts = arg?.split(" ", limit = 2)?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (parts.isEmpty()) {
            if (ctl.interactive) runMenu(SettingsMenu(ctl, { liveRegion.columns() }, { liveRegion.rows() }) { liveRegion.update(it) }, input, liveRegion)
            else ctl.settings.forEach { output(ctl.row(it)) }
            return
        }
        val setting = ctl.settings.firstOrNull { it.key == parts[0] }
            ?: return output("Unknown setting: ${parts[0]}  Usage: /settings [<key> [<value>]] — /settings alone lists them")
        val value = parts.getOrNull(1) ?: return output(ctl.row(setting))
        if (ctl.startsContainer(setting, value)) output("Starting a container (the first run pulls the image)…")
        val reason = ctl.commit(setting, value)
        output(if (reason != null) paint(Role.DEL, "✗ ${setting.key} unchanged: $reason") else ctl.row(setting))
    }

    /** `/model` shows the model turns run with; `/model <id>` switches to it, as `/settings model <id>` does. */
    private suspend fun handleModel(arg: String?) {
        val window = contextWindowTokens?.let { " ($it tokens)" } ?: ""
        val id = arg?.trim().orEmpty()
        if (id.isEmpty()) return output("model: ${config.model}$window  —  /model <id> switches")
        if (settings == null) return output("The model can't change in this session.")
        handleSettings("model $id")
    }

    /** `/models` opens the picker (or lists, without a terminal menu); `/models <n>` or `<setup>/<model>` switches. */
    private suspend fun handleModels(arg: String?) {
        val host = models ?: return output("Switching between setups isn't available in this session.")
        // The REPL doesn't catch what a slash command throws, so nothing may escape from here.
        try {
            output(paint(Role.F, "Asking each setup's server for its models…"))
            val groups = host.list()
            val a = arg?.trim().orEmpty()
            val pick = if (a.isNotEmpty()) parseModelsArg(a, groups)
                ?: return output("No model $a listed — /models shows them; /models <n> or /models <setup>/<model> switches")
            // the settings controller is what knows whether this terminal has a raw-mode menu
            else if (settings?.interactive == true) ModelsPicker(groups, host.current(), { liveRegion.columns() }, { liveRegion.rows() })
                .also { runMenu(it, input, liveRegion) }.chosen ?: return
            else return output(modelsListText(groups, host.current()))
            val (setup, model) = pick
            val reason = host.switch(setup, model)
            output(if (reason != null) paint(Role.DEL, "✗ $setup/$model: $reason") else "model: $setup/$model")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            output(paint(Role.DEL, "✗ /models: ${e.message ?: e.javaClass.simpleName}"))
        }
    }

    private fun handlePermissions(arg: String?) {
        val rules = permissions
        if (rules == null) { output("Permission rules are off."); return }
        if (arg?.trim() == "trust") {
            val n = rules.untrusted.size
            try { rules.trustProject() } catch (e: Exception) { output("Could not save trust: ${e.message}"); return }
            output("Trusted $n project allow rule(s).")
            return
        }
        fun line(r: dev.sophi.core.permissions.PermissionRule, where: String) =
            "${r.effect.name.lowercase()} ${r.kind?.let { k -> (if (r.tool == "*") "any" else r.tool) + " ${k.name.lowercase()} call" } ?: r.tool} " +
                "${r.pattern ?: "(any call)"}${if (r.unattended) ", unattended runs only" else ""}  ($where)"
        val global = rules.global
        val lines = rules.active.map { line(it, if (it in global) "global" else "project") } +
            rules.untrusted.map { line(it, "project, untrusted — /permissions trust") }
        output(if (lines.isEmpty()) "No permission rules." else lines.joinToString("\n"))
    }

    private fun handleAuto() {
        val toggle = autoModeToggle
        if (toggle == null) {
            output("Auto mode is not available in this session.")
            return
        }
        toggle.autoModeEnabled = !toggle.autoModeEnabled
        output("Auto mode: ${if (toggle.autoModeEnabled) "on" else "off"}")
        if (toggle.autoModeEnabled && askProfile != null) {
            output("Note: profile $askProfile is set to ask before writes; /auto overrides that for this session.")
        }
    }

    private fun renderMemoryView(v: MemoryView): String {
        val m = v.metadata
        return "[${v.id}] (${m["room"]}, sal ${m["salience"]}, pri ${m["priority"]}, ${m["ageDays"]}d, " +
            "${m["sensitivity"]}, ${m["state"]}) ${v.text}"
    }

    private fun handleMemory(palace: JanesPalace, arg: String?) {
        val parts = (arg ?: "list").trim().ifEmpty { "list" }.split(" ", limit = 2)
        val sub = parts[0].lowercase()
        val subArg = parts.getOrNull(1)?.trim()
        when (sub) {
            "list" -> {
                // /memory list [room] [--provenance=X] [--source=Y] — the bare-room form predates
                // the flags and must keep working, so the room is simply the first non-flag token.
                val tokens = subArg?.split(" ")?.filter { it.isNotBlank() } ?: emptyList()
                val views = palace.browse(BrowseFilter(
                    room = tokens.firstOrNull { !it.startsWith("--") },
                    provenance = tokens.firstOrNull { it.startsWith("--provenance=") }?.substringAfter("="),
                    sourceSessionId = tokens.firstOrNull { it.startsWith("--source=") }?.substringAfter("=")
                ))
                if (views.isEmpty()) output("(no memories)") else views.forEach { output(renderMemoryView(it)) }
            }
            "show" -> {
                if (subArg.isNullOrEmpty()) { output("Usage: /memory show <id>"); return }
                val v = palace.browse(BrowseFilter(includeHidden = true)).firstOrNull { it.id == subArg }
                if (v == null) output("Not found: $subArg")
                else {
                    output(renderMemoryView(v))
                    v.metadata.forEach { (k, value) -> output("  $k = $value") }
                }
            }
            "threads" -> {
                val threads = palace.threads()
                if (threads.isEmpty()) output("(no threads)")
                else threads.forEach { (label, texts) -> output("[$label] " + texts.joinToString(" -> ")) }
            }
            "profile" -> {
                val actionParts = subArg?.split(" ", limit = 3)
                when (actionParts?.getOrNull(0)) {
                    null -> {
                        val views = palace.profileView()
                        if (views.isEmpty()) output("(empty profile)")
                        else views.forEach { output("${it.path} = ${it.value} (%.2f)".format(it.confidence)) }
                    }
                    "confirm" -> {
                        val p = actionParts.getOrNull(1)
                        if (p == null) output("Usage: /memory profile confirm <path>")
                        else output(if (palace.updateProfile(ProfileAction.Confirm(p))) "Confirmed." else "No such attribute.")
                    }
                    "correct" -> {
                        val p = actionParts.getOrNull(1)
                        val v = actionParts.getOrNull(2)
                        if (p == null || v == null) output("Usage: /memory profile correct <path> <value>")
                        else output(if (palace.updateProfile(ProfileAction.Correct(p, v))) "Corrected." else "No such attribute.")
                    }
                    "delete" -> {
                        val p = actionParts.getOrNull(1)
                        if (p == null) output("Usage: /memory profile delete <path>")
                        else output(if (palace.updateProfile(ProfileAction.Delete(p))) "Deleted." else "No such attribute.")
                    }
                    else -> output("Unknown action: ${actionParts[0]} (use confirm|correct|delete)")
                }
            }
            "why" -> output(palace.explainLastRecall() ?: "(no recall recorded yet)")
            else -> output("Unknown /memory subcommand: $sub  Available: list show threads profile why")
        }
    }
}
