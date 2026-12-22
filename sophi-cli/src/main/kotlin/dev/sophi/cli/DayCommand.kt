package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import dev.sophi.ai.api.LLMProvider
import dev.sophi.calendar.provider.CalendarProvider
import dev.sophi.calendar.tools.buildCalendarProvider
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.core.reports.ReportStore
import dev.sophi.sdk.DayEvent
import dev.sophi.sdk.calendarUnavailable
import dev.sophi.sdk.dayWindowEnd
import dev.sophi.sdk.myDay
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId

/**
 * [calendar]'s events in `[fromMs, toMs)` as the day's events. An all-day event starts at local midnight of its
 * `startDate` (the Mac provider leaves the dates null and fills `start`/`end` instead) and runs to its `endDate`, else a day.
 */
internal fun calendarDayEvents(calendar: CalendarProvider, fromMs: Long, toMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<DayEvent> {
    fun midnight(date: String) = LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli()
    return calendar.list(null, fromMs, toMs).map { e ->
        val startMs = e.startDate?.let(::midnight) ?: e.start
        val endMs = e.endDate?.let(::midnight) ?: e.end.takeIf { it > e.start } ?: (startMs + 86_400_000)
        DayEvent(e.title, startMs, endMs, e.allDay, e.location)
    }
}

/**
 * `sophi day`'s text for saved [settings]: what is still ahead today. A calendar that can't be read leaves the day
 * without events and says so in one line. Unlike a briefing it marks nothing.
 */
internal suspend fun runDay(
    settings: Map<String, String>,
    nowMs: Long,
    model: () -> Pair<LLMProvider, String>,
    calendar: () -> CalendarProvider = ::buildCalendarProvider,
    commitments: () -> List<String> = { emptyList() },
    plans: ChangePlanStore = ChangePlanStore(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val dir = settings["schedule-dir"]?.let { Path.of(it) } ?: defaultScheduleDir()
    val events = try { Result.success(calendarDayEvents(calendar(), nowMs, dayWindowEnd(nowMs, zone), zone)) }
        catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    val m = runCatching(model).getOrNull()
    val text = myDay(dir, nowMs, events.getOrDefault(emptyList()), commitments(), m?.first, m?.second, plans = plans,
        reports = ReportStore(reportsDirOf(settings["reports-dir"])), zone = zone)
    return text + (events.exceptionOrNull()?.let { calendarUnavailable(it.message) } ?: "")
}

class DayCommand : CliktCommand(name = "day", help = "What is still ahead today: calendar, scheduled tasks, promises, plans waiting, today's reports") {
    override fun run() = runBlocking {
        val settings = CliSettingsStore { System.err.println(it) }.usable()
        echo(runDay(settings, System.currentTimeMillis(), { configuredModel(settings) }, commitments = {
            if (settings["memory"] != "true") emptyList()
            else runCatching { palace().openCommitments().sortedByDescending { it.createdAt }.map { it.text } }.getOrDefault(emptyList())
        }))
    }
}
