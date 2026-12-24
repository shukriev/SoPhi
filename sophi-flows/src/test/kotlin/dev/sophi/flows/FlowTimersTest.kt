package dev.sophi.flows

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Start
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.engine.ScheduleEngine
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Path

class FlowTimersTest : FunSpec({
    val json = Json { encodeDefaults = true; explicitNulls = false }

    /** One SoPhi home (`~/.sophi`) shared by every host. */
    class Home(val dir: Path) {
        val flowsRoot: Path = dir.resolve("flows")
        val artifacts = ArtifactStore(dir.resolve("artifacts"))
        val approvals = Approvals(flowsRoot)
        val runs = RunStore(flowsRoot.resolve("runs"))
    }

    /** A process that runs flows: the app or the CLI daemon, each with its own effects, scheduler, timer engine and lease. */
    class Host(home: Home, val name: String) {
        val fx = FakeEffects()
        val engine = Engine(home.runs, flowsFrom(home.artifacts), fx)
        val scheduler = FlowScheduler(engine, home.artifacts, home.approvals, flowTimerStore(home.flowsRoot))
        val timers = ScheduleEngine(flowTimerStore(home.flowsRoot), flowTimerLog(home.flowsRoot), mockk(),
            ToolRegistry(), FileSessionManager(home.flowsRoot.resolve("$name-sessions")), Notifier { _, _ -> }, model = "m",
            contextWindowTokens = 100_000, runFlow = scheduler::fireScheduled)
        val lease = FlowTimerLease(home.flowsRoot)
        fun tick() = runBlocking { scheduler.tickTimers(lease, timers) }
    }

    fun timerFlow(h: Home): String {
        val src = json.encodeToString(Flow.serializer(),
            flowOf(agent("a"), end(), links = chain("a", "end")).copy(name = "Morning", start = Start("timer", cron = "0 9 * * *")))
        val id = h.artifacts.create(Kind.FLOW, "Morning", null, src, Author.YOU).id
        val v = h.artifacts.latest(id)!!
        h.approvals.approve(id, v.n, flowHash(v.source))
        return id
    }
    fun makeDue(h: Home) = flowTimerStore(h.flowsRoot).let { s -> s.list().forEach { t -> s.update(t.id) { it.copy(nextRunAtMs = 0) } } }

    test("the lease is held by one holder at a time and freed on close") {
        val root = tempdir().toPath()
        val app = FlowTimerLease(root)
        val cli = FlowTimerLease(root)
        app.tryAcquire() shouldBe true
        app.tryAcquire() shouldBe true // already held: still true
        cli.tryAcquire() shouldBe false
        app.held shouldBe true
        cli.held shouldBe false
        app.close()
        app.held shouldBe false
        cli.tryAcquire() shouldBe true
        cli.close()
        app.tryAcquire() shouldBe true // reusable after close
        app.close()
    }

    test("two hosts on one flow home: the flow's timer fires once") {
        val home = Home(tempdir().toPath())
        val app = Host(home, "app")
        val cli = Host(home, "cli")
        val id = timerFlow(home)
        app.scheduler.sync(id)
        cli.scheduler.sync(id) // approved in both places: still one task
        flowTimerStore(home.flowsRoot).list().size shouldBe 1
        makeDue(home)

        app.tick() shouldBe true
        cli.tick() shouldBe false
        makeDue(home)
        cli.tick() shouldBe false // the app still holds the lease: the CLI fires nothing
        app.fx.calls shouldBe listOf("a")
        cli.fx.calls shouldBe emptyList()
        app.lease.close()
    }

    test("the CLI picks up the timers once the app's lease is gone") {
        val home = Home(tempdir().toPath())
        val app = Host(home, "app")
        val cli = Host(home, "cli")
        app.scheduler.sync(timerFlow(home))
        app.tick() shouldBe true
        app.lease.close() // the app quits
        makeDue(home)
        cli.tick() shouldBe true
        cli.fx.calls shouldBe listOf("a")
        cli.lease.close()
    }

    test("a flow whose timer was in either host's own schedule is adopted into the shared one") {
        val home = Home(tempdir().toPath())
        val host = Host(home, "app")
        val inCli = timerFlow(home)
        val inApp = timerFlow(home)
        val cliTasks = TaskStore(home.dir.resolve("schedule").resolve("tasks.json"))
        val appTasks = TaskStore(home.dir.resolve("companion").resolve("tasks.json"))
        cliTasks.add(ScheduledTask(name = "flow: Morning", trigger = Trigger.Cron("0 9 * * *"), mode = TaskMode.Flow(inCli), prompt = "Run flow Morning"))
        val other = cliTasks.add(ScheduledTask(name = "news", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "news"))
        appTasks.add(ScheduledTask(name = "flow: Morning", trigger = Trigger.Cron("0 9 * * *"), mode = TaskMode.Flow(inApp), prompt = "Run flow Morning"))

        host.scheduler.adopt(cliTasks) shouldBe 1
        host.scheduler.adopt(appTasks) shouldBe 1

        cliTasks.list().map { it.id } shouldBe listOf(other.id)
        appTasks.list() shouldBe emptyList()
        flowTimerStore(home.flowsRoot).list().map { (it.mode as TaskMode.Flow).flowId }.toSet() shouldBe setOf(inCli, inApp)
    }
})
