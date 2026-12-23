package dev.sophi.cli

import dev.sophi.calendar.model.CalendarEvent
import dev.sophi.calendar.model.CalendarInfo
import dev.sophi.calendar.provider.CalendarProvider
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.sdk.DayEvent
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneId

class DayCommandTest : FunSpec({
    val zone = ZoneId.of("Europe/Sofia")
    fun ms(date: String, hour: Int = 0) = LocalDate.parse(date).atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    fun plans() = ChangePlanStore(tempdir().toPath())

    fun calendarOf(vararg events: CalendarEvent): CalendarProvider = mockk<CalendarProvider>().also {
        every { it.listCalendars() } returns listOf(CalendarInfo("Home", "Home", isDefault = true))
        every { it.list("Home", any(), any()) } returns events.toList()
    }

    test("events come from every calendar, not only the first") {
        val cal = mockk<CalendarProvider>()
        every { cal.listCalendars() } returns listOf(CalendarInfo("Home", "Home", isDefault = true), CalendarInfo("Work", "Work", isDefault = false))
        every { cal.list("Home", any(), any()) } returns listOf(CalendarEvent(title = "Dentist", start = ms("2026-12-22", 14), end = ms("2026-12-22", 15)))
        every { cal.list("Work", any(), any()) } returns listOf(CalendarEvent(title = "Standup", start = ms("2026-12-22", 10), end = ms("2026-12-22", 11)))
        calendarDayEvents(cal, ms("2026-12-22"), ms("2026-12-23"), zone).map { it.title } shouldBe listOf("Dentist", "Standup")
    }

    test("timed events map straight across, with their location") {
        val cal = calendarOf(CalendarEvent(title = "Dentist", start = ms("2026-12-22", 14), end = ms("2026-12-22", 15), location = "Clinic"))
        calendarDayEvents(cal, ms("2026-12-22"), ms("2026-12-23"), zone) shouldBe
            listOf(DayEvent("Dentist", ms("2026-12-22", 14), ms("2026-12-22", 15), allDay = false, location = "Clinic"))
    }

    test("all-day events with startDate start at local midnight of that date") {
        val cal = calendarOf(CalendarEvent(title = "Holiday", allDay = true, startDate = "2026-12-24", endDate = "2026-12-25"))
        calendarDayEvents(cal, 0, 1, zone) shouldBe listOf(DayEvent("Holiday", ms("2026-12-24"), ms("2026-12-25"), allDay = true))
    }

    test("all-day events the Mac provider returns (no dates, only start/end/allDay) map too") {
        val cal = calendarOf(
            CalendarEvent(title = "Conference", allDay = true, start = ms("2026-12-22"), end = ms("2026-12-23"), startDate = null),
            CalendarEvent(title = "Birthday", allDay = true, start = ms("2026-12-22"), end = 0, startDate = null),
        )
        calendarDayEvents(cal, 0, 1, zone) shouldBe listOf(
            DayEvent("Conference", ms("2026-12-22"), ms("2026-12-23"), allDay = true),
            DayEvent("Birthday", ms("2026-12-22"), ms("2026-12-22") + 86_400_000, allDay = true),
        )
    }

    test("a failing calendar gives the day without events plus one 'calendar unavailable' line") {
        val dir = tempdir().toPath()
        val text = runBlocking {
            runDay(mapOf("schedule-dir" to dir.toString(), "reports-dir" to tempdir().toPath().toString()), System.currentTimeMillis(),
                { throw IllegalStateException("no model") }, calendar = { error("denied") }, plans = plans(), zone = zone)
        }
        text shouldContain "(calendar unavailable: denied)"
    }

    test("a cancelled calendar read is cancellation, not 'calendar unavailable'") {
        val dir = tempdir().toPath()
        io.kotest.assertions.throwables.shouldThrow<kotlin.coroutines.cancellation.CancellationException> {
            runBlocking {
                runDay(mapOf("schedule-dir" to dir.toString(), "reports-dir" to tempdir().toPath().toString()), ms("2026-12-22", 8),
                    { error("no model") }, calendar = { throw kotlin.coroutines.cancellation.CancellationException("stop") }, plans = plans(), zone = zone)
            }
        }
    }

    test("events from the calendar show up in the day") {
        val dir = tempdir().toPath()
        val now = ms("2026-12-22", 8)
        val cal = calendarOf(CalendarEvent(title = "Dentist", start = ms("2026-12-22", 14), end = ms("2026-12-22", 15)))
        val text = runBlocking {
            runDay(mapOf("schedule-dir" to dir.toString(), "reports-dir" to tempdir().toPath().toString()), now,
                { error("no model") }, calendar = { cal }, plans = plans(), zone = zone)
        }
        text shouldContain "Dentist"
        text shouldNotContain "calendar unavailable"
    }

    test("commitments come from the supplier") {
        val dir = tempdir().toPath()
        val text = runBlocking {
            runDay(mapOf("schedule-dir" to dir.toString(), "reports-dir" to tempdir().toPath().toString()), ms("2026-12-22", 8),
                { error("no model") }, calendar = { calendarOf() }, commitments = { listOf("send the invoice") }, plans = plans(), zone = zone)
        }
        text shouldContain "send the invoice"
    }

    test("sophi day does not touch the briefing stamp") {
        val dir = tempdir().toPath()
        runBlocking {
            runDay(mapOf("schedule-dir" to dir.toString(), "reports-dir" to tempdir().toPath().toString()), System.currentTimeMillis(),
                { error("no model") }, calendar = { calendarOf() }, plans = plans(), zone = zone)
        }
        dir.resolve("briefing-last").toFile().exists() shouldBe false
    }

    test("dayText uses the given schedule dir and report store, not saved settings") {
        val dir = tempdir().toPath()
        val reports = dev.sophi.core.reports.ReportStore(tempdir().toPath(), zone)
        val now = ms("2026-12-22", 8)
        reports.save("Heron census", "research", "Herons nest.", emptyList(), null, "m", nowMs = now)
        val text = runBlocking { dayText(dir, reports, now, { error("no model") }, calendar = { calendarOf() }, plans = plans(), zone = zone) }
        text shouldContain "Reports today (1)"
        text shouldContain "Heron census"
    }

    test("paintDay paints a lede T even when it looks like a header or a title, and still paints what follows") {
        val text = "Busy day ahead (3)\nWatch out until noon to midnight\n\nThursday 17 Dec, 08:12 to midnight\n\nNeeds you (1)\n  - x\n\nPromises (1)\n  - y"
        withDslPalette {
            fun d(role: Role, t: String) = paint(role, t)
            paintDay(text) shouldBe listOf(d(Role.T, "Busy day ahead (3)"), d(Role.T, "Watch out until noon to midnight"), "", d(Role.P, "Thursday 17 Dec, 08:12 to midnight"), "",
                d(Role.P, "Needs you (1)"), d(Role.NY, "  - x"), "", d(Role.P, "Promises (1)"), d(Role.T, "  - y"))
        }
    }

    test("paintDay: an empty day keeps its header P and the calendar note T; a day without a lede is unchanged") {
        withDslPalette {
            paintDay("Nothing on today after 08:12.\n\n(calendar unavailable: x)") shouldBe
                listOf(paint(Role.P, "Nothing on today after 08:12."), "", paint(Role.T, "(calendar unavailable: x)"))
            paintDay("Thursday 17 Dec, 08:12 to midnight\n\nNeeds you (1)\n  - x\n\n(calendar unavailable: x)") shouldBe
                listOf(paint(Role.P, "Thursday 17 Dec, 08:12 to midnight"), "", paint(Role.P, "Needs you (1)"), paint(Role.NY, "  - x"), "",
                    paint(Role.T, "(calendar unavailable: x)"))
        }
    }
})
