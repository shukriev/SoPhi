package dev.sophi.artifacts.export

import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Deny
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.artifacts.kinds.MORNING_CHECK
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json

class BpmnTest : FunSpec({
    fun fixture(name: String) = BpmnTest::class.java.getResource("/bpmn/$name")!!.readText()
    fun ok(xml: String): Flow = fromBpmn(xml).let { it.shouldBeInstanceOf<Imported.Ok>(); it.flow }
    val morning = Kinds.flow((Kinds.check(Kind.FLOW, Json.parseToJsonElement(MORNING_CHECK), isDiagram = { false }) as Checked.Ok).canonical)
    val supported = listOf("tasks-and-choice.bpmn", "timers-and-parallel.bpmn", "watch-and-error.bpmn")

    test("the morning check survives a round trip") { ok(toBpmn(morning)) shouldBe morning }

    test("an agent step's deny list survives a round trip") {
        val f = morning.copy(steps = morning.steps.map { if (it.type == "agent") it.copy(deny = listOf(Deny("bash", "git push*"), Deny("send_email"))) else it })
        ok(toBpmn(f)) shouldBe f
    }

    test("every supported fixture imports, validates and survives a round trip") {
        for (name in supported) {
            val f = ok(fixture(name))
            val again = ok(toBpmn(f))
            again shouldBe f
            val checked = Kinds.check(Kind.FLOW, Json.encodeToJsonElement(Flow.serializer(), f), isDiagram = { false })
            // A plain Camunda service task names no SoPhi tool: it imports, and validation says what to fill in.
            if (name == "tasks-and-choice.bpmn") checked shouldBe Checked.Invalid(listOf("step \"Activity_0file\": a tool step needs a tool"))
            else checked.shouldBeInstanceOf<Checked.Ok>()
        }
    }

    test("the Camunda fixtures map element by element") {
        val tasks = ok(fixture("tasks-and-choice.bpmn"))
        tasks.name shouldBe "Invoice check"
        tasks.start.type shouldBe "manual"
        tasks.steps.map { it.type } shouldContainExactly listOf("agent", "exclusive", "user", "tool", "end")
        tasks.steps[0].goal shouldBe "Read the invoice"
        tasks.steps[2].question shouldBe "Approve payment"
        tasks.links.single { it.default }.to shouldBe "Activity_0file"
        tasks.links.single { it.condition != null }.condition shouldBe "\${Activity_0read.result} > 1000"

        val timers = ok(fixture("timers-and-parallel.bpmn"))
        timers.start.cron shouldBe "0 9 * * 1"
        timers.steps.single { it.type == "wait" }.waitMinutes shouldBe 15
        timers.steps.count { it.type == "parallel" } shouldBe 2

        val watch = ok(fixture("watch-and-error.bpmn"))
        watch.start.url shouldBe "https://example.com/price"
        val save = watch.steps.first()
        save.tool shouldBe "write_file"
        save.args.toString() shouldBe """{"path":"price.txt"}"""
        save.retries shouldBe 2
        save.onError shouldBe "Activity_tell"
        watch.links.none { it.from == "Event_err" } shouldBe true
    }

    test("unsupported elements are refused with a deduplicated list") {
        fromBpmn(fixture("unsupported.bpmn")) shouldBe Imported.Refused(listOf("subProcess", "messageEventDefinition"))
    }

    test("the export draws every step and every link") {
        val xml = toBpmn(morning)
        for (s in morning.steps) xml shouldContain "bpmnElement=\"${s.id}\""
        Regex("<bpmndi:BPMNShape ").findAll(xml).count() shouldBe morning.steps.size + 1 // + the start event
        Regex("<bpmndi:BPMNEdge ").findAll(xml).count() shouldBe morning.links.size + 1 // + the start's link
        xml shouldContain "xmlns:sophi=\"https://sophiloop.com/schema/bpmn/1\""
        xml shouldContain "<bpmn:timeCycle xsi:type=\"bpmn:tFormalExpression\">0 8 * * 1-5</bpmn:timeCycle>"
    }

    test("an export uses the positions it is given") {
        val xml = toBpmn(morning, morning.steps.associate { it.id to Pos(1000.0, 2000.0, 100.0, 80.0) })
        xml shouldContain "x=\"1000\" y=\"2000\""
    }

    test("a document with a DTD is refused, never fetched (XXE)") {
        val evil = """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]>
            <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"><bpmn:process id="p" name="&x;"/></bpmn:definitions>"""
        val r = fromBpmn(evil)
        r.shouldBeInstanceOf<Imported.Refused>()
        r.unsupported.joinToString() shouldNotContain "root:"
    }

    test("layered layout: ranks 180 px apart left to right, rows 100 px apart") {
        val p = layeredLayout(morning)
        val look = p.getValue("look"); val any = p.getValue("any"); val tell = p.getValue("tell"); val done = p.getValue("done")
        (any.x + any.w / 2) - (look.x + look.w / 2) shouldBe 180.0
        (tell.x + tell.w / 2) - (any.x + any.w / 2) shouldBe 180.0
        // done is after tell (longest path), not beside it.
        (done.x + done.w / 2) - (tell.x + tell.w / 2) shouldBe 180.0
    }

    test("layered layout: two steps on one rank sit 100 px apart in order of appearance") {
        val f = ok(fixture("timers-and-parallel.bpmn"))
        val p = layeredLayout(f)
        val mail = p.getValue("Activity_mail"); val cal = p.getValue("Activity_cal")
        mail.x shouldBe cal.x
        (cal.y + cal.h / 2) - (mail.y + mail.h / 2) shouldBe 100.0
    }
})
