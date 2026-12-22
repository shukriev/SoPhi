package dev.sophi.calendar.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CalendarToolsTest : FunSpec({
    test("calendarTools() returns exactly the six calendar tools, bound to the given provider") {
        val provider = FakeCalendarProvider()

        val names = calendarTools(provider).map { it.name }.toSet()

        names shouldBe setOf(
            "create_calendar_event", "list_calendar_events", "get_calendar_event",
            "update_calendar_event", "delete_calendar_event", "list_calendars"
        )
    }

    test("the calendar tools are deferred and load when a message talks about the calendar") {
        val tools = calendarTools(FakeCalendarProvider())
        tools.forEach { it.deferred shouldBe true }
        for (msg in listOf("What's on my calendar tomorrow?", "Move my 3pm meeting", "add an event on Friday",
            "book an appointment with the dentist", "Am I free on Monday?", "reschedule the standup", "check my agenda")) {
            tools.forEach { (it.loadsOn?.containsMatchIn(msg) == true) shouldBe true }
        }
        for (msg in listOf("Write a poem about rain", "fix the failing test", "make a sheet of my expenses")) {
            tools.forEach { (it.loadsOn?.containsMatchIn(msg) == true) shouldBe false }
        }
    }
})
