package dev.sophi.flows

import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.artifacts.kinds.first
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class IssueWorkerTest : FunSpec({
    val values = mapOf("repo" to "octo/hello", "label" to "sophi", "folder" to "/code/hello")
    fun flow(): Flow {
        val text = FlowTemplates.fill(FlowTemplates.get("issue-worker")!!, values)
        return Kinds.flow((Kinds.check(Kind.FLOW, Json.parseToJsonElement(text), isDiagram = { false }) as Checked.Ok).canonical)
    }

    class Rig(flow: Flow) {
        val fx = FakeEffects()
        val engine = Engine(RunStore(tempdir().toPath()), { _, _ -> flow }, fx)
        fun reply(step: String, vararg r: String) { fx.replies[step] = ArrayDeque(r.map { Result.success(it) }) }
        fun start() = runBlocking { engine.advance(engine.start("art-00000001", 1, "h", triggered = true).id) }
        fun answer(run: FlowRun, step: String, a: String) = runBlocking { engine.answer(run.id, step, a) }
    }
    fun rig(): Rig = Rig(flow()).apply {
        reply("gh", "Logged in to github.com account octo")
        reply("pick", "Picked the oldest one.\nISSUE 12 https://github.com/octo/hello/issues/12")
        reply("test", "PASS 40 tests")
    }

    test("it takes a repo, a label and a folder, and watches on a timer") {
        FlowTemplates.params("issue-worker") shouldBe listOf("repo", "label", "folder")
        val f = flow()
        f.start.type shouldBe "timer"
        f.first()!!.let { it.type shouldBe "tool"; it.tool shouldBe "bash"; it.args.toString() shouldContain "gh auth status" }
        f.steps.first { it.id == "pick" }.goal!!.let { it shouldContain "--repo octo/hello"; it shouldContain "sophi" }
        f.steps.first { it.id == "work" }.goal!! shouldContain "/code/hello"
    }

    test("gh missing or logged out: it says so and does nothing else") {
        val r = rig()
        r.reply("gh", "gh: command not found\nCommand exited with code 127")
        val run = r.start()
        run.status shouldBe RunStatus.WAITING_FOR_YOU
        r.fx.calls shouldContainExactly listOf("gh")
        run.pendingQuestion("nogh")!!.first shouldContain "gh auth login"
        r.answer(run, "nogh", "OK").status shouldBe RunStatus.DONE
    }

    test("no labelled issue: the run ends without touching anything") {
        val r = rig()
        r.reply("pick", "NONE: no open issue labelled sophi")
        r.start().status shouldBe RunStatus.DONE
        r.fx.calls shouldContainExactly listOf("gh", "pick")
    }

    test("an issue: plans, works, tests, then stops to ask before pushing") {
        val r = rig()
        val run = r.start()
        run.status shouldBe RunStatus.WAITING_FOR_YOU
        r.fx.calls shouldContainExactly listOf("gh", "pick", "plan", "work", "test")
        run.pendingQuestion("ask")!!.second shouldBe listOf("Yes", "No")
    }

    test("No: it keeps the branch local and never pushes") {
        val r = rig()
        val done = r.answer(r.start(), "ask", "No")
        done.status shouldBe RunStatus.DONE
        r.fx.calls shouldNotContain "push"
    }

    test("Yes: it pushes and opens the pull request, once") {
        val r = rig()
        r.answer(r.start(), "ask", "yes").status shouldBe RunStatus.DONE
        r.fx.calls.count { it == "push" } shouldBe 1
    }

    test("tests fail: it asks you; Try again works it again, Leave it stops without pushing") {
        val r = rig()
        r.reply("test", "FAIL 2 tests", "FAIL 1 test")
        val first = r.start()
        first.pendingQuestion("failed")!!.second shouldBe listOf("Try again", "Leave it")
        val again = r.answer(first, "failed", "Try again")
        r.fx.calls.count { it == "work" } shouldBe 2
        r.answer(again, "failed", "Leave it").status shouldBe RunStatus.DONE
        r.fx.calls shouldNotContain "push"
    }

    test("every way to push goes through your Yes") {
        val f = flow()
        // Drop the Yes link: push must then be unreachable.
        val cut = f.links.filterNot { it.to == "push" && it.condition == "\${ask.answer} == \"Yes\"" }
        val next = cut.groupBy({ it.from }, { it.to })
        val seen = mutableSetOf(f.first()!!.id)
        val todo = ArrayDeque(seen)
        while (todo.isNotEmpty()) next[todo.removeFirst()].orEmpty().forEach { if (seen.add(it)) todo += it }
        seen shouldNotContain "push"
        f.steps.filter { it.onError != null }.map { it.onError } shouldNotContain "push"
    }
})
