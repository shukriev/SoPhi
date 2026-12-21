package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.reports.Report
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.tools.oneLine
import dev.sophi.schedule.model.CronSchedules
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A calendar event for [myDay]; the host reads the calendar (an MCP connector, say) and passes these in. */
@ExperimentalSophiApi
public data class DayEvent(val title: String, val startMs: Long, val endMs: Long, val allDay: Boolean, val location: String? = null)

/** [count] is what the header shows; it is the line count unless the lines are cut short ('and 2 more'). */
internal data class DaySection(val title: String, val lines: List<String>, val count: Int = lines.size)

private const val EVENING_HOUR = 18

/** The end of what [myDay] covers: local midnight after [nowMs], or the one after tomorrow from 18:00 on. */
@InternalSophiApi
public fun dayWindowEnd(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    val days = if (now.hour >= EVENING_HOUR) 2L else 1L
    return now.toLocalDate().plusDays(days).atStartOfDay(zone).toInstant().toEpochMilli()
}

internal fun daySections(
    nowMs: Long, endMs: Long, zone: ZoneId, events: List<DayEvent>, tasks: List<ScheduledTask>,
    commitments: List<String>, pending: List<ChangePlan>, reports: List<Report>,
): List<DaySection> {
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val hm = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    fun time(ms: Long, fmt: String? = null): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return (if (t.toLocalDate().isAfter(today)) "tomorrow " else "") + (fmt?.let { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) } ?: hm).format(t)
    }

    val live = events.filter { it.endMs > nowMs && it.startMs < endMs }
    val calendar = live.filter { it.allDay }.map { "  - all day  ${oneLine(it.title)}" } +
        live.filter { !it.allDay }.sortedBy { it.startMs }.map {
            "  - ${time(it.startMs)}–${hm.format(Instant.ofEpochMilli(it.endMs).atZone(zone))} ${oneLine(it.title)}" +
                it.location?.let { l -> " (${oneLine(l)})" }.orEmpty()
        }

    val enabled = tasks.filter { it.enabled }
    val timed = enabled.filter { it.mode !is TaskMode.Watch && it.mode !is TaskMode.Check }.mapNotNull { t ->
        val at = t.nextRunAtMs ?: (t.trigger as? Trigger.Cron)?.let { CronSchedules.nextFireTimeAfter(it.expression, nowMs, zone) }
        at?.takeIf { it >= nowMs && it < endMs }?.let { it to t.name }
    }.sortedBy { it.first }.map { (at, name) -> "  - ${time(at)} ${oneLine(name)}" }
    val watches = enabled.filter { it.mode is TaskMode.Watch }
    val checks = enabled.filter { it.mode is TaskMode.Check }
    fun names(l: List<ScheduledTask>) = l.joinToString(", ") { oneLine(it.name) }
    val scheduled = timed +
        listOf("  - Watching ${watches.size} ${if (watches.size == 1) "page" else "pages"}: ${names(watches)}").filter { watches.isNotEmpty() } +
        listOf("  - ${checks.size} ${if (checks.size == 1) "check" else "checks"} running: ${names(checks)}").filter { checks.isNotEmpty() }

    val promises = commitments.take(5).map { "  - ${oneLine(it)}" } +
        listOf("  - and ${commitments.size - 5} more").filter { commitments.size > 5 }

    val needs = needsYouLines(
        tasks.filter { it.pausedReason != null },
        pending.map { Triple(it.task.lineSequence().first().take(60), it.id, it.runbook) },
    )

    val midnight = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val todays = reports.filter { it.createdAtMs >= midnight }.map { "  - ${it.id} — ${oneLine(it.title)}" }

    return listOf(
        DaySection("Calendar", calendar), DaySection("Scheduled", scheduled), DaySection("Promises", promises, commitments.size),
        DaySection("Needs you", needs), DaySection("Reports today", todays),
    ).filter { it.lines.isNotEmpty() }
}

/**
 * The rest of today as a fixed-format view: [events] (the host's calendar), the schedule in [scheduleDir], [commitments]
 * (newest first), plans waiting in [plans] and today's [reports], with a lede from [model] when there is anything to say.
 * From 18:00 it covers tonight and tomorrow.
 */
@InternalSophiApi
public suspend fun myDay(
    scheduleDir: Path, nowMs: Long, events: List<DayEvent>, commitments: List<String> = emptyList(),
    provider: LLMProvider? = null, model: String? = null, plans: ChangePlanStore = ChangePlanStore(),
    reports: ReportStore? = null, zone: ZoneId = ZoneId.systemDefault(),
): String {
    val endMs = dayWindowEnd(nowMs, zone)
    val tasks = TaskStore(scheduleDir.resolve("tasks.json")).list()
    val pending = plans.list().filter { it.status == PlanStatus.PENDING }
    val sections = daySections(nowMs, endMs, zone, events, tasks, commitments, pending, reports?.list().orEmpty())
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).format(now)
    if (sections.isEmpty()) return "Nothing on today after $clock."
    val header = if (now.hour >= EVENING_HOUR) "Tonight and tomorrow, from $clock"
    else DateTimeFormatter.ofPattern("EEEE d MMM, HH:mm", Locale.ENGLISH).format(now) + " to midnight"
    val template = header + sections.joinToString("") { "\n\n${it.title} (${it.count})\n" + it.lines.joinToString("\n") }
    return withLede(template, provider, model, LedeKind.AHEAD)
}
