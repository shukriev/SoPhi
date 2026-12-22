package dev.sophi.flows

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Start
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class ApprovalsTest : FunSpec({
    test("flowHash is the sha256 hex of the canonical source") {
        flowHash("abc") shouldBe "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    }

    test("approve records one version per flow; a later approval replaces it; files survive a new instance") {
        val dir = tempdir().toPath()
        Approvals(dir).approvedHash("art-00000001") shouldBe null
        Approvals(dir).approve("art-00000001", 1, "h1")
        Approvals(dir).approve("art-00000001", 3, "h3")
        Approvals(dir).approvedHash("art-00000001") shouldBe (3 to "h3")
    }

    class Rig {
        val dir = tempdir().toPath()
        val artifacts = ArtifactStore(dir.resolve("artifacts"))
        val approvals = Approvals(dir)
        val tasks = TaskStore(dir.resolve("tasks.json"))
        val fx = FakeEffects()
        val runs = RunStore(dir.resolve("runs"))
        val engine = Engine(runs, flowsFrom(artifacts), fx)
        val scheduler = FlowScheduler(engine, artifacts, approvals, tasks)
        val json = Json { encodeDefaults = true; explicitNulls = false }
        fun source(start: Start) = json.encodeToString(Flow.serializer(),
            flowOf(agent("a"), end(), links = chain("a", "end")).copy(name = "Morning", start = start))
        fun create(start: Start = Start("manual")) = artifacts.create(Kind.FLOW, "Morning", null, source(start), Author.YOU).id
        fun approve(id: String) {
            val v = artifacts.latest(id)!!
            approvals.approve(id, v.n, flowHash(v.source))
        }
    }

    test("fire without an approval refuses") {
        val r = Rig()
        val id = r.create()
        runCatching { runBlocking { r.scheduler.fire(id) } }.exceptionOrNull()!!.message shouldBe "approve this flow first"
    }

    test("fire after the flow changed since its approval refuses") {
        val r = Rig()
        val id = r.create()
        r.approve(id)
        r.artifacts.save(id, 1, r.source(Start("timer", cron = "0 9 * * *")), Author.YOU)
        runCatching { runBlocking { r.scheduler.fire(id) } }.exceptionOrNull()!!.message shouldContain "changed after it was approved"
    }

    test("fire runs the approved version") {
        val r = Rig()
        val id = r.create()
        r.approve(id)
        val run = runBlocking { r.scheduler.fire(id) }
        run.status shouldBe RunStatus.DONE
        run.triggered shouldBe true
        r.fx.calls shouldBe listOf("a")
        describe(run, "Morning") shouldBe "Flow Morning: run ${run.id} done"
    }

    test("a scheduled fire gives the run's line when it ends, and throws it when the run failed, so the schedule records a failure") {
        val r = Rig()
        val id = r.create()
        r.approve(id)
        runBlocking { r.scheduler.fireScheduled(id) } shouldContain "Flow Morning: run run-"
        r.fx.replies["a"] = ArrayDeque(listOf(Result.failure(IllegalStateException("no network"))))
        val e = runCatching { runBlocking { r.scheduler.fireScheduled(id) } }.exceptionOrNull()!!
        e.message shouldContain "failed: A failed: no network"
    }

    test("sync adds a schedule task for a timer start, updates it for a watch, removes it for manual or no approval") {
        val r = Rig()
        val id = r.create(Start("timer", cron = "0 9 * * 1-5"))
        r.scheduler.sync(id)
        r.tasks.list().size shouldBe 0 // not approved yet
        r.approve(id)
        r.scheduler.sync(id)
        val task = r.tasks.list().single()
        task.trigger shouldBe Trigger.Cron("0 9 * * 1-5")
        task.mode shouldBe TaskMode.Flow(id)

        r.artifacts.save(id, 1, r.source(Start("watch", url = "https://example.com/p")), Author.YOU)
        r.approve(id)
        r.scheduler.sync(id)
        val watch = r.tasks.list().single()
        watch.id shouldBe task.id
        watch.mode shouldBe TaskMode.Flow(id, watchUrl = "https://example.com/p")
        watch.toolGrants shouldBe setOf("fetch_url")

        r.artifacts.save(id, 2, r.source(Start("manual")), Author.YOU)
        r.approve(id)
        r.scheduler.sync(id)
        r.tasks.list().size shouldBe 0
    }

    test("an edit after approval drops the old schedule task the next time it fires; approving again brings it back") {
        val r = Rig()
        val id = r.create(Start("timer", cron = "0 9 * * *"))
        r.approve(id)
        r.scheduler.sync(id)
        r.tasks.list().size shouldBe 1
        r.artifacts.save(id, 1, r.source(Start("timer", cron = "0 10 * * *")), Author.YOU)
        runCatching { runBlocking { r.scheduler.fireScheduled(id) } }.exceptionOrNull()!!.message shouldContain "approve it again"
        r.tasks.list().size shouldBe 0
        r.approve(id)
        r.scheduler.sync(id)
        r.tasks.list().single().trigger shouldBe Trigger.Cron("0 10 * * *")
    }

    test("tick advances runs whose wait is over") {
        val r = Rig()
        val src = r.json.encodeToString(Flow.serializer(), flowOf(dev.sophi.artifacts.kinds.Step("w", "wait", "Wait", waitMinutes = 1), agent("b"), end(),
            links = chain("w", "b", "end")))
        val id = r.artifacts.create(Kind.FLOW, "W", null, src, Author.YOU).id
        r.approve(id)
        runBlocking { r.scheduler.fire(id) }.status shouldBe RunStatus.WAITING_FOR_TIME
        r.fx.clock += 60_000
        runBlocking { r.scheduler.tick() }
        r.runs.list().single().status shouldBe RunStatus.DONE
    }
})
