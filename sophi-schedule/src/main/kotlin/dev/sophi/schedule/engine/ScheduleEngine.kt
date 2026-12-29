package dev.sophi.schedule.engine

import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PLAN_TOOL_SERVER_SEPARATOR
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.dryrun.PlanRecorder
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.dryrun.replayReport
import kotlin.coroutines.EmptyCoroutineContext
import dev.sophi.core.tools.DenialLimit

import dev.sophi.ai.api.BudgetExceededException
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.ModelUnavailableException
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.AgentDefinition
import dev.sophi.core.agent.stricterPlanFirst
import dev.sophi.core.agent.toolAllowedBy
import dev.sophi.core.agent.AgentLoop
import dev.sophi.core.agent.plan.LlmPlanCritic
import dev.sophi.core.agent.plan.LlmPlanner
import dev.sophi.core.agent.plan.LlmStepCritic
import dev.sophi.core.agent.plan.PlanFinalStatus
import dev.sophi.core.agent.plan.PlanLog
import dev.sophi.core.agent.plan.PlanRunner
import dev.sophi.core.agent.plan.PlanRunnerConfig
import dev.sophi.core.agent.plan.StepCritic
import dev.sophi.core.agent.plan.TreePlanner
import dev.sophi.core.audit.AuditSink
import dev.sophi.core.reports.ReportRun
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.runbook.RunbookCall
import dev.sophi.core.runbook.RunbookScope
import dev.sophi.core.runbook.RunbookStopped
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.session.SessionManager
import dev.sophi.core.session.InterruptedTurn
import dev.sophi.core.session.TurnMarker
import dev.sophi.core.session.claimInterrupted
import dev.sophi.core.session.ThisProcess
import dev.sophi.core.session.interruptedTurns
import dev.sophi.core.session.trackTurn
import dev.sophi.core.session.EntryRole
import dev.sophi.core.tools.TOOL_SEARCH_NAME
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.core.tools.loadedInHistory
import dev.sophi.core.tools.Unattended
import dev.sophi.core.tools.oneLine
import dev.sophi.extensions.HookContext
import dev.sophi.extensions.HookPoint
import dev.sophi.extensions.PluginRegistry
import dev.sophi.schedule.model.AlertEvent
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.Probe
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.sophi.schedule.tools.CHECK_PROBE
import dev.sophi.schedule.tools.CheckProbeTool
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Env kill switch for the ToT replan search — see [planSearchTemperatures] (ADR-024). */
internal const val TOT_SEARCH_ENABLED_ENV = "SOPHI_TOT_SEARCH_ENABLED"

/**
 * Candidate temperatures for TreePlanner's replan search (ADR-024, on probation). LlmPlanner is
 * deterministic at 0.0, so distinct temperatures are what make the k candidate tails actually
 * differ — TreePlanner has no diversity mechanism of its own.
 *
 * Setting SOPHI_TOT_SEARCH_ENABLED=false (or 0) collapses this to listOf(0.0), which TreePlanner
 * short-circuits on a single delegate — byte-identical pre-search behaviour at zero extra cost,
 * with no change needed inside TreePlanner. A feature on probation has to be killable without a
 * code deploy, and this is also how the A/B's baseline arm was run.
 *
 * Fails safe toward ON: only an explicit false/0 disables. A typo or stray value must not
 * silently switch off the very thing a probation review is measuring.
 *
 * [env] is injectable for testing only — System.getenv cannot be mutated in-process.
 */
internal fun planSearchTemperatures(env: (String) -> String? = System::getenv): List<Double> =
    if (env(TOT_SEARCH_ENABLED_ENV)?.lowercase() in setOf("false", "0")) listOf(0.0)
    else listOf(0.0, 0.7, 1.0)

/**
 * Scoring budget for TreePlanner's candidate tails. Deliberately far above LlmPlanCritic's 30s
 * default, which is too tight for this call: a local reasoning model measured 166s to emit a
 * single score (probe, 2026-08-16, qwen3.5:9b). That matters more here than for LlmStepCritic,
 * which shares the 30s default — StepCritic failing open degrades to a safe assumption, whereas
 * PlanCritic failing open makes every candidate tie at 1.0, so maxBy returns delegates[0] and
 * the search silently collapses to pre-search behavior while still paying for every extra
 * planner and critic call. A no-op that costs full price is the one outcome worth engineering
 * against.
 */
private val PLAN_CRITIC_TIMEOUT = 300.seconds

private val NO_TOOL_MATCH = Regex("^No tool matches \"(.*?)\"")

/** How long a flow task may run (several steps, each a turn) before the scheduler gives up on it. */
internal const val FLOW_TIMEOUT_MS = 1_800_000L

/** This many runs in a row failing with the same [causeKey] pause the task until the user resumes it. */
internal const val FAILURE_STREAK = 3

/** The line a run leaves when it made a pending plan; the briefing lists it under Needs you. */
internal fun planWaitingSummary(plan: ChangePlan): String =
    "Plan waiting for your approval: ${plan.steps.size} change${if (plan.steps.size == 1) "" else "s"} — sophi plans show ${plan.id}"

/**
 * "Fails the same way": the error's first line with every digit-bearing token (counts, ports,
 * durations, hex ids) collapsed, so "timed out after 300s" and "...120s" match.
 * ponytail: string normalisation, not a classifier; two different causes with the same first line merge.
 */
internal fun causeKey(error: String): String =
    error.lineSequence().first().lowercase().replace(Regex("[0-9a-f]*[0-9][0-9a-f]*"), "#").trim()

/** What a model run replies when it has nothing to tell the owner; [QUIET_INSTRUCTION] tells it so. */
const val NOTHING_TO_REPORT = "NOTHING_TO_REPORT"

/**
 * Put before a `saveReport` task's prompt. Not /research's web recipe: a task like "call my_day and plan my day"
 * has no sources to fetch, so its answer is saved with none (and so unverified).
 */
internal const val SCHEDULED_REPORT_INSTRUCTIONS = """This run's answer is kept as a report.
1. Do the task below.
2. Cite with [1], [2] only sources you read in this run (fetch_url, read_file, session_search).
3. An answer that comes from a tool like my_day cites nothing.
4. End by calling save_report once with title, body and sources: [{"n": 1, "ref": "<url or path>", "title": "<short name>"}], or sources: [] when you cite nothing.
5. If save_report says "not saved", fix exactly what it lists and call it again."""

/** Appended to every Recurring run's system prompt: without it the model can't know how to stay quiet. */
internal const val QUIET_INSTRUCTION = "This is a scheduled run: the owner is notified of your final reply. " +
    "If there is nothing worth telling them (the condition they asked about is not met, nothing changed), " +
    "reply with exactly $NOTHING_TO_REPORT and nothing else."

/** A goal run's final reply is its last step's: the planner has to write that step so it can stay quiet. */
internal const val GOAL_QUIET_CONTEXT = "This is a scheduled run: the owner is notified of the last step's reply. " +
    "Write the last step so that, if there is nothing worth telling them (the condition they asked about is not met, " +
    "nothing changed), it replies with exactly $NOTHING_TO_REPORT and nothing else."

/**
 * The run summary for [reply] when its first line is the quiet token, as local models actually write it (after a
 * `<think>` block, in bold or backticks, with a trailing period): [NOTHING_TO_REPORT], then any further lines kept
 * for the record. Null when the reply has something to say. `NO_RESCUE_NEEDED` is the older name (ADR-033/035).
 */
internal fun quietSummary(reply: String): String? {
    val answer = reply.substringAfterLast("</think>").trim()
    val first = answer.lineSequence().first().trim('*', '`', '"', '\'', '.', ' ').uppercase()
    if (first !in setOf(NOTHING_TO_REPORT, "NO_RESCUE_NEEDED")) return null
    return listOf(NOTHING_TO_REPORT, answer.substringAfter('\n', "").trim()).filter { it.isNotEmpty() }.joinToString("\n\n")
}

/**
 * A run with nothing to tell the owner (a model's [NOTHING_TO_REPORT], a watch's [WATCH_UNCHANGED], a check's [CHECK_STEADY]): logged, never
 * notified or briefed. Only a finished run can be quiet: an exhausted goal never verified its answer.
 */
fun RunRecord.isQuiet(): Boolean =
    (outcome == RunOutcome.Succeeded || outcome == RunOutcome.GoalMet) && summary.lineSequence().first() == NOTHING_TO_REPORT ||
        (outcome == RunOutcome.Succeeded && (summary.startsWith(WATCH_UNCHANGED) || summary.startsWith(CHECK_STEADY)))

class ScheduleEngine(
    private val taskStore: TaskStore,
    private val runLog: RunLog,
    private val provider: LLMProvider,
    private val fullRegistry: ToolRegistry,
    private val sessionManager: SessionManager,
    private val notifier: Notifier,
    private val model: String,
    /**
     * Total context window of [model], in tokens. Especially important for unattended runs:
     * nobody is watching to notice a turn that has run itself out of context.
     */
    private val contextWindowTokens: Int,
    private val agentDefinitions: List<AgentDefinition> = emptyList(),
    private val maxConcurrentTasks: Int = 4,
    /**
     * Hard wall-clock cap on one task's run (covers every iteration for Goal mode).
     * An unattended run has no one there to notice a hang and Ctrl-C it, so a stuck
     * LLM call must fail the run instead of blocking its semaphore slot forever.
     */
    private val taskTimeoutMs: Long = 300_000,
    /**
     * Max completion tokens per turn. Reasoning models' hidden chain-of-thought counts
     * against this budget — too low and the model can hit finish_reason=length before
     * ever emitting an answer or tool call.
     */
    private val maxTokens: Int = 4096,
    /** Applied to every task's [AgentConfig]; the caller builds the full text. */
    private val systemPrompt: String? = null,
    private val pluginRegistry: PluginRegistry? = null,
    /** false skips Goal-mode's step critic LLM call entirely — a HarnessConfig knob (Task 14+),
     *  defaulted on so no existing caller needs updating. */
    private val criticEnabled: Boolean = true,
    /** Persists every Goal-mode run's plan versions, or null to skip persistence entirely
     *  (matches every existing caller's behavior — no live observation here, only history:
     *  scheduled runs use allowParallelSteps = true, which the chat path's live-attachment
     *  logic doesn't support). */
    private val planLog: PlanLog? = null,
    /** Where each task's tool calls are audited, or null to skip auditing. */
    private val audit: AuditSink? = null,
    /** Null inherits no rules: an unattended run outside a turn enforces nothing unless the host passes them. */
    private val permissions: dev.sophi.core.permissions.PermissionRules? = null,
    /** Replays an approved change plan (a task's [ScheduledTask.changePlanId]); null = this scheduler can't. */
    private val runChangePlan: (suspend (planId: String) -> ChangePlan)? = null,
    /** Prepares a runbook to a pending plan ([ScheduledTask.runbook], or a firing check's); never approved, never replayed here. Null = this scheduler can't. */
    private val prepareRunbook: (suspend (RunbookCall, RunbookScope, sessionId: String) -> ChangePlan)? = null,
    /** The newest pending plan [runbook] prepared for [taskId] ([ScheduledTask.runbook] or a check's), or null; stops a re-fire piling up plans. */
    private val waitingRunbookPlan: ((taskId: String, runbook: String) -> ChangePlan?)? = null,
    /** Plan-first for model runs: changes are recorded into a pending plan ([savePendingPlan]) instead of made. */
    private val planFirst: PlanFirst = PlanFirst.OFF,
    private val trustReadOnlyHints: Boolean = true,
    private val savePendingPlan: ((ChangePlan) -> Unit)? = null,
    /** Snapshots the workspace before a round that changes files, so a scheduled run can be undone like a chat turn. */
    private val checkpoints: dev.sophi.core.undo.CheckpointStore? = null,
    /** Runs a firing check's runbook, prepared to a pending plan, and returns a one-line result; null = this scheduler can't. */
    private val runRunbook: (suspend (name: String, task: ScheduledTask, reading: CheckReading) -> String)? = null,
    /** Cap on the one explanation call; a plain parameter so a test can shorten it. */
    private val explainTimeout: Duration = 60.seconds,
    /** Cap on the runbook; a hung one must not hold the alert back. */
    private val runbookTimeout: Duration = 60.seconds,
    /** Dollars for one request's usage, for a task's [ScheduledTask.maxUsdPerWindow]; null = never priced (a local model). */
    private val price: ((model: String, usage: TokenUsage) -> Double)? = null,
    /** Where a task's [ScheduledTask.saveReport] runs keep their report; null = the flag does nothing. */
    private val reports: ReportStore? = null,
    /** Starts a flow's approved version and runs it until it waits or ends; returns a one-line summary. Null = no flows here. */
    private val runFlow: (suspend (flowId: String) -> String)? = null,
    /** Looks up a task's [ScheduledTask.profile], read at each run so an edit applies next run; null = no such profile. */
    private val profile: (String) -> AgentDefinition? = { null },
    /** The provider type this scheduler runs on (`local`, `claude`…); a profile naming another fails its run. Null = unknown. */
    private val providerName: String? = null,
) {
    @Volatile private var checkedInterrupted = false
    /** Shared by clock-due and webhook runs, so a burst of webhook calls can't run past [maxConcurrentTasks]. */
    private val slots = Semaphore(maxConcurrentTasks)

    suspend fun tickOnce(nowMs: Long = System.currentTimeMillis()): List<RunRecord> {
        // Before the due list: a resumed run records itself, so its task isn't also due and run from scratch.
        if (!checkedInterrupted) { checkedInterrupted = true; resumeInterrupted() }
        val due = taskStore.list().filter { it.enabled && it.nextRunAtMs != null && it.nextRunAtMs <= nowMs }
        return coroutineScope {
            due.map { task -> async { slots.withPermit { runTask(task) } } }.awaitAll()
        }
    }

    suspend fun runNow(taskId: String): RunRecord? {
        val task = taskStore.get(taskId) ?: return null
        return runTask(task)
    }

    /**
     * Runs this engine's scheduled turns that a dead process left interrupted (once per engine). Each is claimed
     * first ([claimInterrupted], under a file lock), so of two processes starting together only one takes it.
     * A crash loop (the process died within a minute of starting) or a run already resumed
     * [TurnMarker.MAX_RESUMES] times is not resumed: one Failed record says what to do, and the task waits
     * for its next slot. Others resume in their own session with the continuation message, which names the
     * call in flight for the model to check rather than run again.
     */
    private suspend fun resumeInterrupted() {
        val interrupted = runCatching { sessionManager.interruptedTurns() }.getOrDefault(emptyList())
        for (turn in interrupted) {
            val task = turn.marker.taskId?.let { taskStore.get(it) } ?: continue // chat turns, removed tasks: `sophi resume` lists them
            if (!task.enabled || task.pausedReason != null) continue
            val m = runCatching { sessionManager.claimInterrupted(turn.sessionId) { !it.noticed } }.getOrNull() ?: continue
            if (!m.crashLoop && m.resumable) {
                val claimed = m.copy(pid = ThisProcess.pid, processStartedAt = ThisProcess.startedAt)
                try { runTask(task, InterruptedTurn(turn.sessionId, m)) } finally {
                    // Still the claimed copy: runTask stopped before trackTurn (skipped, a missing MCP server, ...).
                    // Back to the dead owner, so it stays listed and its age still reads true.
                    runCatching { sessionManager.withTurnLock { if (sessionManager.turnMarker(turn.sessionId) == claimed) sessionManager.markTurn(turn.sessionId, m) } }
                }
                continue
            }
            val now = System.currentTimeMillis()
            val why = if (!m.resumable) "This run was ${TurnMarker.NOT_RESUMABLE_NOTE}. Check what it did, then " +
                "`sophi resume --forget ${turn.sessionId}` to drop it."
            else "SoPhi stopped within a minute of starting while this ran, so it was not resumed by itself. " +
                "Check what it did, then `sophi resume ${turn.sessionId}` to go on."
            val record = RunRecord(task.id, now, now, RunOutcome.Failed(why), "", sessionId = turn.sessionId)
            runLog.append(record)
            taskStore.recordRun(task.id, now) // not again at once: it may be what crashed
            sessionManager.markTurn(turn.sessionId, m.copy(noticed = true)) // the dead owner again: listed, not running
            notifier.notify(task, record)
        }
    }

    /**
     * One run of [taskId] started by a webhook (WebhookServer), waiting for a [maxConcurrentTasks] slot. [body] reaches
     * the model fenced, beside the prompt and never in it: hooks, memory and the saved session see only the owner's text.
     */
    suspend fun runWebhook(taskId: String, body: String): RunRecord? {
        val task = taskStore.get(taskId) ?: return null
        return slots.withPermit { runTask(task, outsideData = webhookData(body)) }
    }

    /** [outsideData] is fenced text from outside (a webhook body) for this run only; null for a clock or manual run. */
    private suspend fun runTask(task: ScheduledTask, resume: InterruptedTurn? = null, outsideData: String? = null): RunRecord {
        val startedAtMs = System.currentTimeMillis()
        var sessionId: String? = null
        // Read once per run: the budget, the check's state, the failure streak and the repeat-skip rule all come from it.
        val history = runLog.forTask(task.id)
        // One per run: concurrent runs never share a count.
        val tally = tallyFor(task, startedAtMs, history)
        val modelRun = task.changePlanId == null && (task.mode is TaskMode.Recurring || task.mode is TaskMode.Goal)
        val record = if (task.pausedReason != null) {
            RunRecord(task.id, startedAtMs, startedAtMs,
                RunOutcome.Skipped("paused after $FAILURE_STREAK failed runs: ${task.pausedReason} (resume the task to run it again)"), "")
        } else if (wallClockBudgetExceeded(task, startedAtMs, history)) {
            RunRecord(
                task.id, startedAtMs, System.currentTimeMillis(),
                RunOutcome.Skipped(
                    "wall-clock budget exceeded (${task.maxWallClockMsPerWindow}ms used within " +
                        "the trailing ${task.wallClockWindowMs}ms window)"
                ), ""
            )
        } else try {
            // A flow runs several steps; its own 200-step limit and each step's turn bound it, so it gets longer.
            withTimeout(if (task.mode is TaskMode.Flow) maxOf(taskTimeoutMs, FLOW_TIMEOUT_MS) else taskTimeoutMs) {
                (task.mode as? TaskMode.Flow)?.let { return@withTimeout fireFlow(task, it, startedAtMs) }
                val prof = task.profile?.let { n ->
                    profile(n) ?: error("profile '$n' of task '${task.name}' not found (sophi profile list)")
                }
                prof?.provider?.let { p ->
                    if (providerName != null && p != providerName) error("profile '${prof.name}' runs on $p, but scheduled runs use $providerName")
                }
                val model = prof?.model ?: model
                task.changePlanId?.let { return@withTimeout replayChangePlan(task, it, startedAtMs) }
                task.runbook?.let { return@withTimeout prepareFromRunbook(task, it, startedAtMs) }
                (task.mode as? TaskMode.Watch)?.let { return@withTimeout checkPage(task, it.url, startedAtMs, prof) }
                (task.mode as? TaskMode.Check)?.let { return@withTimeout runCheck(task, it, startedAtMs, tally, history) }
                tally.overCap()?.let { return@withTimeout RunRecord(task.id, startedAtMs, System.currentTimeMillis(),
                    RunOutcome.Skipped("$it${inWindow(task)}"), "") }
                task.mcpServers?.firstOrNull { s -> fullRegistry.names().none { it.startsWith(s + PLAN_TOOL_SERVER_SEPARATOR) } }?.let {
                    // ponytail: "no tools from it" = gone; a connected server that lists zero tools reads the same.
                    error("MCP server '$it' chosen for this task is not connected (removed from mcp.json, or signed out)")
                }
                val session = resume?.let { r -> runCatching { sessionManager.load(r.sessionId) }.getOrElse { AgentSession(r.sessionId, title = "schedule:${task.name}") } }
                    ?: sessionManager.create(title = "schedule:${task.name}").also { sessionManager.save(it) } // on disk, so a resume can load it
                val prompt = resume?.marker?.continuation() ?: task.prompt
                val planFirst = stricterPlanFirst(planFirst, prof?.planFirst)
                val recorder = if (planFirst != PlanFirst.OFF && savePendingPlan != null) PlanRecorder(planFirst, trustReadOnlyHints) else null
                sessionId = session.id
                val scopedRegistry = scopedRegistry(task, prof)
                val loop = loopFor(task, scopedRegistry, tally, prof)
                val config = AgentConfig(model = model, maxTokens = maxTokens,
                    systemPrompt = listOfNotNull(systemPrompt, prof?.systemPrompt?.takeIf { it.isNotBlank() }).joinToString("\n\n").ifEmpty { null })
                // Same collectContext path every interactive entry point already uses (SophiRuntime.
                // streamTurn, AgentController.configWithContext) — without this, scheduled tasks
                // (including the self-improvement orchestrator) ran with zero lesson/memory context.
                val keep = task.saveReport && reports != null
                val runPrompt = if (keep) "$SCHEDULED_REPORT_INSTRUCTIONS\n\n$prompt" else prompt
                val reportCtx = if (keep) ReportRun(task.id) else EmptyCoroutineContext
                val pluginContext = pluginRegistry?.collectContext(session.id, prompt) ?: emptyList()

                // Null unless a plan actually ran — see RunRecord.replans on why null and 0 must
                // stay distinguishable.
                var replans: Int? = null
                var decompositions: Int? = null
                var planId: String? = null

                // SessionIdContext scopes only the actual turn/plan-run call below — SubagentTool and
                // DecomposeGoalTool are the only readers, and everything else in this function (config
                // assembly, RunRecord building) has no use for it.
                // Nobody can approve a blocked call here, so the 3rd one stops the run (DenialLimit cancels this scope).
                var limit: DenialLimit? = null
                val ran = try {
                    // Marked on disk while it runs, like a chat turn: a crash leaves it for resumeInterrupted().
                    trackTurn(sessionManager, session.id, prompt, taskId = task.id) { track ->
                    coroutineScope { withContext(DenialLimit(coroutineContext.job).also { limit = it }) { when (val mode = task.mode) {
                    is TaskMode.Recurring -> {
                        val extra = pluginContext.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
                        val effectiveConfig = config.copy(systemPrompt = listOfNotNull(config.systemPrompt, extra, QUIET_INSTRUCTION,
                            dev.sophi.core.tools.DATA_FENCE_NOTE.takeIf { outsideData != null }).joinToString("\n\n"))
                        val result = withContext(SessionIdContext(session.id) + dev.sophi.core.session.UsageSource.SCHEDULE + dev.sophi.core.tools.Unattended + reportCtx + (recorder ?: EmptyCoroutineContext)) {
                            // The preamble rides on this request only; the session stores the task's prompt alone.
                            loop.turn(session, runPrompt, effectiveConfig, turnPreamble = outsideData) { track(it) }
                        }
                        // A turn the loop stopped for budget didn't finish: not a success (modelStop gives the reason).
                        val budgetStop = result.tip?.metadata?.get("stopReason") == dev.sophi.core.agent.TurnStopReason.BudgetExceeded.name
                        (if (budgetStop) RunOutcome.Skipped(result.tip?.content ?: "budget spent") else RunOutcome.Succeeded) to (result.tip?.content ?: "")
                    }
                    is TaskMode.Goal -> {
                        val planner = TreePlanner(
                            delegates = planSearchTemperatures().map {
                                LlmPlanner(tally, model, temperature = it)
                            },
                            critic = LlmPlanCritic(tally, model, timeout = PLAN_CRITIC_TIMEOUT)
                        )
                        val critic = if (criticEnabled) LlmStepCritic(tally, model) else StepCritic.ALWAYS_FULL_CONFIDENCE
                        // Scheduled runs are always unattended (DENY_ALL + per-task grants above),
                        // so overlapping confirmation prompts can never happen here — safe to
                        // parallelize independent plan steps (ADR-018).
                        val runnerConfig = PlanRunnerConfig(
                            model = model, maxTokens = maxTokens,
                            maxStepExecutions = mode.maxIterations, allowParallelSteps = true,
                            criticEnabled = criticEnabled
                        )
                        val runner = PlanRunner(loop, sessionManager, tally, planner, critic, runnerConfig, planLog = planLog)
                        val result = withContext(SessionIdContext(session.id) + dev.sophi.core.session.UsageSource.SCHEDULE + dev.sophi.core.tools.Unattended + reportCtx + (recorder ?: EmptyCoroutineContext)) {
                            // ponytail: a goal run isn't tracked per tool call; a resume restarts the goal with the continuation.
                            runner.run(session.id, runPrompt, mode.stopCondition, context = pluginContext + GOAL_QUIET_CONTEXT +
                                listOfNotNull(outsideData?.let { "${dev.sophi.core.tools.DATA_FENCE_NOTE}\n$it" }))
                        }
                        replans = result.replans.size
                        decompositions = result.decompositions.size
                        planId = result.planId
                        (if (result.finalStatus == PlanFinalStatus.Met) RunOutcome.GoalMet else RunOutcome.GoalExhausted) to
                            result.finalOutput
                    }
                    is TaskMode.Watch -> error("watch runs return before a session is created")
                    is TaskMode.Check -> error("check runs return before a session is created")
                    is TaskMode.Flow -> error("flow runs return before a session is created")
                } } } }
                } catch (e: CancellationException) {
                    if (limit?.tripped != true) throw e
                    null
                }
                // Planners, critics and the plan runner swallow model errors, so what stopped the model comes from the tally;
                // never over a real success (a fail-open critic refused after a met shell check).
                val (outcome, ranSummary) = modelStop(task, tally)?.takeIf { ran?.first != RunOutcome.GoalMet && ran?.first != RunOutcome.Succeeded }?.let { it to "" }
                    ?: limit?.takeIf { it.tripped }?.reason()?.let { RunOutcome.Failed(it) to it } ?: ran!!
                val pending = recorder?.takeIf { it.steps.isNotEmpty() }?.toPlan(task.prompt, session.id)
                    ?.also { savePendingPlan?.invoke(it) }
                // The model's own report (this task, this session), else (a finished run with news) an unverified one from the reply.
                val report = reports?.takeIf { keep }?.let { store ->
                    // a folder that can't be listed must not fail a good run: it just keeps its reply
                    runCatching { store.since(startedAtMs) }.onFailure { if (it is CancellationException) throw it }.getOrDefault(emptyList())
                        .firstOrNull { it.taskId == task.id && it.sessionId == session.id }
                        ?: if ((outcome == RunOutcome.Succeeded || outcome == RunOutcome.GoalMet || outcome == RunOutcome.GoalExhausted) &&
                            quietSummary(ranSummary) == null && ranSummary.isNotBlank()) {
                            val day = java.time.Instant.ofEpochMilli(startedAtMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
                            val title = "${task.name} \u2014 $day" + if (outcome == RunOutcome.GoalExhausted) " (goal not met)" else ""
                            // a stray reasoning prefix is dropped, as quietSummary drops it
                            runCatching { store.save(title, "schedule", ranSummary.substringAfterLast("</think>").trim(), emptyList(), session.id, model, task.id, verified = false) }.getOrNull()
                        } else null
                }
                // A run that kept a report is news even if the model then said NOTHING_TO_REPORT: the first line isn't the quiet token.
                val summary = listOfNotNull(report?.let { "Report saved: sophi reports show ${it.id}" }, pending?.let {
                    planWaitingSummary(it)
                } ?: ranSummary.takeIf { outcome is RunOutcome.Failed } ?: quietSummary(ranSummary) ?: ranSummary).joinToString("\n")
                runCatching {
                    pluginRegistry?.dispatch(
                        HookPoint.AFTER_TURN,
                        HookContext(sessionId = session.id, userInput = task.prompt, assistantReply = summary)
                    )
                }
                val entries = session.branch()
                val searches = entries.filter { it.role == EntryRole.TOOL_RESULT && it.metadata["toolName"] == TOOL_SEARCH_NAME }
                val misses = searches.mapNotNull { NO_TOOL_MATCH.find(it.content)?.groupValues?.get(1) }
                val lastTool = entries.lastOrNull { it.role == EntryRole.TOOL_RESULT }?.metadata?.get("toolName")
                if (outcome == RunOutcome.Succeeded || outcome == RunOutcome.GoalMet) {
                    // preloaded tools leave no trace in history, so keep them; drop names the registry no longer holds back
                    val loaded = (task.loadedTools + loadedInHistory(entries, scopedRegistry)).distinct().filter(scopedRegistry::isDeferred)
                    if (loaded != task.loadedTools) taskStore.update(task.id) { it.copy(loadedTools = loaded) }
                }
                RunRecord(
                    task.id, startedAtMs, System.currentTimeMillis(), outcome, summary,
                    replans = replans, decompositions = decompositions, sessionId = sessionId, planId = planId,
                    pendingPlanId = pending?.id, toolSearchMisses = misses,
                    endedAfterSearch = lastTool == TOOL_SEARCH_NAME
                )
            }
        } catch (e: TimeoutCancellationException) {
            // a runbook's save is NonCancellable: a timeout during it can leave a plan, which is news, not a failure
            val saved = task.runbook?.let { waitingRunbookPlan?.invoke(task.id, it.name) }
            if (saved != null) RunRecord(task.id, startedAtMs, System.currentTimeMillis(), RunOutcome.Succeeded, planWaitingSummary(saved), pendingPlanId = saved.id)
            else RunRecord(task.id, startedAtMs, System.currentTimeMillis(),
                RunOutcome.Failed("timed out after ${taskTimeoutMs / 1000}s"), "", sessionId = sessionId)
        } catch (e: CancellationException) {
            // A real cancellation (shutdown, the caller cancelling) propagates; a stray one thrown by a tool still becomes a Failed run.
            currentCoroutineContext().ensureActive()
            RunRecord(task.id, startedAtMs, System.currentTimeMillis(), RunOutcome.Failed(e.message ?: "cancelled"), "", sessionId = sessionId)
        } catch (e: Exception) {
            val stop = (if (modelRun) modelStop(task, tally) else null) ?: generateSequence<Throwable>(e) { it.cause }.take(10).firstNotNullOfOrNull {
                when (it) {
                    is ModelUnavailableException -> RunOutcome.Skipped("no model server: ${it.message}")
                    is BudgetExceededException -> RunOutcome.Skipped("token budget spent mid-run: ${it.message}")
                    else -> null
                }
            }
            RunRecord(task.id, startedAtMs, System.currentTimeMillis(),
                stop ?: RunOutcome.Failed(e.message ?: "unknown error"), "", sessionId = sessionId)
        }

        // A task blocked by a rule stays blocked every run: say so on the first skip in a row only. A pending plan is always news.
        val repeatSkip = record.outcome is RunOutcome.Skipped && record.pendingPlanId == null &&
            history.lastOrNull()?.outcome is RunOutcome.Skipped
        val pauseFor = (record.outcome as? RunOutcome.Failed)?.error?.takeIf { failingTheSameWay(history, it) }
            ?.lineSequence()?.first()
        val logged = (if (pauseFor == null) record else record.copy(summary = listOf(record.summary,
            "Paused: $FAILURE_STREAK runs in a row failed the same way. Fix the cause, then resume the task.").filter { it.isNotBlank() }.joinToString("\n")))
            .copy(tokens = tally.tokens, costUsd = tally.costUsd)
        runLog.append(logged)
        taskStore.recordRun(task.id, logged.finishedAtMs)
        if (pauseFor != null) taskStore.update(task.id) { it.copy(enabled = false, pausedReason = pauseFor) }
        // a plan this task already told the owner about (a runbook run that found it still pending) is logged, not announced again
        val repeatPlan = logged.pendingPlanId != null && history.any { it.pendingPlanId == logged.pendingPlanId }
        if (!repeatSkip && !repeatPlan && !logged.isQuiet()) notifier.notify(task, logged)
        return logged
    }

    /** True when this failure and the task's previous [FAILURE_STREAK]-1 non-skipped runs all failed with the same [causeKey]. */
    private fun failingTheSameWay(history: List<RunRecord>, error: String): Boolean {
        val previous = history.filter { it.outcome !is RunOutcome.Skipped }.takeLast(FAILURE_STREAK - 1)
        return previous.size == FAILURE_STREAK - 1 &&
            previous.all { (it.outcome as? RunOutcome.Failed)?.error?.let(::causeKey) == causeKey(error) }
    }

    /** The tools [task] may use: its subagent's allowed tools, only the connectors in its [ScheduledTask.mcpServers], and only [prof]'s tools. */
    private fun scopedRegistry(task: ScheduledTask, prof: AgentDefinition? = null): ToolRegistry = when (val type = task.subagentType) {
        null -> fullRegistry
        else -> {
            val def = agentDefinitions.find { it.name == type }
                ?: throw IllegalStateException(
                    "Scheduled task '${task.name}' (${task.id}) references unknown subagentType '$type'"
                )
            fullRegistry.subset(def.allowedTools)
        }
    }.let { r ->
        val servers = task.mcpServers ?: return@let r
        r.subset(r.names().filter { n -> PLAN_TOOL_SERVER_SEPARATOR !in n || servers.any { n.startsWith(it + PLAN_TOOL_SERVER_SEPARATOR) } })
    }.let { r -> prof?.takeIf { it.allowedTools.isNotEmpty() }?.let { p -> r.subset(r.names().filter { toolAllowedBy(p.allowedTools, it) }) } ?: r }

    /** What a runbook may touch for [task]: nobody is present, so its lookups are judged unattended and go through the task's own pipeline. */
    private fun runbookScope(task: ScheduledTask): RunbookScope {
        val scoped = scopedRegistry(task)
        return RunbookScope(scoped, taskRules(task, permissions), unattended = true) { t, a ->
            withContext(Unattended) {
                loopFor(task, scoped).callTool(AgentSession("schedule:${task.id}"), t, a)
            }
        }
    }

    /** A runbook run: lookups only, ending at a pending plan. The engine never approves or replays it. */
    private suspend fun prepareFromRunbook(task: ScheduledTask, call: RunbookCall, startedAtMs: Long): RunRecord {
        fun record(outcome: RunOutcome, summary: String = "", pending: String? = null) =
            RunRecord(task.id, startedAtMs, System.currentTimeMillis(), outcome, summary, pendingPlanId = pending)
        waitingRunbookPlan?.invoke(task.id, call.name)?.let { return record(RunOutcome.Succeeded, planWaitingSummary(it), it.id) }
        val prepare = prepareRunbook ?: return record(RunOutcome.Failed("runbook ${call.name} can't run: this scheduler has no plan-first runtime"))
        return try {
            val plan = prepare(call, runbookScope(task), "schedule:${task.id}")
            record(RunOutcome.Succeeded, planWaitingSummary(plan), plan.id)
        } catch (e: RunbookStopped) {
            val why = alertLine(e.message ?: "runbook ${call.name} stopped")
            // nothing to change is no news: quiet, like a model's NOTHING_TO_REPORT
            if (e.nothingToChange) record(RunOutcome.Succeeded, "$NOTHING_TO_REPORT\n\n$why") else record(RunOutcome.Failed(why))
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            record(RunOutcome.Failed(alertLine(e.message ?: e::class.simpleName.orEmpty())))
        }
    }

    /** What a firing check's runbook says in its alert: the prepared plan, or why it stopped. Used unless the host gave [runRunbook]. */
    private val runbookStarter: (suspend (String, ScheduledTask, CheckReading) -> String)? = runRunbook ?: prepareRunbook?.let { prepare ->
        { name, task, _ ->
            val waiting = waitingRunbookPlan?.invoke(task.id, name)
            if (waiting != null) "Plan waiting: ${waiting.id}" else try {
                "Plan waiting: ${prepare(RunbookCall(name), runbookScope(task), "schedule:${task.id}").id}"
            } catch (e: RunbookStopped) { "stopped: ${e.message}" }
        }
    }

    /** The loop a task's calls run through: nobody to ask, the task's grants and rules, the host's audit and hooks. */
    private fun loopFor(task: ScheduledTask, registry: ToolRegistry, llm: LLMProvider = provider, prof: AgentDefinition? = null) = AgentLoop(
        llm, registry, sessionManager,
        confirmationPolicy = dev.sophi.core.tools.ConfirmationPolicy.DENY_ALL,
        grants = task.toolGrants,
        contextWindowTokens = contextWindowTokens,
        audit = audit, permissions = taskRules(task, permissions, prof), hooks = pluginRegistry,
        checkpoints = checkpoints,
        preloadTools = task.loadedTools
    )

    /**
     * A watch run: fetch_url through the same pipeline as an unattended model call (hooks, rules, grants,
     * audit; AgentLoop.callTool), then a plain text compare with the snapshot under the run log's `watch/` dir.
     * No model sees the page.
     */
    private suspend fun checkPage(task: ScheduledTask, url: String, startedAtMs: Long, prof: AgentDefinition?): RunRecord {
        fun record(outcome: RunOutcome, summary: String = "") = RunRecord(task.id, startedAtMs, System.currentTimeMillis(), outcome, summary)
        if (fullRegistry.getOrNull("fetch_url") == null) return record(RunOutcome.Failed("fetch_url is not available to the scheduler"))
        if (prof != null && !toolAllowedBy(prof.allowedTools, "fetch_url")) return record(RunOutcome.Failed("profile '${prof.name}' has no fetch_url, so it can't watch a page"))
        val args = kotlinx.serialization.json.buildJsonObject { put("url", kotlinx.serialization.json.JsonPrimitive(url)) }.toString()
        // Not saved anywhere: it only names the call in the audit log and to hooks.
        val (result, denied) = withContext(dev.sophi.core.tools.Unattended) {
            loopFor(task, fullRegistry, prof = prof).callTool(dev.sophi.core.session.AgentSession("schedule:${task.id}"), "fetch_url", args)
        }
        if (denied) return record(RunOutcome.Skipped("fetch_url $url: ${result.removePrefix("Error: ")}"))
        if (result.startsWith("Error: ")) return record(RunOutcome.Failed(result.removePrefix("Error: ")))
        val status = result.lineSequence().first()
        if (status.split(" ").getOrNull(1)?.toIntOrNull()?.let { it in 200..299 } != true) return record(RunOutcome.Failed(status))
        val page = normalisePage(result.substringAfter("\n"))
        val snapshot = watchSnapshot(runLog, task.id)
        val old = if (java.nio.file.Files.exists(snapshot)) java.nio.file.Files.readString(snapshot) else null
        if (old == page) return record(RunOutcome.Succeeded, "$WATCH_UNCHANGED: $url")
        java.nio.file.Files.createDirectories(snapshot.parent)
        java.nio.file.Files.writeString(snapshot, page)
        return if (old == null) record(RunOutcome.Succeeded, "$WATCH_UNCHANGED: $url (first check, snapshot saved)")
            else record(RunOutcome.Succeeded, pageChange(url, old, page))
    }

    private val probeRegistry = ToolRegistry().register(CheckProbeTool())

    /** Probes [task] once: a reading, or the outcome (Failed or Skipped) that stopped the probe. */
    private suspend fun probeCheck(task: ScheduledTask, mode: TaskMode.Check): Pair<CheckReading?, RunOutcome?> {
        // One absolute path for the directory check, the cd and a relative log file.
        val cwd = task.cwd?.let { java.nio.file.Path.of(it).toAbsolutePath().toString() }
        if (cwd != null && !java.nio.file.Files.isDirectory(java.nio.file.Path.of(cwd))) return null to RunOutcome.Failed("cwd ${task.cwd} is not a directory")
        val session = dev.sophi.core.session.AgentSession("schedule:${task.id}")
        val probe = mode.probe
        val (name, registry, args, subject) = when (probe) {
            is Probe.Http -> CheckCall(CHECK_PROBE, probeRegistry, buildJsonObject {
                put("kind", "http"); put("url", probe.url)
                probe.maxLatencyMs?.let { put("max_latency_ms", it) }; probe.contains?.let { put("contains", it) }
                mode.alertWhen?.let { put("alert_when", "${it.op} ${it.value}") }
            }.toString(), "check_probe ${probe.url}")
            is Probe.LogScan -> {
                // Creation already resolves a relative log path; this only matters for a hand-edited tasks file.
                val file = if (cwd != null && !java.nio.file.Path.of(probe.file).isAbsolute) java.nio.file.Path.of(cwd).resolve(probe.file).toString() else probe.file
                CheckCall(CHECK_PROBE, probeRegistry, buildJsonObject {
                    put("kind", "log"); put("file", file); put("pattern", probe.pattern); put("last_lines", probe.lastLines)
                    mode.alertWhen?.let { put("alert_when", "${it.op} ${it.value}") }
                }.toString(), "check_probe $file")
            }
            is Probe.Command -> {
                if (fullRegistry.getOrNull("bash") == null) return null to RunOutcome.Failed("bash is not available to the scheduler")
                CheckCall("bash", fullRegistry, buildJsonObject {
                    put("command", checkCommand(probe.command, cwd))
                }.toString(), "bash")
            }
        }
        val (result, denied) = withContext(dev.sophi.core.tools.Unattended) { loopFor(task, registry).callTool(session, name, args) }
        if (denied) return null to RunOutcome.Skipped("$subject: ${result.removePrefix("Error: ")}")
        if (probe is Probe.Command) return when (val c = commandReading(result, mode.alertWhen)) {
            is CommandResult.Read -> c.reading to null
            is CommandResult.ToolError -> null to RunOutcome.Failed(c.message)
        }
        if (result.startsWith("Error: ")) return null to RunOutcome.Failed(result.removePrefix("Error: "))
        return try { Json { ignoreUnknownKeys = true }.decodeFromString<CheckReading>(result) to null }
        catch (e: kotlinx.serialization.SerializationException) { null to RunOutcome.Failed("unreadable probe result") }
    }

    /** Text from a failure that reaches an alert or the log: one line, capped. */
    private fun alertLine(s: String) = oneLine(s).take(300)

    private data class CheckCall(val name: String, val registry: ToolRegistry, val args: String, val subject: String)

    /** A check run: one probe, a pure comparison, an alert only when the state changes. No model call. */
    private suspend fun runCheck(task: ScheduledTask, mode: TaskMode.Check, startedAtMs: Long, tally: UsageTally, past: List<RunRecord>): RunRecord {
        val (reading, stopped) = probeCheck(task, mode)
        if (reading == null) return RunRecord(task.id, startedAtMs, System.currentTimeMillis(), stopped!!, "")
        // ponytail: [past] is read when the run starts, appended only after it, so a manual and a scheduled run overlapping can both see a
        // fresh FIRING and alert twice; take a per-task file lock around read-to-append if duplicate alerts are reported (it can also prepare two runbook plans for one change).
        val event = alertEvent(past, reading.state, mode.confirmRuns)
        var out = reading.copy(event = event)
        val extra = mutableListOf<String>()
        if (event == AlertEvent.FIRING) {
            if (mode.explain) {
                val last = (readingRuns(past).map { it.check!! } + reading).takeLast(EXPLAIN_READINGS)
                val line = explain(tally, task, mode, last, reading.evidence)
                if (line != null) { out = out.copy(explanation = line); extra += line }
                else (tally.unavailable?.let { "no model server" } ?: tally.spent?.let { "budget spent" })?.let { extra += "(no explanation: $it)" }
            }
            mode.runbook?.let { name ->
                val line = runbookStarter?.let { run ->
                    try { withTimeoutOrNull(runbookTimeout) { alertLine(run(name, task, out)) } ?: (waitingRunbookPlan?.invoke(task.id, name)?.let { "Plan waiting: ${it.id}" } ?: "timed out") } catch (e: CancellationException) { throw e } catch (e: Exception) { "failed: ${alertLine(e.message ?: e::class.simpleName.orEmpty())}" }
                } ?: "not available"
                extra += "runbook $name: $line"
            }
        }
        val now = System.currentTimeMillis()
        // Evidence is for the explanation: only a firing record keeps it, so steady runs don't fill the run log.
        return RunRecord(task.id, startedAtMs, now, RunOutcome.Succeeded,
            (listOf(checkSummary(task.name, reading, event, past, mode.confirmRuns, startedAtMs)) + extra).joinToString("\n"),
            check = if (event == AlertEvent.FIRING) out else out.copy(evidence = null))
    }

    /** One model call, no tools; null when it errors, times out or says nothing (the alert goes out without the line). */
    private suspend fun explain(llm: LLMProvider, task: ScheduledTask, mode: TaskMode.Check, last: List<CheckReading>, evidence: String?): String? = try {
        withTimeoutOrNull(explainTimeout) {
            llm.complete(CompletionRequest(
                messages = listOf(Message(MessageRole.USER, explainPrompt(task, mode, last, evidence))),
                model = model, maxTokens = 200, temperature = 0.2, reasoningEffort = "none"))
        }.let { (it as? LLMResponse.Text)?.content }?.let(::oneLine)?.ifBlank { null }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { null }

    /**
     * Probes once and reports what the run would see, event included; writes and sends nothing. The reading, or the
     * outcome (Failed or Skipped) that stopped the probe, as [probeCheck] gives them; null = no such check.
     */
    suspend fun testCheck(taskId: String): Pair<CheckReading?, RunOutcome?>? {
        val task = taskStore.get(taskId) ?: return null
        val mode = task.mode as? TaskMode.Check ?: return null
        val (reading, stopped) = withTimeout(taskTimeoutMs) { probeCheck(task, mode) }
        return reading?.copy(event = alertEvent(runLog.forTask(task.id), reading.state, mode.confirmRuns)) to stopped
    }

    private suspend fun fireFlow(task: ScheduledTask, mode: TaskMode.Flow, startedAtMs: Long): RunRecord {
        fun record(outcome: RunOutcome, summary: String = "") = RunRecord(task.id, startedAtMs, System.currentTimeMillis(), outcome, summary)
        val run = runFlow ?: return record(RunOutcome.Failed("flow ${mode.flowId} can't run: this scheduler has no flow engine"))
        if (mode.watchUrl != null) {
            val page = checkPage(task, mode.watchUrl, startedAtMs, prof = null)
            if (page.outcome != RunOutcome.Succeeded || page.summary.startsWith(WATCH_UNCHANGED)) return page
        }
        return try { record(RunOutcome.Succeeded, run(mode.flowId)) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            record(RunOutcome.Failed(e.message ?: "flow ${mode.flowId} failed"))
        }
    }

    private suspend fun replayChangePlan(task: ScheduledTask, planId: String, startedAtMs: Long): RunRecord {
        fun record(outcome: RunOutcome, summary: String) = RunRecord(task.id, startedAtMs, System.currentTimeMillis(), outcome, summary)
        val run = runChangePlan ?: return record(RunOutcome.Failed("plan $planId can't run: this scheduler has no plan-first runtime"), "")
        val plan = try { run(planId) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            return record(RunOutcome.Failed(e.message ?: "plan $planId failed"), "")
        }
        if (plan.status == PlanStatus.DONE) return record(RunOutcome.Succeeded, plan.replayReport())
        val why = plan.results.firstOrNull { it.outcome == "error" }?.result?.removePrefix("Error: ")
        return record(RunOutcome.Failed("plan $planId ${plan.status.name.lowercase()}" + (why?.let { ": $it" } ?: "")), plan.replayReport())
    }

    /**
     * True when [task]'s own past runs, summed within the trailing [ScheduledTask.wallClockWindowMs]
     * ending at [nowMs], already meet or exceed [ScheduledTask.maxWallClockMsPerWindow]. Always
     * false when that budget is unset (the default) — every existing task is unaffected. Derived
     * entirely from RunLog's existing startedAtMs/finishedAtMs; no new persistence.
     */
    /** The user's rules plus the task's and its subagent definition's deny and ask rules: a task can only tighten. */
    private fun taskRules(task: ScheduledTask, user: dev.sophi.core.permissions.PermissionRules?, prof: AgentDefinition? = null): dev.sophi.core.permissions.PermissionRules? {
        val own = task.rules + task.subagentType?.let { t -> agentDefinitions.find { it.name == t }?.rules }.orEmpty() + prof?.rules.orEmpty()
        return if (own.isEmpty()) user else (user ?: dev.sophi.core.permissions.PermissionRules.EMPTY).tightened(own)
    }

    /** A tally for one run of [task], primed with the tokens and dollars its records used in the window ending at [nowMs]. */
    private fun tallyFor(task: ScheduledTask, nowMs: Long, history: List<RunRecord>): UsageTally {
        if (task.maxTokensPerWindow == null && task.maxUsdPerWindow == null) return UsageTally(provider, price, null, null, 0, 0.0)
        val inWindow = history.filter { it.startedAtMs >= nowMs - task.wallClockWindowMs }
        return UsageTally(provider, price, task.maxTokensPerWindow, task.maxUsdPerWindow,
            inWindow.sumOf { it.tokens ?: 0L }, inWindow.sumOf { it.costUsd ?: 0.0 })
    }

    private fun inWindow(task: ScheduledTask) = (task.wallClockWindowMs / 60_000).let { m -> if (m < 60) " in the last ${m}m" else " in the last ${m / 60}h" }

    /** Skipped when the model stopped this run: no server, or the tally refused a request (a cap reached mid-run). */
    private fun modelStop(task: ScheduledTask, tally: UsageTally): RunOutcome.Skipped? =
        tally.unavailable?.let { RunOutcome.Skipped("no model server: $it") }
            ?: tally.spent?.let { RunOutcome.Skipped(it.replaceFirst(" spent: ", " spent mid-run: ") + inWindow(task)) }

    private fun wallClockBudgetExceeded(task: ScheduledTask, nowMs: Long, history: List<RunRecord>): Boolean {
        val budget = task.maxWallClockMsPerWindow ?: return false
        val windowStart = nowMs - task.wallClockWindowMs
        val usedMs = history
            .filter { it.startedAtMs >= windowStart }
            .sumOf { it.finishedAtMs - it.startedAtMs }
        return usedMs >= budget
    }
}
