package dev.sophi.flows

import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Link
import dev.sophi.artifacts.kinds.Start
import dev.sophi.artifacts.kinds.Step
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Agent and tool steps answer from [replies] (a Result per call, by step id); the rest is recorded. */
class FakeEffects : FlowEffects {
    var clock = 1_000_000L
    val calls = mutableListOf<String>()
    val replies = HashMap<String, ArrayDeque<Result<String>>>()
    val asked = mutableListOf<String>()
    val questions = mutableListOf<String?>()
    var judgeSays: Result<Boolean> = Result.success(false)
    var onCall: (String) -> Unit = {}

    private fun reply(step: Step): Result<String> {
        calls += step.id
        onCall(step.id)
        return replies[step.id]?.removeFirstOrNull() ?: Result.success("${step.id} ok")
    }
    override suspend fun agent(run: FlowRun, step: Step) = reply(step)
    override suspend fun tool(run: FlowRun, step: Step) = reply(step)
    override suspend fun ask(run: FlowRun, step: Step) { asked += step.id; questions += step.question }
    override suspend fun judge(run: FlowRun, question: String): Result<Boolean> { calls += "judge:$question"; return judgeSays }
    override fun now() = clock
}

fun agent(id: String, retries: Int = 0, onError: String? = null) = Step(id, "agent", id.uppercase(), goal = "do $id", retries = retries, onError = onError)
fun tool(id: String) = Step(id, "tool", id.uppercase(), tool = "write_file")
fun end(id: String = "end") = Step(id, "end", "End")
fun flowOf(vararg steps: Step, links: List<Link>) = Flow("F", Start("manual"), steps.toList(), links)
fun chain(vararg ids: String) = ids.toList().zipWithNext { a, b -> Link(a, b) }

class EngineTest : FunSpec({
    class Rig(vararg flows: Flow) {
        val fx = FakeEffects()
        val store = RunStore(tempdir().toPath())
        val versions = flows.toList()
        val engine = Engine(store, { _, v -> versions[v - 1] }, fx)
        fun run(version: Int = 1) = runBlocking { engine.start("art-00000001", version, "h$version").let { engine.advance(it.id) } }
    }

    test("a linear flow reaches DONE, running each step once in order") {
        val r = Rig(flowOf(agent("a"), tool("b"), end(), links = chain("a", "b", "end")))
        val run = r.run()
        run.status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("a", "b")
        run.results.getValue("b").result shouldBe "b ok"
        run.tokens shouldBe emptyList()
    }

    val gate = Step("x", "exclusive", "X")
    fun branchy(vararg out: Link) = flowOf(agent("a"), gate, agent("yes"), agent("no"), end(),
        links = listOf(Link("a", "x")) + out + chain("yes", "end") + chain("no", "end"))

    test("an exclusive gateway takes the first condition that holds") {
        val r = Rig(branchy(Link("x", "yes", condition = "\${a.result} contains \"ok\""), Link("x", "no", default = true)))
        r.run().status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("a", "yes")
    }
    test("an exclusive gateway asks the model on an ask link") {
        val r = Rig(branchy(Link("x", "yes", ask = "Is it urgent?"), Link("x", "no", default = true)))
        r.fx.judgeSays = Result.success(true)
        r.run()
        r.fx.calls shouldContainExactly listOf("a", "judge:Is it urgent?", "yes")
    }
    test("a reply the judge didn't understand counts as no and is recorded on the gateway") {
        val r = Rig(branchy(Link("x", "yes", ask = "Is it urgent?"), Link("x", "no", default = true)))
        r.fx.judgeSays = Result.failure(IllegalStateException("didn't understand the reply \"Probably yes\" to \"Is it urgent?\", so took it as no"))
        val run = r.run()
        r.fx.calls shouldContainExactly listOf("a", "judge:Is it urgent?", "no")
        run.results.getValue("x").result shouldBe "no"
        run.results.getValue("x").note shouldBe "didn't understand the reply \"Probably yes\" to \"Is it urgent?\", so took it as no"
    }
    test("an exclusive gateway falls back to the default, wherever it is listed") {
        val r = Rig(branchy(Link("x", "no", default = true), Link("x", "yes", condition = "\${a.result} == \"nope\"")))
        r.run()
        r.fx.calls shouldContainExactly listOf("a", "no")
    }

    val split = Step("p", "parallel", "Split")
    val join = Step("j", "parallel", "Join")
    fun parallel(b: Step = agent("b")) = flowOf(split, agent("a"), b, join, agent("after"), end(),
        links = listOf(Link("p", "a"), Link("p", "b"), Link("a", "j"), Link("b", "j"), Link("j", "after"), Link("after", "end")))

    test("a parallel split runs both branches and the join waits for both") {
        val r = Rig(parallel())
        val run = r.run()
        run.status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("a", "b", "after")
    }
    test("a join where one branch fails fails the run, and the join never runs") {
        val r = Rig(parallel())
        r.fx.replies["b"] = ArrayDeque(listOf(Result.failure(Exception("disk full"))))
        val run = r.run()
        run.status shouldBe RunStatus.FAILED
        run.error shouldBe "B failed: disk full"
        r.fx.calls shouldContainExactly listOf("a", "b")
    }
    test("a branch whose error goes elsewhere leaves the join waiting: the run fails and says why") {
        val r = Rig(flowOf(split, agent("a"), agent("b", onError = "fix"), join, agent("fix"), end(), end("end2"),
            links = listOf(Link("p", "a"), Link("p", "b"), Link("a", "j"), Link("b", "j"), Link("j", "end"), Link("fix", "end2"))))
        r.fx.replies["b"] = ArrayDeque(listOf(Result.failure(Exception("no"))))
        val run = r.run()
        run.status shouldBe RunStatus.FAILED
        run.error shouldBe "Join waited for a branch that went another way"
    }

    test("a failing step retries, then goes to onError") {
        val r = Rig(flowOf(agent("a", retries = 2, onError = "fix"), end(), agent("fix"), end("end2"),
            links = chain("a", "end") + chain("fix", "end2")))
        r.fx.replies["a"] = ArrayDeque(List(3) { Result.failure(Exception("timeout")) })
        val run = r.run()
        run.status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("a", "a", "a", "fix")
        run.results.getValue("a").status shouldBe "failed"
        run.results.getValue("a").attempts shouldBe 3
    }
    test("a retry that works carries on") {
        val r = Rig(flowOf(agent("a", retries = 1), end(), links = chain("a", "end")))
        r.fx.replies["a"] = ArrayDeque(listOf(Result.failure(Exception("timeout")), Result.success("fine")))
        r.run().status shouldBe RunStatus.DONE
    }

    test("a wait parks the run; advance after the clock moves continues it") {
        val r = Rig(flowOf(agent("a"), Step("w", "wait", "Wait", waitMinutes = 10), agent("b"), end(), links = chain("a", "w", "b", "end")))
        val parked = r.run()
        parked.status shouldBe RunStatus.WAITING_FOR_TIME
        parked.waitingUntilMs shouldBe mapOf("w" to r.fx.clock + 600_000)
        runBlocking { r.engine.advance(parked.id) }.status shouldBe RunStatus.WAITING_FOR_TIME
        r.fx.clock += 600_000
        val done = runBlocking { r.engine.advance(parked.id) }
        done.status shouldBe RunStatus.DONE
        done.waitingUntilMs shouldBe emptyMap()
        r.fx.calls shouldContainExactly listOf("a", "b")
    }
    test("wait until a time of day: the next one after now, in the given zone") {
        val zone = ZoneOffset.UTC
        val now = LocalDateTime.of(2026, 12, 20, 10, 0).toInstant(zone).toEpochMilli()
        nextClockTime(now, "09:30", zone) shouldBe LocalDateTime.of(2026, 12, 21, 9, 30).toInstant(zone).toEpochMilli()
        nextClockTime(now, "11:15", zone) shouldBe LocalDateTime.of(2026, 12, 20, 11, 15).toInstant(zone).toEpochMilli()
    }

    test("a user step parks the run; the answer continues it and gateways read it") {
        val ask = Step("q", "user", "Q", question = "Go on?", choices = listOf("Yes", "No"))
        val r = Rig(flowOf(ask, gate, agent("yes"), agent("no"), end(),
            links = listOf(Link("q", "x"), Link("x", "yes", condition = "\${q.answer} == \"Yes\""), Link("x", "no", default = true)) +
                chain("yes", "end") + chain("no", "end")))
        val parked = r.run()
        parked.status shouldBe RunStatus.WAITING_FOR_YOU
        r.fx.asked shouldBe listOf("q")
        val done = runBlocking { r.engine.answer(parked.id, "q", "Yes") }
        done.status shouldBe RunStatus.DONE
        done.results.getValue("q").answer shouldBe "Yes"
        r.fx.calls shouldContainExactly listOf("yes")
    }
    test("a user step's question shows earlier results; what came in is not expanded again") {
        val r = Rig(flowOf(agent("sum"), Step("q", "user", "Q", question = "Changes: \${sum.result}. Ok? \${nope.result}", choices = listOf("ok")), end(),
            links = chain("sum", "q", "end")))
        r.fx.replies["sum"] = ArrayDeque(listOf(Result.success("price up \${sum.result}")))
        val parked = r.run()
        r.fx.questions shouldBe listOf("Changes: price up \${sum.result}. Ok? \${nope.result}")
        parked.results.getValue("q").result shouldBe "Changes: price up \${sum.result}. Ok? \${nope.result}"
    }
    test("an answer that isn't one of the choices is refused") {
        val r = Rig(flowOf(Step("q", "user", "Q", question = "Go on?", choices = listOf("Yes", "No")), end(), links = chain("q", "end")))
        val parked = r.run()
        runCatching { runBlocking { r.engine.answer(parked.id, "q", "Maybe") } }.exceptionOrNull()!!.message shouldBe
            "Answer one of: Yes, No"
    }

    test("restart: an agent step left running is retried once") {
        val r = Rig(flowOf(agent("a"), end(), links = chain("a", "end")))
        val run = runBlocking { r.engine.start("art-00000001", 1, "h1") }
        r.store.save(run.copy(results = mapOf("a" to StepOutcome("started", attempts = 1))))
        runBlocking { r.engine.resumeAll() }
        r.store.load(run.id)!!.status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("a")
    }
    test("restart: an agent step left running a second time fails the run with the reason") {
        val r = Rig(flowOf(agent("a"), end(), links = chain("a", "end")))
        val run = runBlocking { r.engine.start("art-00000001", 1, "h1") }
        r.store.save(run.copy(results = mapOf("a" to StepOutcome("started", attempts = 1, restarts = 1))))
        runBlocking { r.engine.resumeAll() }
        val after = r.store.load(run.id)!!
        after.status shouldBe RunStatus.FAILED
        after.error shouldBe "SoPhi was stopped twice while running A, so it wasn't tried again"
        r.fx.calls shouldBe emptyList()
    }
    test("restart: a tool step left running is not retried; the run asks you") {
        val r = Rig(flowOf(tool("t"), end(), links = chain("t", "end")))
        val run = runBlocking { r.engine.start("art-00000001", 1, "h1") }
        r.store.save(run.copy(results = mapOf("t" to StepOutcome("started", attempts = 1))))
        runBlocking { r.engine.resumeAll() }
        val parked = r.store.load(run.id)!!
        parked.status shouldBe RunStatus.WAITING_FOR_YOU
        r.fx.calls shouldBe emptyList()
        parked.pendingQuestion("t") shouldBe ("SoPhi was stopped while running T. Did it finish?" to RESTART_CHOICES)
        r.fx.asked shouldBe listOf("t")
        runBlocking { r.engine.answer(run.id, "t", "No, run it again") }.status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("t")
    }
    test("restart: 'Yes, it finished' carries on without running the tool; 'Stop the flow' stops") {
        for ((choice, status) in listOf("Yes, it finished" to RunStatus.DONE, "Stop the flow" to RunStatus.STOPPED)) {
            val r = Rig(flowOf(tool("t"), end(), links = chain("t", "end")))
            val run = runBlocking { r.engine.start("art-00000001", 1, "h1") }
            r.store.save(run.copy(results = mapOf("t" to StepOutcome("started", attempts = 1))))
            runBlocking { r.engine.resumeAll() }
            runBlocking { r.engine.answer(run.id, "t", choice) }.status shouldBe status
            r.fx.calls shouldBe emptyList()
        }
    }

    test("a run is pinned to the version it started with") {
        val v1 = flowOf(agent("a"), Step("w", "wait", "Wait", waitMinutes = 1), agent("b"), end(), links = chain("a", "w", "b", "end"))
        val v2 = flowOf(agent("a"), Step("w", "wait", "Wait", waitMinutes = 1), agent("c"), end(), links = chain("a", "w", "c", "end"))
        val r = Rig(v1, v2)
        val parked = r.run(version = 1)
        r.fx.clock += 60_000
        runBlocking { r.engine.advance(parked.id) }.status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("a", "b")
        r.store.load(parked.id)!!.version shouldBe 1
    }

    test("the step limit stops a loop") {
        val loop = flowOf(agent("s"), agent("a"), gate, end(),
            links = listOf(Link("s", "a"), Link("a", "x"), Link("x", "a", condition = "\"go\" == \"go\""), Link("x", "end", default = true)))
        val run = Rig(loop).run()
        run.status shouldBe RunStatus.FAILED
        run.error shouldBe "This flow ran 200 steps; stopped in case it's looping"
        run.stepsTaken shouldBe Engine.MAX_STEPS
    }

    test("state is saved before a step runs (it shows as started) and after") {
        val r = Rig(flowOf(agent("a"), end(), links = chain("a", "end")))
        var during: StepOutcome? = null
        r.fx.onCall = { during = r.store.list().single().results["a"] }
        r.run()
        during!!.status shouldBe "started"
        r.store.list().single().results.getValue("a").status shouldBe "done"
    }

    test("stop ends a waiting run") {
        val r = Rig(flowOf(Step("q", "user", "Q", question = "?"), end(), links = chain("q", "end")))
        val parked = r.run()
        r.engine.stop(parked.id).status shouldBe RunStatus.STOPPED
        runBlocking { r.engine.advance(parked.id) }.status shouldBe RunStatus.STOPPED
    }

    test("stop while a step is running: the run stays stopped and no later step runs") {
        val r = Rig(flowOf(agent("a"), tool("b"), end(), links = chain("a", "b", "end")))
        val run = runBlocking { r.engine.start("art-00000001", 1, "h1") }
        r.fx.onCall = { if (it == "a") r.engine.stop(run.id) }
        runBlocking { r.engine.advance(run.id) }.status shouldBe RunStatus.STOPPED
        r.store.load(run.id)!!.status shouldBe RunStatus.STOPPED
        r.fx.calls shouldContainExactly listOf("a")
    }

    test("dueRuns leaves alone a waiting run another live process owns") {
        val r = Rig(flowOf(Step("w", "wait", "Wait", waitMinutes = 1), tool("b"), end(), links = chain("w", "b", "end")))
        val other = Engine(r.store, { _, v -> r.versions[v - 1] }, r.fx, pid = 1, alive = { it == 2L })
        val parked = r.run()
        r.fx.clock += 60_000
        r.store.save(parked.copy(owner = 2))
        other.dueRuns() shouldBe emptyList()
        r.store.save(parked.copy(owner = 3)) // 3 is gone
        other.dueRuns().map { it.id } shouldBe listOf(parked.id)
    }

    test("resumeAll leaves alone a run another live process is running") {
        val r = Rig(flowOf(tool("t"), end(), links = chain("t", "end")))
        val other = Engine(r.store, { _, v -> r.versions[v - 1] }, r.fx, pid = 1, alive = { it == 2L })
        val run = other.start("art-00000001", 1, "h1")
        r.store.save(run.copy(owner = 2, results = mapOf("t" to StepOutcome("started", attempts = 1))))
        runBlocking { other.resumeAll() }
        r.store.load(run.id)!!.results.getValue("t").status shouldBe "started"
        r.store.save(run.copy(owner = 3, results = mapOf("t" to StepOutcome("started", attempts = 1)))) // 3 is gone
        runBlocking { other.resumeAll() }
        r.store.load(run.id)!!.status shouldBe RunStatus.WAITING_FOR_YOU
    }
})
