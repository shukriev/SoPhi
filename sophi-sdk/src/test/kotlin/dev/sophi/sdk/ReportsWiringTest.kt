package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.reports.ReportSource
import dev.sophi.core.reports.ReportStore
import dev.sophi.schedule.model.Proposal
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.ProposalStore
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.string.shouldNotContain as shouldNotContainText
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

class ReportsWiringTest : FunSpec({
    fun runtime(builder: RuntimeBuilder.() -> Unit = {}, llm: LLMProvider = mockk()) = Sophi.runtime {
        provider = llm
        model = "m"
        contextWindowTokens(8192)
        sessionsDir = tempdir().toPath()
        builder()
    }

    test("reports() registers save_report and my_day, session_search finds a report and read_file reads it") {
        val reportsDir = tempdir().toPath()
        val work = tempdir().toPath()
        val rt = runtime({ builtinTools(root = work); reports(reportsDir) })
        rt.toolRegistry.names() shouldContainAll listOf("save_report", "my_day")
        rt.reportStore!!.dir shouldBe reportsDir
        val saved = rt.reportStore!!.save("Zebra migration", "research", "Zebras migrate [1].", listOf(ReportSource(1, "https://z.example", null)), null, "m")
        runBlocking {
            rt.toolRegistry.get("session_search")!!.execute("""{"query":"zebra"}""") shouldContain saved.id
            rt.toolRegistry.get("read_file")!!.execute("""{"path":"${saved.path}"}""") shouldContain "Zebras migrate"
        }
    }

    test("without reports(): neither tool, no store") {
        val rt = runtime({ builtinTools(root = tempdir().toPath()) })
        rt.toolRegistry.names() shouldNotContain "save_report"
        rt.toolRegistry.names() shouldNotContain "my_day"
        rt.reportStore shouldBe null
        // a report outside the workspace is neither searched nor readable
        val stray = ReportStore(tempdir().toPath()).save("Zebra migration", "research", "Zebras migrate [1].", listOf(ReportSource(1, "https://z.example", null)), null, "m")
        runBlocking {
            rt.toolRegistry.get("session_search")!!.execute("""{"query":"zebra"}""") shouldNotContainText stray.id
            shouldThrow<IllegalArgumentException> { rt.toolRegistry.get("read_file")!!.execute("""{"path":"${stray.path}"}""") }
        }
    }

    test("reports(scheduleDir) moves only what my_day reads, not the runtime's own schedule dir") {
        val a = tempdir().toPath()
        val b = tempdir().toPath()
        val watch = ScheduledTask(name = "status-page", trigger = Trigger.Interval(600), mode = TaskMode.Watch("https://a.example"), prompt = "watch")
        TaskStore(b.resolve("tasks.json")).add(watch)
        ProposalStore(a.resolve("proposals.jsonl")).add(Proposal(sessionId = "s", title = "in-a", category = "c", rationale = "r", suggestedAction = "x"))
        val rt = runtime({ schedule(a); reports(tempdir().toPath(), scheduleDir = b) })
        runBlocking { rt.toolRegistry.get("my_day")!!.execute("{}") } shouldContain "status-page"
        rt.proposals().map { it.title } shouldBe listOf("in-a")
    }

    test("my_day returns the template with no lede, events from the supplier") {
        val rt = runtime({
            reports(tempdir().toPath(), scheduleDir = tempdir().toPath(), dayEvents = { from, to ->
                listOf(DayEvent("Dentist", from + 60_000, minOf(from + 120_000, to), false))
            })
        })
        val out = runBlocking { rt.toolRegistry.get("my_day")!!.execute("{}") }
        out shouldContain "Calendar (1)"
        out shouldContain "Dentist"
    }

    test("my_day with a calendar that throws still lists the day and ends with the unavailable line") {
        val sched = tempdir().toPath()
        TaskStore(sched.resolve("tasks.json")).add(ScheduledTask(name = "status-page", trigger = Trigger.Interval(600), mode = TaskMode.Watch("https://a.example"), prompt = "watch"))
        val rt = runtime({ reports(tempdir().toPath(), dayEvents = { _, _ -> error("denied") }, scheduleDir = sched) })
        val out = runBlocking { rt.toolRegistry.get("my_day")!!.execute("{}") }
        out shouldContain "status-page"
        out shouldEndWith "\n\n(calendar unavailable: denied)"
    }

    test("scheduleEngine passes the store: a saveReport task leaves a report") {
        val reportsDir = tempdir().toPath()
        val sched = tempdir().toPath()
        val llm = mockk<LLMProvider>()
        every { llm.stream(any()) } returns flowOf(StreamEvent.Content("Three advisories overnight."))
        val rt = runtime({ reports(reportsDir); schedule(sched) }, llm)
        val tasks = TaskStore(sched.resolve("tasks.json"))
        val task = tasks.add(ScheduledTask(name = "advisories", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "what is new?", saveReport = true))
        val engine = rt.scheduleEngine(tasks, RunLog(sched.resolve("runs.jsonl")), Notifier { _, _ -> })
        runBlocking { engine.runNow(task.id) }
        ReportStore(reportsDir).list().single().body shouldBe "Three advisories overnight."
    }
})
