package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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

    test("failures print with a cross and report false") {
        val f = runbookFixture()
        for (line in listOf("show nope", "show", "remove nope", "save plan_nope x", "bogus")) {
            val out = mutableListOf<String>()
            runbooksAction(line.split(" "), f.rt, null, out::add) shouldBe false
            out.single() shouldContain "✗"
        }
        runbooksAction(listOf("list"), f.rt, null, output = {}) shouldBe true
    }

    test("show masks the YAML and has no Saved headline") {
        val f = runbookFixture()
        act(f, "save plan_q offboard name=Quinn Tempest")
        val out = mutableListOf<String>()
        runbooksAction(listOf("show", "offboard"), f.rt, null, out::add) { it.replace("Quinn Tempest", "[REDACTED:secret]").replace("disable_user", "[REDACTED:secret]") } shouldBe true
        val text = out.joinToString("\n")
        text shouldContain "[REDACTED:secret]"
        text shouldNotContain "disable_user"
        text shouldNotContain "Saved"
        text shouldContain "offboard v1 · run it with: sophi run offboard name=<value>"
    }

    test("a saved report masks its text, show masks YAML lines") {
        val rb = dev.sophi.core.runbook.Runbook("x", 1, "d", steps = emptyList())
        val r = dev.sophi.core.runbook.SaveResult.Saved(rb, listOf(dev.sophi.core.runbook.Binding(1, "token", "= sekret-1 (fixed)")), listOf("note sekret-1"))
        val mask: (String) -> String = { it.replace("sekret-1", "[REDACTED:secret]") }
        saveReport(r, mask = mask).joinToString("\n").let { it shouldContain "[REDACTED:secret]"; it shouldNotContain "sekret-1" }
        saveReport(dev.sophi.core.runbook.SaveResult.Refused("why sekret-1"), mask = mask).joinToString("\n") shouldNotContain "sekret-1"
        safeLines("a: sekret\n-1", { it.replace("sekret\n-1", "[REDACTED:secret]") }).joinToString("\n") shouldNotContain "sekret"
        safeLines("a: sekret-1\nb: \u001b[2J", mask).joinToString("\n").let { it shouldContain "[REDACTED:secret]"; it shouldNotContain "sekret-1"; it shouldNotContain "\u001b" }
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
        act(f, "save other name=Quinn Tempest") shouldContain "No plan to save"
    }
})
