package dev.sophi.cli

import com.github.ajalt.clikt.testing.test
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Step
import dev.sophi.flows.FlowEffects
import dev.sophi.flows.FlowRun
import dev.sophi.flows.GhStatus
import io.kotest.matchers.string.shouldNotContain
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Files
import java.nio.file.Path

/** Every agent and tool step works, saying which it was; questions are recorded. */
private class Effects : FlowEffects {
    val calls = mutableListOf<String>()
    override suspend fun agent(run: FlowRun, step: Step) = Result.success("agent ${step.id}").also { calls += step.id }
    override suspend fun tool(run: FlowRun, step: Step) = Result.success("tool ${step.id}").also { calls += step.id }
    override suspend fun ask(run: FlowRun, step: Step) { calls += "ask:${step.id}" }
    override suspend fun judge(run: FlowRun, question: String) = Result.success(false)
    override fun now() = System.currentTimeMillis()
}

class FlowCommandTest : FunSpec({
    class Rig {
        val home: Path = tempdir().toPath()
        val fx = Effects()
        val chats = mutableListOf<String>()
        var gh = GhStatus.READY
        fun run(args: String, stdin: String = "") = FlowCommand(effects = { fx }, chat = { _, p -> chats += p }, gh = { gh })
            .test("$args --home \"$home\"", stdin = stdin)
        val store get() = ArtifactStore(home.resolve("artifacts"))
        fun created(out: String) = Regex("art-[0-9a-f]{8}").find(out)!!.value
    }

    test("templates lists the bundled flows, and from-template makes one") {
        val r = Rig()
        r.run("templates").output shouldBe "invoices-to-sheet\nissue-worker\nmorning-check\nwatch-and-summarise\n"
        val out = r.run("from-template morning-check").output
        out shouldStartWith "Created flow art-"
        r.store.get(r.created(out))!!.kind shouldBe Kind.FLOW
        r.run("from-template nope").let { it.statusCode shouldBe 1; it.output shouldContain "No template nope" }
    }

    test("show gives the outline of the morning check") {
        val r = Rig()
        val id = r.created(r.run("from-template morning-check").output)
        r.run("show $id").output shouldBe """
            Morning check: starts on a timer (0 8 * * 1-5)
            → [agent] Check today's calendar
            → [exclusive] Any clashes?
                if ${'$'}{look.result} contains "clash":
                → [user] Ask me what to move
                → [end] Done
                otherwise:
                → [end] Done (above)

        """.trimIndent()
    }

    val toolFlow = """{"name":"Write it","start":{"type":"manual"},"steps":[
        {"id":"w","type":"tool","label":"Write the note","tool":"write_file","args":{"path":"a.txt","content":"hi"}},
        {"id":"e","type":"end","label":"Done"}],"links":[{"from":"w","to":"e"}]}"""

    test("approving a timer flow puts its timer in the flows' shared task list, not the CLI's schedule") {
        val r = Rig()
        val id = r.created(r.run("from-template morning-check").output)
        r.run("approve $id --yes").output shouldContain "Approved version 1."
        val task = dev.sophi.flows.flowTimerStore(r.home.resolve("flows")).list().single()
        (task.mode as dev.sophi.schedule.model.TaskMode.Flow).flowId shouldBe id
        dev.sophi.schedule.store.TaskStore(r.home.resolve("schedule").resolve("tasks.json")).list() shouldBe emptyList()
    }

    test("approve prints every tool step with its arguments, then asks") {
        val r = Rig()
        val id = r.store.create(Kind.FLOW, "Write it", null, toolFlow, Author.YOU).id
        r.run("approve $id", stdin = "n\n").output shouldBe """
            Approving "Write it" version 1 lets it run these tool steps exactly as written:
              Write the note: write_file {"path":"a.txt","content":"hi"}
            Approve? [y/N] Not approved.

        """.trimIndent()
        r.run("run $id").let { it.statusCode shouldBe 1; it.output shouldContain "approve this flow first" }
        r.run("approve $id", stdin = "y\n").output shouldContain "Approved version 1."
        r.run("run $id").output shouldMatch Regex("Flow Write it: run run-[0-9a-f]{8} done\n")
        r.fx.calls shouldBe listOf("w")
    }

    test("approve says a tool step that uses an earlier step's result is checked again when it runs") {
        val r = Rig()
        val filled = toolFlow.replace("\"content\":\"hi\"", "\"content\":\"${'$'}{w.result}\"")
        val id = r.store.create(Kind.FLOW, "Write it", null, filled, Author.YOU).id
        r.run("approve $id", stdin = "n\n").output shouldContain
            "Write the note: write_file {\"path\":\"a.txt\",\"content\":\"${'$'}{w.result}\"} (uses an earlier step's result, so it is checked again when it runs)"
    }

    test("run, runs, answer and stop") {
        val r = Rig()
        val id = r.created(r.run("from-template invoices-to-sheet").output)
        r.run("approve $id --yes").output shouldContain "Approved version 1."
        val ran = r.run("run $id").output
        ran shouldContain "waiting for you"
        val runId = Regex("run-[0-9a-f]{8}").find(ran)!!.value
        ran shouldContain "sophi flow answer $runId where"
        r.run("runs $id").output shouldContain "$runId  waiting for you"
        r.run("answer $runId where ~/Invoices").output shouldBe "Flow Invoices to a spreadsheet: run $runId done\n"
        r.fx.calls shouldBe listOf("ask:where", "read", "write")
        r.run("stop $runId").output shouldBe "Run $runId is already done.\n"
    }

    test("import refuses unsupported BPMN with the list, and exits 1") {
        val r = Rig()
        val f = r.home.resolve("bad.bpmn")
        Files.writeString(f, """<?xml version="1.0" encoding="UTF-8"?>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL" id="d"><bpmn:process id="p">
            <bpmn:startEvent id="s"/><bpmn:subProcess id="x"/><bpmn:intermediateCatchEvent id="m"><bpmn:messageEventDefinition/></bpmn:intermediateCatchEvent>
            </bpmn:process></bpmn:definitions>""")
        r.run("import \"$f\"").let { it.output shouldBe "Can't import: subProcess, messageEventDefinition\n"; it.statusCode shouldBe 1 }
    }

    test("export then import round-trips a flow") {
        val r = Rig()
        val id = r.created(r.run("from-template morning-check").output)
        val out = r.home.resolve("m.bpmn")
        r.run("export $id --out \"$out\"").output shouldBe "Saved $out\n"
        val imported = r.run("import \"$out\"").output
        imported shouldStartWith "Imported flow art-"
        r.store.latest(r.created(imported))!!.source shouldBe r.store.latest(id)!!.source
    }

    test("new asks SoPhi in a chat to make the flow") {
        val r = Rig()
        r.run("new \"check my inbox every morning\"")
        r.chats.single() shouldContain "check my inbox every morning"
        r.chats.single() shouldContain "flow_create"
    }

    test("list shows flows only") {
        val r = Rig()
        r.store.create(Kind.PAGE, "P", null, "<p/>", Author.YOU)
        val id = r.created(r.run("from-template morning-check").output)
        r.run("list").output shouldStartWith "$id  v1  timer  Morning check"
    }

    test("from-template issue-worker lists the values it needs, with an example") {
        val r = Rig()
        r.run("from-template issue-worker").let {
            it.statusCode shouldBe 1
            it.output shouldContain "repo=<value> label=<value> folder=<value>"
        }
        r.store.list() shouldBe emptyList()
    }

    test("from-template issue-worker fills the values, and says when gh isn't ready") {
        val r = Rig()
        val clone = Files.createDirectories(r.home.resolve("hello"))
        r.gh = GhStatus.MISSING
        val out = r.run("from-template issue-worker repo=octo/hello label=sophi folder=\"$clone\"").output
        out shouldContain "Created flow art-"
        out shouldContain "gh auth login"
        val source = r.store.latest(r.created(out))!!.source
        source shouldContain "octo/hello"
        source shouldContain clone.toString().replace("\\", "\\\\")
        source shouldNotContain "{{"
    }

    test("from-template refuses a folder that isn't there, and an unsafe value") {
        val r = Rig()
        r.run("from-template issue-worker repo=octo/hello label=sophi folder=\"${r.home.resolve("nope")}\"").let {
            it.statusCode shouldBe 1; it.output shouldContain "isn't a folder"
        }
        r.run("from-template issue-worker repo=octo/hello label=\"a\$(x)\" folder=\"${r.home}\"").let {
            it.statusCode shouldBe 1; it.output shouldContain "label:"
        }
        r.store.list() shouldBe emptyList()
    }
})
