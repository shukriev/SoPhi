package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.reports.Report
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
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

/** A watch or a check: it runs all the time rather than at a moment, so it is never "ahead". */
internal fun ScheduledTask.isStanding(): Boolean = mode is TaskMode.Watch || mode is TaskMode.Check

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
    fun time(ms: Long): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return (if (t.toLocalDate().isAfter(today)) "tomorrow " else "") + hm.format(t)
    }

    /** An end exactly on a local midnight is "midnight" of the day it closes, not 00:00 of the next. */
    fun endTime(ms: Long): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        if (t.toLocalTime() != java.time.LocalTime.MIDNIGHT) return time(ms)
        return (if (t.toLocalDate().minusDays(1).isAfter(today)) "tomorrow " else "") + "midnight"
    }

    val live = events.filter { it.endMs > nowMs && it.startMs < endMs }
    fun where(e: DayEvent) = e.location?.let { " (${oneLine(it)})" }.orEmpty()
    fun startsAfterToday(e: DayEvent) = Instant.ofEpochMilli(e.startMs).atZone(zone).toLocalDate().isAfter(today)
    val (allDay, timedEvents) = live.partition { it.allDay }
    val (running, upcoming) = timedEvents.partition { it.startMs < nowMs }
    val calendar = allDay.sortedBy { startsAfterToday(it) }.map { "  - ${if (startsAfterToday(it)) "tomorrow " else ""}all day  ${oneLine(it.title)}" } +
        running.sortedBy { it.startMs }.map {
            if (it.endMs > endMs) "  - ongoing ${oneLine(it.title)}${where(it)}" else "  - until ${endTime(it.endMs)} ${oneLine(it.title)}${where(it)}"
        } +
        upcoming.sortedBy { it.startMs }.map {
            "  - ${time(it.startMs)}–${hm.format(Instant.ofEpochMilli(it.endMs).atZone(zone))} ${oneLine(it.title)}${where(it)}"
        }

    val enabled = tasks.filter { it.enabled }
    val timed = enabled.filterNot { it.isStanding() }.mapNotNull { t ->
        // A stored time already past (the engine was down) is no use; a cron task still has a next fire.
        val at = t.nextRunAtMs?.takeIf { it >= nowMs }
            ?: (t.trigger as? Trigger.Cron)?.let { CronSchedules.nextFireTimeAfter(it.expression, nowMs, zone) }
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
    val sections = daySections(nowMs, endMs, zone, events, tasks, commitments, pending, reports?.since(Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()).orEmpty())
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH).format(now)
    if (sections.isEmpty()) return "Nothing on today after $clock."
    val header = if (now.hour >= EVENING_HOUR) "Tonight and tomorrow, from $clock"
    else DateTimeFormatter.ofPattern("EEEE d MMM, HH:mm", Locale.ENGLISH).format(now) + " to midnight"
    val template = header + sections.joinToString("") { "\n\n${it.title} (${it.count})\n" + it.lines.joinToString("\n") }
    return withLede(template, provider, model, LedeKind.AHEAD)
}

/** The closing line of a day shown without calendar events because the calendar couldn't be read. */
@InternalSophiApi
public fun calendarUnavailable(message: String?): String = "\n\n(calendar unavailable: $message)"

/** `my_day`: what is still ahead today, as [myDay] lays it out, with no lede. */
internal class MyDayTool(
    private val scheduleDir: Path,
    private val plans: ChangePlanStore,
    private val reports: ReportStore?,
    private val events: suspend (Long, Long) -> List<DayEvent>,
    private val commitments: () -> List<String>,
) : Tool {
    override val name = "my_day"
    override val description = "What is still ahead today: calendar events, scheduled tasks, promises, plans waiting for the user, and today's reports. No arguments."
    override val parametersJson = """{"type":"object","properties":{}}"""
    override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE

    // Calendar titles and locations come from a connector: outside text, fenced and read-checked like a fetched page.
    override val outsideText = true

    override suspend fun execute(argumentsJson: String): String {
        val now = System.currentTimeMillis()
        // A calendar that can't be read leaves the day without events, and says so.
        val found = try { Result.success(events(now, dayWindowEnd(now))) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
        return myDay(scheduleDir, now, found.getOrDefault(emptyList()), commitments(), plans = plans, reports = reports) +
            (found.exceptionOrNull()?.let { calendarUnavailable(it.message) } ?: "")
    }
}
