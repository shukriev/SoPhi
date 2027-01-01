package dev.sophi.schedule.tools

import dev.sophi.core.agent.plan.StopCondition
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.RuleVerdict
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.fenceAsData
import dev.sophi.core.tools.oneLine
import dev.sophi.schedule.engine.PAGE_CHANGED
import dev.sophi.schedule.engine.checkStatus
import dev.sophi.schedule.engine.watchSnapshot
import dev.sophi.schedule.model.CronSchedules
import dev.sophi.schedule.model.Probe
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Threshold
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

private const val TOOL_NAME = "manage_scheduled_task"

@Serializable
private data class ManageTaskArgs(
    val action: String,
    val name: String? = null,
    val prompt: String? = null,
    @SerialName("trigger_type") val triggerType: String? = null,
    @SerialName("every_seconds") val everySeconds: Long? = null,
    @SerialName("at") val at: String? = null,
    @SerialName("cron_expression") val cronExpression: String? = null,
    val mode: String? = null,
    @SerialName("stop_condition_type") val stopConditionType: String? = null,
    @SerialName("shell_command") val shellCommand: String? = null,
    @SerialName("max_iterations") val maxIterations: Int? = null,
    @SerialName("tool_grants") val toolGrants: List<String>? = null,
    @SerialName("task_id") val taskId: String? = null,
    val url: String? = null,
    @SerialName("mcp_servers") val mcpServers: List<String>? = null,
    @SerialName("check_type") val checkType: String? = null,
    val target: String? = null,
    val pattern: String? = null,
    @SerialName("alert_when") val alertWhen: String? = null,
    @SerialName("confirm_runs") val confirmRuns: Int? = null,
    val cwd: String? = null,
    @SerialName("alert_via") val alertVia: List<String>? = null,
    val explain: Boolean? = null,
    val runbook: String? = null,
    @SerialName("save_report") val saveReport: Boolean? = null,
) {
    /** Tool grants, a watch's unattended fetches, and a webhook (a door anyone with the secret can open) need the user's approval. */
    val grantingPower get() = action in setOf("create", "update") && (toolGrants?.isNotEmpty() == true || triggerType == "webhook") || action == "create" && mode == "watch" ||
        action == "update" && url != null || action == "create" && mode == "check" ||
        action == "update" && (checkType != null || target != null || pattern != null || cwd != null || runbook != null)
    /** The check-only fields this call sent, by their JSON names, so an error can name just those. */
    val checkFieldsSent get() = listOf("check_type" to checkType, "target" to target, "pattern" to pattern, "alert_when" to alertWhen,
        "confirm_runs" to confirmRuns, "cwd" to cwd, "alert_via" to alertVia, "explain" to explain, "runbook" to runbook)
        .filter { it.second != null }.map { it.first }
    val hasCheckFields get() = checkFieldsSent.isNotEmpty()
}

/** "x is" or "x, y are", and "it" or "them", for an error naming the fields sent. */
private fun fieldsAre(f: List<String>) = f.joinToString(", ") + if (f.size == 1) " is" else " are"
private fun itOrThem(f: List<String>) = if (f.size == 1) "it" else "them"

private const val ALERT_SETUP = "For telegram: sophi secret set alert-telegram-token (or SOPHI_ALERT_TELEGRAM_TOKEN) and alert-telegram-chat in /settings. " +
    "For discord: sophi secret set alert-discord-webhook (or SOPHI_ALERT_DISCORD_WEBHOOK). Or use hub."
private const val THRESHOLD_FORMS = "Use an operator and a number: '> 90', '>= 5', '< 1', '<= 0.5', '== 0' or '!= 0'."
private const val DEFAULT_TOKENS_PER_WINDOW = 20_000L
private const val DEFAULT_USD_PER_WINDOW = 0.10

private const val SUBJECT_WORD = 40

private const val NO_CHECK_GRANTS = "Error: checks take no tool_grants (the check type decides them)"

private const val NO_CHECK_MCP = "Error: checks take no mcp_servers (an explanation runs with no tools)"

private fun modeName(m: TaskMode) = when (m) {
    TaskMode.Recurring -> "recurring"; is TaskMode.Goal -> "goal"; is TaskMode.Watch -> "watch"; is TaskMode.Check -> "check"; is TaskMode.Flow -> "flow"
}

private fun impliedGrant(type: String) = if (type == "command") "bash" else CHECK_PROBE

private fun checkType(p: Probe) = when (p) { is Probe.Http -> "http"; is Probe.Command -> "command"; is Probe.LogScan -> "log" }

private const val HTTP_EQUALITY = "on an http check alert_when compares the response time in ms, and the status is checked already " +
    "(not 2xx is bad). Use '> 500' to alert on slow responses, or leave alert_when out."

/** [profile]: the chat's agent profile; tasks it creates carry it; updates leave an existing task's profile as it was. */
class ScheduleTaskTool(
    private val store: TaskStore,
    private val runLog: RunLog,
    private val alertChannelConfigured: (String) -> Boolean = { it == "hub" || it == "desktop" },
    private val defaultAlertVia: List<String> = listOf("hub"),
    private val modelPriced: () -> Boolean = { false },
    private val workingDir: Path = Path.of("").toAbsolutePath(),
    private val profile: String? = null,
) : Tool {
    override val name = TOOL_NAME
    override fun riskLevel(argumentsJson: String): RiskLevel {
        val args = runCatching { json.decodeFromString(ManageTaskArgs.serializer(), argumentsJson) }.getOrNull()
            ?: return RiskLevel.DESTRUCTIVE
        return if (args.grantingPower) RiskLevel.DESTRUCTIVE else RiskLevel.SAFE
    }
    /** Listing tasks or runs only reads; anything else (or unparseable) changes the schedule. The task's own calls are checked when it runs. */
    override fun effects(argumentsJson: String): Set<dev.sophi.core.tools.EffectKind> {
        val action = runCatching { json.decodeFromString(ManageTaskArgs.serializer(), argumentsJson).action }.getOrNull()
        return if (action == "list" || action == "runs") emptySet() else setOf(dev.sophi.core.tools.EffectKind.WRITES)
    }
    override fun ruleVerdict(argumentsJson: String): RuleVerdict {
        // Unparseable: execute() decodes the same type and throws before doing anything, so don't prompt —
        // let it fail with the parse error the model can act on. (riskLevel still fails closed; ADR-027.)
        val args = runCatching { json.decodeFromString(ManageTaskArgs.serializer(), argumentsJson) }.getOrNull()
            ?: return RuleVerdict.LOW_RISK
        return if (args.grantingPower) RuleVerdict.HIGH_RISK else RuleVerdict.LOW_RISK
    }
    /**
     * One subject naming what the call can do: `create check http`, `create recurring grants bash`, `update check http target`
     * (an update names the stored task's mode and check type). So "always allow" for one kind of call never covers a command
     * check, another mode, grants or a power-granting update. Making a command check, or changing what one runs or where,
     * is never always-allowed: the user confirms the exact command each time.
     */
    override fun permissionSubjects(argumentsJson: String): List<dev.sophi.core.permissions.PermissionSubject>? {
        val a = runCatching { json.decodeFromString(ManageTaskArgs.serializer(), argumentsJson) }.getOrNull() ?: return null
        val stored = if (a.action == "update") a.taskId?.let { store.get(it) } else null
        val storedType = (stored?.mode as? TaskMode.Check)?.let { checkType(it.probe) }
        val changed = if (a.action != "update") emptyList() else listOfNotNull(
            "url".takeIf { a.url != null }, "check_type".takeIf { a.checkType != null }, a.checkType, "target".takeIf { a.target != null },
            "pattern".takeIf { a.pattern != null }, "cwd".takeIf { a.cwd != null }, "runbook".takeIf { a.runbook != null })
        val runsCommand = a.action == "create" && a.mode == "check" && a.checkType == "command" ||
            a.action == "update" && (storedType == "command" || a.checkType == "command") && (a.target != null || a.cwd != null || a.checkType != null)
        fun named(label: String, names: List<String>?) = names?.takeIf { it.isNotEmpty() }?.let { listOf(label) + it.sorted() }.orEmpty()
        val words = (listOfNotNull(a.action, a.mode.takeIf { a.action == "create" }, a.checkType.takeIf { a.action == "create" },
            stored?.let { modeName(it.mode) }, storedType) + changed +
            named("grants", a.toolGrants) + named("mcp", a.mcpServers) +
            listOfNotNull("shell".takeIf { a.shellCommand != null || a.stopConditionType == "shell_check" })).map { oneLine(it) }
        // A cut word could make two calls read the same, so a cut subject is shown but never always-allowed.
        val cut = words.any { it.length > SUBJECT_WORD }
        return listOf(dev.sophi.core.permissions.PermissionSubject(words.joinToString(" ") { it.take(SUBJECT_WORD) }, allowable = !cut && !runsCommand))
    }
    override val description =
        "Create, list, update, pause, resume, or remove a scheduled or goal-based background task, " +
            "and inspect its run history (outcome + duration of each past run). " +
            "Recurring tasks fire on an interval with no stop condition (e.g. hourly monitoring). " +
            "Goal tasks repeat turns until an LLM-judged or shell-checked condition is met, up to max_iterations. " +
            "Watch tasks fetch url each run and notify only when its text changed. " +
            "For monitoring (a health URL, a log's error count, a number a command prints) use mode=check: it runs without a model and alerts only when the state changes. " +
            "For a relative time (\"tomorrow\", \"in an hour\"), call get_current_datetime before computing at; never guess it."
    override val parametersJson = """
        {"type":"object","properties":{
          "action":{"type":"string","enum":["create","list","update","pause","resume","remove","runs"]},
          "name":{"type":"string"},
          "prompt":{"type":"string","description":"What the agent does each run"},
          "trigger_type":{"type":"string","enum":["interval","once","cron","manual","webhook"],"description":"webhook: runs when a signed POST arrives; the body is given to the prompt as data"},
          "every_seconds":{"type":"integer","description":"Required when trigger_type=interval"},
          "at":{"type":"string","description":"ISO-8601 local, e.g. 2026-07-27T12:00:00; for trigger_type=once"},
          "cron_expression":{"type":"string","description":"Required when trigger_type=cron. 5-field Unix cron (minute hour day-of-month month day-of-week), e.g. \"0 9 * * *\" is 9am daily, local time."},
          "mode":{"type":"string","enum":["recurring","goal","watch","check"]},
          "check_type":{"type":"string","enum":["http","command","log"]},
          "target":{"type":"string","description":"URL, command or log file"},
          "pattern":{"type":"string","description":"log: regex; http: body substring"},
          "alert_when":{"type":"string","description":"e.g. > 90. http: latency ms; command: first number; log: matches"},
          "confirm_runs":{"type":"integer"},"cwd":{"type":"string","description":"dir for the command or a relative log"},
          "alert_via":{"type":"array","items":{"type":"string"},"description":"hub, desktop, discord, telegram"},
          "explain":{"type":"boolean"},"runbook":{"type":"string"},
          "save_report":{"type":"boolean","description":"save each run's answer as a report the user can find later"},
          "url":{"type":"string","description":"Required for mode=watch; on update, the watch's new page"},
          "stop_condition_type":{"type":"string","enum":["llm_judged","shell_check"],"description":"Required when mode=goal"},
          "shell_command":{"type":"string","description":"Required when stop_condition_type=shell_check"},
          "max_iterations":{"type":"integer","description":"Required when mode=goal"},
          "tool_grants":{"type":"array","items":{"type":"string"},"description":"Tools it may call unattended, e.g. fetch_url"},
          "mcp_servers":{"type":"array","items":{"type":"string"},"description":"MCP servers (accounts) its runs may use, e.g. github-work; if two fit, ask the user. Omit for all"},
          "task_id":{"type":"string","description":"Required for update, pause, resume, remove; optional filter for runs"}
        },"required":["action"]}
    """.trimIndent()

    private val json = Json { ignoreUnknownKeys = true }

    private fun parseLocalDateTime(s: String): Long? =
        runCatching { LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()

    override suspend fun execute(argumentsJson: String): String {
        val args = json.decodeFromString(ManageTaskArgs.serializer(), argumentsJson)
        if (args.everySeconds != null && args.everySeconds <= 0) return "Error: 'every_seconds' must be positive"
        return when (args.action) {
            "create" -> create(args)
            "list" -> list()
            "update" -> update(args)
            "pause" -> setEnabled(args, false)
            "resume" -> setEnabled(args, true)
            "remove" -> remove(args)
            "runs" -> runs(args)
            else -> "Error: unknown action '${args.action}'. Expected create, list, update, pause, resume, remove, or runs."
        }
    }

    private fun create(args: ManageTaskArgs): String =
        (try { createTask(args) } catch (e: IllegalArgumentException) { "Error: ${e.message}" })
            .let { r -> if (r.startsWith("Error:") && looksOnce(args)) "${r.trimEnd('.')}. ${onceExample(args)}" else r }

    private fun looksOnce(args: ManageTaskArgs) = args.triggerType == "once" || args.mode == "once"

    /** The whole right call, from the model's own values: a small model fixes one named mistake per try (model check run 10). */
    private fun onceExample(args: ManageTaskArgs): String {
        fun q(s: String) = Json.encodeToString(String.serializer(), oneLine(s).take(200))
        val at = listOfNotNull(args.at, args.target).firstOrNull { parseLocalDateTime(it) != null } ?: "YYYY-MM-DDTHH:MM:SS"
        return """A one-time reminder is {"action":"create","name":${q(args.name ?: "Pay the rent")},"prompt":${q(args.prompt ?: "Remind the user to pay the rent.")},"trigger_type":"once","at":${q(at)}} with nothing else."""
    }

    private fun checkCwd(p: String): String = resolvePath(p, workingDir).also {
        require(Files.isDirectory(Path.of(it))) { "'cwd' is not an existing directory: ${oneLine(it).take(200)}" }
    }

    /** A command check made (or turned into one) with no cwd runs in [workingDir], checked like an explicit cwd. */
    private fun defaultCwd(args: ManageTaskArgs): String? = if (args.checkType == "command") checkCwd(workingDir.toString()) else null

    /** Resolves [p] (`~` = home, relative = against [base]) to an absolute path. */
    private fun resolvePath(p: String, base: Path): String =
        base.resolve(if (p == "~" || p.startsWith("~/")) System.getProperty("user.home") + p.drop(1) else p).normalize().toString()

    private fun checkAlertVia(via: List<String>): List<String> {
        val names = via.map { it.trim().lowercase() }.distinct()
        require(names.isNotEmpty()) { "'alert_via' is empty" }
        names.firstOrNull { !alertChannelConfigured(it) }?.let {
            throw IllegalArgumentException("alert channel '${oneLine(it).take(40)}' isn't set up. $ALERT_SETUP")
        }
        return names
    }

    /** The probe from the args, falling back to [current]'s parts on update. Throws IllegalArgumentException with the model-readable reason. */
    private fun buildCheck(args: ManageTaskArgs, current: TaskMode.Check?, cwd: String? = null): TaskMode.Check? {
        val cur = current?.probe
        val curType = cur?.let(::checkType)
        val type = args.checkType ?: curType ?: return null
        // Same type: copy() the current probe so hand-edited fields (maxLatencyMs, lastLines) survive an update.
        // A new type keeps nothing of the old probe: a log path is not a command, a body substring is not a regex.
        val keep = type == curType
        val old = cur?.takeIf { keep }
        require(old != null || args.target != null) { if (cur == null) "'target' is required for mode=check" else "changing check_type needs a new 'target'" }
        val target = args.target ?: when (old) { is Probe.Http -> old.url; is Probe.Command -> old.command; is Probe.LogScan -> old.file; null -> null }
        require(!target.isNullOrBlank()) { "'target' is required for mode=check" }
        val pattern = args.pattern ?: when (old) { is Probe.LogScan -> old.pattern; is Probe.Http -> old.contains; else -> null }
        val probe = when (type) {
            "http" -> {
                require(target.startsWith("http://") || target.startsWith("https://")) { "'target' must be an http(s) URL" }
                if (keep) (cur as Probe.Http).copy(url = target, contains = pattern) else Probe.Http(target, contains = pattern)
            }
            "command" -> {
                // A data file run as a command exits 126 on every run; the model meant to read it.
                val asFile = runCatching { Path.of(resolvePath(target.trim(), cwd?.let { Path.of(it) } ?: workingDir)) }.getOrNull()
                require(asFile == null || !Files.isRegularFile(asFile) || Files.isExecutable(asFile)) {
                    val t = target.trim().let { if (it.any(Char::isWhitespace)) "'$it'" else it }
                    "'target' is a file, not a command. To check the number in it, use \"cat ${oneLine(t).take(1000)}\"."
                }
                Probe.Command(target)
            }
            "log" -> {
                require(!pattern.isNullOrBlank()) { "'pattern' (a regex) is required for check_type=log" }
                runCatching { Regex(pattern) }.onFailure { throw IllegalArgumentException("invalid regex '${oneLine(pattern).take(80)}': ${oneLine(it.message ?: "")}") }
                // A relative log path is fixed here, once, against the task's cwd (the run only resolves a hand-edited relative one).
                val file = resolvePath(target, cwd?.let { Path.of(it) } ?: workingDir)
                if (keep) (cur as Probe.LogScan).copy(file = file, pattern = pattern) else Probe.LogScan(file, pattern)
            }
            else -> throw IllegalArgumentException("'check_type' must be http, command or log")
        }
        val whenStr = args.alertWhen
        val threshold = if (whenStr != null) Threshold.parse(whenStr)
            ?: throw IllegalArgumentException("invalid alert_when '${oneLine(whenStr).take(40)}'. $THRESHOLD_FORMS")
        else current?.alertWhen?.takeIf { keep } ?: Threshold(">", 0.0).takeIf { type == "log" }
        require(type != "http" || whenStr == null || threshold?.op !in setOf("==", "!=")) { HTTP_EQUALITY }
        val confirm = args.confirmRuns ?: current?.confirmRuns ?: 1
        require(confirm >= 1) { "'confirm_runs' must be at least 1" }
        return TaskMode.Check(probe, threshold, confirm, args.explain ?: current?.explain ?: true, args.runbook ?: current?.runbook)
    }

    /** An unknown [mode] named before anything else: a small model sends trigger words (once, interval) as a mode. */
    private fun badMode(mode: String?): String? = when {
        mode == null || mode in MODES -> null
        mode in TRIGGER_TYPES -> "$MODE_ERROR. '$mode' is a trigger_type: set trigger_type=$mode and leave mode out."
        else -> MODE_ERROR
    }

    private fun createTask(args: ManageTaskArgs): String {
        val name = args.name ?: return "Error: 'name' is required for action=create"
        badMode(args.mode)?.let { return it }
        if (args.mode != "check" && args.hasCheckFields) return args.checkFieldsSent.let { f ->
            "Error: ${fieldsAre(f)} for mode=check only. Leave ${itOrThem(f)} out" + (args.mode?.let { " for mode=${oneLine(it).take(20)}." } ?: ".")
        }
        if (args.mode == "check" && !args.toolGrants.isNullOrEmpty()) return NO_CHECK_GRANTS
        if (args.mode == "check" && args.mcpServers != null) return NO_CHECK_MCP
        // A command check with no cwd runs where it was made, so a chat `/schedule run` and the scheduler read the same.
        val cwd = if (args.mode == "check") args.cwd?.let { checkCwd(it) } ?: defaultCwd(args) else null
        val prompt = args.prompt ?: (if (args.mode == "watch") "Watch ${args.url} for changes" else null)
            ?: (if (args.mode == "check") "Check ${oneLine(args.target.orEmpty()).take(200)}" else null)
            ?: return "Error: 'prompt' is required for action=create"
        val trigger = when (args.triggerType) {
            "interval" -> args.everySeconds?.let { Trigger.Interval(it) }
                ?: return "Error: 'every_seconds' is required for trigger_type=interval"
            "once" -> {
                val atStr = args.at ?: return "Error: 'at' is required for trigger_type=once"
                val atMs = parseLocalDateTime(atStr)
                    ?: return "Error: invalid 'at' datetime '$atStr', expected ISO-8601 like 2026-07-27T12:00:00"
                Trigger.Once(atMs)
            }
            "cron" -> args.cronExpression?.let { expr ->
                CronSchedules.validate(expr)?.let { error -> return "Error: invalid cron expression: $error" }
                Trigger.Cron(expr)
            } ?: return "Error: 'cron_expression' is required for trigger_type=cron"
            "manual" -> Trigger.Manual
            "webhook" -> Trigger.Webhook()
            else -> return "Error: 'trigger_type' must be interval, once, cron, manual, or webhook"
        }
        // No mode is a plain run (the schema leaves it optional, and the mode errors say to leave it out).
        val mode = when (args.mode ?: "recurring") {
            "recurring" -> TaskMode.Recurring
            "goal" -> {
                val maxIterations = args.maxIterations
                    ?: return "Error: 'max_iterations' is required for mode=goal"
                val stopCondition = when (args.stopConditionType) {
                    "llm_judged" -> StopCondition.LlmJudged
                    "shell_check" -> args.shellCommand?.let { StopCondition.ShellCheck(it) }
                        ?: return "Error: 'shell_command' is required for stop_condition_type=shell_check"
                    else -> return "Error: 'stop_condition_type' must be llm_judged or shell_check"
                }
                TaskMode.Goal(stopCondition, maxIterations)
            }
            "watch" -> {
                val url = args.url ?: return "Error: 'url' is required for mode=watch"
                if (!url.startsWith("http://") && !url.startsWith("https://")) return "Error: 'url' must be an http(s) URL"
                TaskMode.Watch(url)
            }
            "check" -> buildCheck(args, null, cwd) ?: return "Error: 'check_type' must be http, command or log"
            else -> return MODE_ERROR
        }
        val check = mode as? TaskMode.Check
        val via = if (check != null) checkAlertVia(args.alertVia ?: defaultAlertVia) else null
        val task = try { store.add(
            ScheduledTask(
                name = name,
                trigger = trigger,
                mode = mode,
                prompt = prompt,
                toolGrants = args.toolGrants.orEmpty().toSet() + listOfNotNull("fetch_url".takeIf { mode is TaskMode.Watch },
                    check?.let { impliedGrant(if (it.probe is Probe.Command) "command" else "http") }),
                mcpServers = args.mcpServers?.toSet(),
                cwd = cwd,
                alertVia = via ?: listOf("hub"),
                maxTokensPerWindow = if (check != null) DEFAULT_TOKENS_PER_WINDOW else null,
                maxUsdPerWindow = if (check != null) DEFAULT_USD_PER_WINDOW.takeIf { modelPriced() } else null,
                saveReport = args.saveReport == true,
                profile = profile,
            )
        ) } catch (e: IllegalArgumentException) { return "Error: ${e.message}" }
        val url = if (trigger is Trigger.Webhook) ". Its URL and signing secret: run `sophi schedule webhook-url ${task.id}` (the secret is never shown here)" else ""
        return "Created task ${task.id} (${oneLine(task.name)})$url"
    }

    private fun update(args: ManageTaskArgs): String = try { updateTask(args) } catch (e: IllegalArgumentException) { "Error: ${e.message}" }

    private fun updateTask(args: ManageTaskArgs): String {
        val id = args.taskId ?: return "Error: 'task_id' is required for action=update"
        val current = store.get(id) ?: return "Error: no task found with id $id"
        val curCheck = current.mode as? TaskMode.Check
        if (curCheck == null && args.hasCheckFields) return args.checkFieldsSent.let { f ->
            "Error: ${f.joinToString(", ")} change only a mode=check task. Leave ${itOrThem(f)} out."
        }
        if (args.mode != null && args.mode != modeName(current.mode)) return "Error: an update can't change a task's mode"
        if (curCheck != null && !args.toolGrants.isNullOrEmpty()) return NO_CHECK_GRANTS
        if (curCheck != null && args.mcpServers != null) return NO_CHECK_MCP
        val newCwd = args.cwd?.let { checkCwd(it) } ?: if (curCheck != null && current.cwd == null) defaultCwd(args) else null
        val newCheck = curCheck?.let { buildCheck(args, it, newCwd ?: current.cwd) }
        val newVia = args.alertVia?.let { checkAlertVia(it) }
        val newUrl = args.url?.also { url ->
            if (current.mode !is TaskMode.Watch) return "Error: 'url' can change only a watch task"
            if (!url.startsWith("http://") && !url.startsWith("https://")) return "Error: 'url' must be an http(s) URL"
        }

        val newTrigger: Trigger? = when (args.triggerType) {
            null -> null
            "interval" -> args.everySeconds?.let { Trigger.Interval(it) }
                ?: return "Error: 'every_seconds' is required when trigger_type=interval"
            "once" -> {
                val atStr = args.at ?: return "Error: 'at' is required when trigger_type=once"
                val atMs = parseLocalDateTime(atStr)
                    ?: return "Error: invalid 'at' datetime '$atStr', expected ISO-8601 like 2026-07-27T12:00:00"
                Trigger.Once(atMs)
            }
            "cron" -> args.cronExpression?.let { expr ->
                CronSchedules.validate(expr)?.let { error -> return "Error: invalid cron expression: $error" }
                Trigger.Cron(expr)
            } ?: return "Error: 'cron_expression' is required when trigger_type=cron"
            "manual" -> Trigger.Manual
            "webhook" -> current.trigger as? Trigger.Webhook ?: Trigger.Webhook()
            else -> return "Error: 'trigger_type' must be interval, once, cron, manual, or webhook"
        }

        fun typeOf(m: TaskMode.Check) = if (m.probe is Probe.Command) "command" else "http"
        val updated = try { store.update(id) { task ->
            val grants = (args.toolGrants?.toSet() ?: task.toolGrants).let { g ->
                if (newCheck != null && typeOf(newCheck) != typeOf(curCheck!!)) g - impliedGrant(typeOf(curCheck)) + impliedGrant(typeOf(newCheck)) else g
            }
            task.copy(
                cwd = newCwd ?: task.cwd,
                alertVia = newVia ?: task.alertVia,
                name = args.name ?: task.name,
                prompt = args.prompt ?: task.prompt,
                trigger = newTrigger ?: task.trigger,
                toolGrants = grants + listOfNotNull("fetch_url".takeIf { newUrl != null }),
                mode = newUrl?.let { TaskMode.Watch(it) } ?: newCheck ?: task.mode,
                mcpServers = args.mcpServers?.toSet() ?: task.mcpServers,
                saveReport = args.saveReport ?: task.saveReport,
                // An update never changes a task's profile: only tasks made in a profiled chat carry it.
            )
        } } catch (e: IllegalArgumentException) { return "Error: ${e.message}" }
        // The new page compared with the old one's snapshot would report a bogus change: its first check starts fresh.
        if (updated && newUrl != null && newUrl != (current.mode as TaskMode.Watch).url) {
            Files.deleteIfExists(watchSnapshot(runLog, id))
        }
        return if (updated) "Updated $id" else "Error: no task found with id $id"
    }

    private fun renderTrigger(trigger: Trigger): String = when (trigger) {
        is Trigger.Interval -> "every ${trigger.everySeconds}s"
        is Trigger.Once -> "once at epoch ${trigger.atMs}ms"
        is Trigger.Cron -> "cron '${trigger.expression}'"
        is Trigger.Manual -> "manual"
        is Trigger.Webhook -> "webhook"
    }

    private fun list(): String {
        val tasks = store.list()
        if (tasks.isEmpty()) return "No scheduled tasks."
        return tasks.joinToString("\n") {
            val state = if (it.enabled) "enabled" else it.pausedReason?.let { r -> "paused after repeated failures ($r)" } ?: "paused"
            "${it.id}  $state  ${oneLine(it.name)}  " +
                "(${it.mode::class.simpleName}, ${renderTrigger(it.trigger)})" +
                (checkStatus(it, runLog.forTask(it.id))?.let { st -> "  [${st.label()}]" } ?: "")
        }
    }

    private fun setEnabled(args: ManageTaskArgs, enabled: Boolean): String {
        val id = args.taskId ?: return "Error: 'task_id' is required for action=${args.action}"
        return if (store.setEnabled(id, enabled)) {
            "${if (enabled) "Resumed" else "Paused"} $id"
        } else {
            "Error: no task found with id $id"
        }
    }

    private fun remove(args: ManageTaskArgs): String {
        val id = args.taskId ?: return "Error: 'task_id' is required for action=remove"
        return if (store.remove(id)) "Removed $id" else "Error: no task found with id $id"
    }

    /** A watch's changed lines are the page's own text: the model reads them fenced, as data (runs logged before pageChange fenced them). */
    private fun pageFenced(summary: String): String =
        if (!summary.startsWith(PAGE_CHANGED) || '\n' !in summary || summary.substringAfter('\n').startsWith("<tool_data")) summary
        else summary.substringBefore('\n') + "\n" + fenceAsData("fetch_url", summary.substringAfter('\n'))

    private fun runs(args: ManageTaskArgs): String {
        val records = (args.taskId?.let { runLog.forTask(it) } ?: runLog.readAll()).takeLast(20)
        if (records.isEmpty()) return "No run history."
        return records.joinToString("\n") { r ->
            val durationSec = (r.finishedAtMs - r.startedAtMs) / 1000.0
            val why = when (val o = r.outcome) { is RunOutcome.Failed -> ": ${o.error}"; is RunOutcome.Skipped -> ": ${o.reason}"; else -> "" }
            "${r.taskId}  ${r.outcome::class.simpleName}$why  " +
                String.format(Locale.ROOT, "%.1fs", durationSec) + "  ${pageFenced(r.summary)}"
        }
    }
}

private val MODES = setOf("recurring", "goal", "watch", "check")
private val TRIGGER_TYPES = setOf("interval", "once", "cron", "manual", "webhook")
private const val MODE_ERROR = "Error: 'mode' must be recurring, goal, watch or check"
