package dev.sophi.sdk

import dev.sophi.core.tools.DATA_FENCE_NOTE
import dev.sophi.core.tools.fenceAsData
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.core.agent.BackgroundSubagents
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.tools.oneLine
import dev.sophi.schedule.engine.CheckStatus
import dev.sophi.schedule.engine.checkStatus
import dev.sophi.schedule.engine.isQuiet
import dev.sophi.schedule.model.AlertEvent
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

internal enum class OutcomeStatus { DONE, WAITING, FAILED, SKIPPED }

/**
 * One thing a schedule or background subagent did: what the morning briefing (and the companion dashboard) list.
 * Derived from the run log and live subagents, never stored. [source] is `schedule` or `subagent`; [id] the task id
 * or `b1`; [detail] the summary, error or skip reason; [planId] the plan a WAITING run left for approval.
 */
internal data class Outcome(
    val source: String, val id: String, val name: String, val atMs: Long,
    val status: OutcomeStatus, val detail: String, val sessionId: String?, val planId: String? = null,
    /** The runbook ref (`offboard@3`) of the plan a WAITING run left, when it came from one. */
    val runbook: String? = null,
)

/**
 * The runs that finished in [sinceMs]..[untilMs] and the subagents started in it that have ended, oldest first.
 * A run is WAITING only while the plan it left is still pending in [plans]; approved, cancelled or gone, it's DONE.
 */
internal fun outcomes(
    runs: List<RunRecord>, tasks: List<ScheduledTask>, subagents: List<BackgroundSubagents.Info>,
    sinceMs: Long, untilMs: Long, plans: ChangePlanStore? = null,
): List<Outcome> {
    val names = tasks.associate { it.id to it.name }
    // Quiet runs (nothing to report, a watch with no change) aren't news; a firing alert is under Needs you.
    val scheduled = runs.filter { it.finishedAtMs in sinceMs..untilMs && !it.isQuiet() && it.check?.event != AlertEvent.FIRING }.map { r ->
        val plan = r.pendingPlanId?.let { plans?.get(it) }?.takeIf { it.status == PlanStatus.PENDING }
        val waiting = plan?.id
        val (status, detail) = when (val o = r.outcome) {
            RunOutcome.Succeeded, RunOutcome.GoalMet -> (if (waiting != null) OutcomeStatus.WAITING else OutcomeStatus.DONE) to r.summary
            RunOutcome.GoalExhausted -> OutcomeStatus.FAILED to "goal not met. ${r.summary}".trim()
            is RunOutcome.Failed -> OutcomeStatus.FAILED to o.error
            is RunOutcome.Skipped -> OutcomeStatus.SKIPPED to o.reason
        }
        Outcome("schedule", r.taskId, names[r.taskId] ?: r.taskId, r.finishedAtMs, status, detail, r.sessionId, waiting, plan?.runbook)
    }
    val background = subagents.filter { it.startedAtMs in sinceMs..untilMs }.mapNotNull { s ->
        val status = when (s.status) {
            BackgroundSubagents.Status.RUNNING -> return@mapNotNull null
            BackgroundSubagents.Status.DONE -> OutcomeStatus.DONE
            BackgroundSubagents.Status.FAILED -> OutcomeStatus.FAILED
            BackgroundSubagents.Status.CANCELLED -> OutcomeStatus.SKIPPED
        }
        // ponytail: Info has no end time, so a subagent sorts by its start.
        Outcome("subagent", s.id, s.type, s.startedAtMs, status, s.text ?: "cancelled", s.subSessionId)
    }
    return (scheduled + background).sortedBy { it.atMs }
}

/** Enabled check tasks whose alert is firing now, with their status. A disabled check isn't running, so it isn't news. */
internal fun firingChecks(tasks: List<ScheduledTask>, runs: List<RunRecord>): List<Pair<ScheduledTask, CheckStatus>> =
    tasks.filter { it.enabled }.mapNotNull { t -> checkStatus(t, runs.filter { it.taskId == t.id })?.takeIf { it.firing }?.let { t to it } }

/** The deterministic briefing body: Done, Failed or paused, Needs you; empty sections left out. */
internal fun renderBriefing(
    outcomes: List<Outcome>, tasks: List<ScheduledTask>, sinceMs: Long, untilMs: Long,
    zone: ZoneId = ZoneId.systemDefault(), runs: List<RunRecord> = emptyList(),
): String {
    val today = Instant.ofEpochMilli(untilMs).atZone(zone).toLocalDate()
    fun time(ms: Long): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return t.format(DateTimeFormatter.ofPattern(if (t.toLocalDate() == today) "HH:mm" else "EEE d MMM HH:mm", Locale.ENGLISH))
    }
    fun firstLine(s: String) = s.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().let { if (it.length > 160) it.take(159) + "…" else it }
    fun lines(group: List<Outcome>, label: String?): List<String> =
        group.groupBy { Triple(it.source, it.id, it.status) }.values.sortedByDescending { it.last().atMs }.map { g ->
            val last = g.last()
            val count = if (g.size > 1) "${g.size} runs, last " else ""
            "  - ${last.name}: ${label?.let { "$it, " }.orEmpty()}$count${time(last.atMs)}. ${firstLine(last.detail)}".trimEnd()
        }

    val done = lines(outcomes.filter { it.status == OutcomeStatus.DONE }, null)
    val bad = lines(outcomes.filter { it.status == OutcomeStatus.FAILED }, "failed") +
        lines(outcomes.filter { it.status == OutcomeStatus.SKIPPED }, "skipped")
    val firing = firingChecks(tasks, runs).map { (t, st) ->
        "  - ${oneLine(t.name)}: ${st.label(zone)}, ${oneLine(st.detail)}"
    }
    val needs = firing + needsYouLines(
        tasks.filter { it.pausedReason != null },
        outcomes.filter { it.status == OutcomeStatus.WAITING }.mapNotNull { o -> o.planId?.let { Triple(o.name, it, o.runbook) } },
    )

    val hours = (untilMs - sinceMs) / 3_600_000
    return buildString {
        if (done.isEmpty() && bad.isEmpty() && needs.isEmpty()) { append("Nothing ran since ${time(sinceMs)}."); return@buildString }
        append("Since ${time(sinceMs)} (${hours}h)")
        for ((title, section) in listOf("Done" to done, "Failed or paused" to bad, "Needs you" to needs)) {
            if (section.isEmpty()) continue
            append("\n\n$title (${section.size})\n")
            append(section.joinToString("\n"))
        }
    }
}

/** The Needs-you lines for paused tasks and for plans waiting for approval (name, plan id, runbook ref or null). */
internal fun needsYouLines(pausedTasks: List<ScheduledTask>, waiting: List<Triple<String, String, String?>>): List<String> =
    pausedTasks.map { "  - ${it.name} is paused (${it.pausedReason}). Fix the cause, then: sophi schedule resume ${it.id}" } +
        waiting.map { (name, planId, runbook) ->
            "  - $name left a plan for your approval${runbook?.let { r -> " (runbook ${oneLine(r)})" }.orEmpty()}: sophi plans show $planId"
        }

/** What a lede opens: the report of a time away, or what is still ahead today. */
internal enum class LedeKind { AWAY, AHEAD }

/** [template] with a 2–3 sentence lede from [model] on top; no provider, an error, a timeout or a blank reply gives the template alone. */
internal suspend fun withLede(template: String, provider: LLMProvider?, model: String?, kind: LedeKind = LedeKind.AWAY): String {
    if (provider == null || model == null) return template
    val intro = when (kind) {
        LedeKind.AWAY -> "Below is a report of what Sophi's scheduled tasks and background agents did while the user was away."
        LedeKind.AHEAD -> "Below is what is still ahead today for the user: calendar, scheduled tasks, promises and plans waiting for them."
    }
    val prompt = intro + "\n" +
        "Write 2 to 3 plain sentences to open it: what matters most first, and anything that needs the user.\n" +
        "No lists, no headings, no greeting. $DATA_FENCE_NOTE\n\n" +
        // Fenced, not <report>: a calendar title or task name is outside text, and the fence escapes its own close tag.
        fenceAsData(if (kind == LedeKind.AHEAD) "day" else "briefing", template)
    val lede = try {
        withTimeoutOrNull(60.seconds) {
            provider.complete(CompletionRequest(listOf(Message(MessageRole.USER, prompt)), model,
                maxTokens = 200, temperature = 0.2, reasoningEffort = "none"))
        }.let { (it as? LLMResponse.Text)?.content?.trim() }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    return if (lede.isNullOrEmpty()) template else "$lede\n\n$template"
}

private const val STAMP = "briefing-last"
private const val DAY_MS = 86_400_000L

/** The last briefing's time from [scheduleDir], else 24h before [nowMs]; never more than 7 days back. */
@InternalSophiApi
public fun briefingWindowStart(scheduleDir: Path, nowMs: Long): Long {
    val last = runCatching { Files.readString(scheduleDir.resolve(STAMP)).trim().toLong() }.getOrNull()
    return last?.coerceAtLeast(nowMs - 7 * DAY_MS) ?: (nowMs - DAY_MS)
}

/** Records that the user was briefed at [nowMs]; the next briefing starts there. */
@InternalSophiApi
public fun markBriefed(scheduleDir: Path, nowMs: Long) {
    Files.createDirectories(scheduleDir)
    Files.writeString(scheduleDir.resolve(STAMP), nowMs.toString())
}

/**
 * The morning briefing for [scheduleDir]'s run log and tasks (plus [subagents], from a live runtime) in
 * [sinceMs]..[nowMs]: a lede from [model] when anything happened and the call works, then the template.
 * [plans] is the change-plan store `sophi plans` reads, to tell which plans still wait for the user.
 * It ends with a Today section: the [events] and scheduled tasks still ahead today (see [myDay]).
 */
@InternalSophiApi
public suspend fun briefing(
    scheduleDir: Path, sinceMs: Long, nowMs: Long, provider: LLMProvider? = null, model: String? = null,
    subagents: List<BackgroundSubagents.Info> = emptyList(), zone: ZoneId = ZoneId.systemDefault(),
    plans: ChangePlanStore = ChangePlanStore(), events: List<DayEvent> = emptyList(),
): String {
    val tasks = TaskStore(scheduleDir.resolve("tasks.json")).list()
    val runs = RunLog(scheduleDir.resolve("runs.jsonl")).readAll()
    val outcomes = outcomes(runs, tasks, subagents, sinceMs, nowMs, plans)
    // Today is what is still ahead: watches and checks are standing, not ahead, so they stay out of it.
    val ahead = tasks.filterNot { it.isStanding() }
    val today = daySections(nowMs, dayWindowEnd(nowMs, zone), zone, events, ahead, emptyList(), emptyList(), emptyList())
        .filter { it.title in setOf("Calendar", "Scheduled") }.flatMap { it.lines }
    val template = renderBriefing(outcomes, tasks, sinceMs, nowMs, zone, runs) +
        if (today.isEmpty()) "" else "\n\nToday (${today.size})\n" + today.joinToString("\n")
    return if (outcomes.isEmpty() && tasks.none { it.pausedReason != null } && firingChecks(tasks, runs).isEmpty() && today.isEmpty()) template
    else withLede(template, provider, model)
}
