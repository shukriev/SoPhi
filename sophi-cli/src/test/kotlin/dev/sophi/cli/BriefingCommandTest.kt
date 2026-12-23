package dev.sophi.cli

import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText

class BriefingCommandTest : FunSpec({
    test("no model reachable: prints the template from the settings' schedule dir and starts the next briefing here") {
        val dir = createTempDirectory("briefing-cli")
        val now = System.currentTimeMillis()
        val t = TaskStore(dir.resolve("tasks.json")).add(
            ScheduledTask(name = "Inbox triage", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        RunLog(dir.resolve("runs.jsonl")).append(RunRecord(t.id, now - 2000, now - 1000, RunOutcome.Succeeded, "Archived 3."))

        val text = runBlocking { runBriefing(mapOf("schedule-dir" to dir.toString()), now, { error("no local model server found") }, { error("no calendar") }, ChangePlanStore(createTempDirectory("plans"))) }

        text shouldContain "Done (1)"
        text shouldContain "Inbox triage"
        dir.resolve("briefing-last").readText() shouldBe now.toString()
        runBlocking { runBriefing(mapOf("schedule-dir" to dir.toString()), now + 1, { error("unused") }, { error("no calendar") }, ChangePlanStore(createTempDirectory("plans"))) } shouldContain "Nothing ran since"
    }

    test("the briefing ends with a Today section from the calendar") {
        val dir = createTempDirectory("briefing-today")
        val now = java.time.LocalDate.now().atTime(8, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val cal = io.mockk.mockk<dev.sophi.calendar.provider.CalendarProvider>()
        io.mockk.every { cal.listCalendars() } returns listOf(dev.sophi.calendar.model.CalendarInfo("Home", "Home", isDefault = true))
        io.mockk.every { cal.list("Home", any(), any()) } returns listOf(
            dev.sophi.calendar.model.CalendarEvent(title = "Dentist", start = now + 6 * 3_600_000, end = now + 7 * 3_600_000))
        val text = runBlocking { runBriefing(mapOf("schedule-dir" to dir.toString()), now, { error("no model") }, { cal }, ChangePlanStore(createTempDirectory("plans"))) }
        text shouldContain "Today (1)"
        text shouldContain "Dentist"
    }

    test("a failing calendar leaves the briefing without a Today section") {
        val dir = createTempDirectory("briefing-nocal")
        val text = runBlocking { runBriefing(mapOf("schedule-dir" to dir.toString()), System.currentTimeMillis(), { error("no model") }, { error("denied") }, ChangePlanStore(createTempDirectory("plans"))) }
        text shouldNotContain "Today ("
    }
})
