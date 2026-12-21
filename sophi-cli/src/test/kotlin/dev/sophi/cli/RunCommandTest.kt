package dev.sophi.cli

import dev.sophi.core.dryrun.PlanStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class RunCommandTest : FunSpec({
    test("parseInputs") {
        parseInputs("name=Ari Novak group=eng") shouldBe mapOf("name" to "Ari Novak", "group" to "eng")
        parseInputs("""name="Quinn Tempest" email=q@acme.test""") shouldBe mapOf("name" to "Quinn Tempest", "email" to "q@acme.test")
    }
    test("parseRunArgs") {
        parseRunArgs(listOf("--name", "Ari Novak", "--email=a@b.c"), listOf("group=eng")) shouldBe
            mapOf("name" to "Ari Novak", "email" to "a@b.c", "group" to "eng")
    }

    fun fx() = runbookFixture().also { it.rt.saveRunbook("plan_q", "offboard", mapOf("name" to "Quinn Tempest"), "Offboard a person") }

    test("not a terminal: saves the pending plan, last line ends with its id, exit 0") {
        val f = fx(); val out = mutableListOf<String>()
        runAction(f.rt, "offboard", mapOf("name" to "Ari Novak"), interactive = false, NoEscInput, out::add) shouldBe 0
        val plan = f.rt.plans().single { it.id != "plan_q" }
        out.last() shouldBe "Saved for approval: sophi plans approve ${plan.id}"
        out.joinToString("\n") shouldNotContain "Approve all"
        plan.status shouldBe PlanStatus.PENDING
        f.disable.calls shouldBe emptyList()
    }

    test("stopped: exit 2, the reason printed, no plan") {
        val f = fx(); val out = mutableListOf<String>()
        runAction(f.rt, "offboard", mapOf("name" to "Quinn Tempes"), interactive = false, NoEscInput, out::add) shouldBe 2
        out.joinToString("\n") shouldContain "No plan was made"
        f.rt.plans().map { it.id } shouldBe listOf("plan_q")
    }

    test("a missing connector gets a how-to-connect hint") {
        val f = runbookFixture()
        f.rt.saveRunbook("plan_q", "offboard", mapOf("name" to "Quinn Tempest"))
        val rb = f.rt.runbook("offboard")!!
        val out = mutableListOf<String>()
        stopLines(dev.sophi.core.runbook.RunbookStopped("offboard needs slack, which isn't connected here. Nothing ran.")).let { out += it }
        out.joinToString("\n") shouldContain "mcp.json"
        rb.name shouldBe "offboard"
    }

    test("a terminal asks for a missing input, then reviews") {
        val f = fx(); val out = mutableListOf<String>()
        runAction(f.rt, "offboard", emptyMap(), interactive = true, ScriptedInputSource(listOf("Ari Novak", "A")), out::add) shouldBe 0
        f.disable.calls shouldBe listOf("""{"user_id":"u-105"}""")
        out.joinToString("\n") shouldContain "name"
    }
})
