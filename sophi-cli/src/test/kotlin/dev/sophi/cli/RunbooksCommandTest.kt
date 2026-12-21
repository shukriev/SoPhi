package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class RunbooksCommandTest : FunSpec({
    fun act(f: RunbookFixture, line: String, last: String? = null): String {
        val out = mutableListOf<String>()
        runbooksAction(line.split(" ").filter { it.isNotEmpty() }, f.rt, last, out::add)
        return out.joinToString("\n")
    }

    test("list / show / save / remove") {
        val f = runbookFixture()
        act(f, "list") shouldContain "No runbooks"
        val saved = act(f, "save plan_q offboard name=Quinn Tempest")
        saved shouldContain "r1 [name=name].id"
        f.rt.runbook("offboard")!!.version shouldBe 1
        act(f, "list") shouldContain "offboard  v1  name"
        act(f, "") shouldContain "offboard  v1  name"
        val shown = act(f, "show offboard")
        shown shouldContain "steps:"
        shown shouldContain "r1 [name=name].id"
        act(f, "save plan_nope x") shouldContain "No plan"
        act(f, "show nope") shouldContain "No runbook nope"
        act(f, "remove offboard") shouldContain "versions are kept"
        f.rt.runbook("offboard") shouldBe null
        act(f, "remove offboard") shouldContain "No runbook offboard"
    }

    test("a description from a hand-written file is cleaned before it reaches the terminal") {
        val f = runbookFixture()
        act(f, "save plan_q offboard name=Quinn Tempest")
        f.rt.saveRunbook("plan_q", "offboard", mapOf("name" to "Quinn Tempest"), "Offboard\u001b[2J\nsomeone")
        val line = act(f, "list")
        line shouldNotContain "\u001b"
        line shouldContain "Offboard"
        line.lines().size shouldBe 1
    }

    test("save: word 2 is the plan id only when it starts with plan_, else the name with the last plan") {
        val f = runbookFixture()
        act(f, "save offboard name=Quinn Tempest", last = "plan_q") shouldContain "r1 [name=name].id"
        f.rt.runbook("offboard") shouldNotBe null
        act(f, "save other name=Quinn Tempest") shouldContain "plan"
    }
})

private infix fun Any?.shouldNotBe(x: Any?) { (this != x) shouldBe true }
