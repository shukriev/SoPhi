package dev.sophi.cli

import dev.sophi.core.dryrun.PlanStatus
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/** Stand-ins for java.io.Console: JDK 21 has no isTerminal(), JDK 22+ has it. */
class OldConsole
class PipedConsole { fun isTerminal() = false }
class TtyConsole { fun isTerminal() = true }
class BrokenConsole { fun isTerminal(): Boolean = error("no tty info") }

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

    test("a run with a missing connector names the server, exits 2, and other stops get no hint") {
        val f = fx(); val out = mutableListOf<String>()
        java.nio.file.Files.writeString(f.runbooksDir.resolve("ghost.yaml"), "name: ghost\nsteps:\n  - tool: slack__post\n    args:\n      text: hi\n")
        runAction(f.rt, "ghost", emptyMap(), interactive = false, NoEscInput, out::add) shouldBe 2
        out.joinToString("\n") shouldContain "Add slack to .sophi/mcp.json or ~/.sophi/mcp.json (or pass --mcp-config), then run it again."
        stopLines(dev.sophi.core.runbook.RunbookStopped("Stopped: lookup r1: it says isn't connected here. No plan was made.")).joinToString("\n") shouldNotContain "mcp.json"
    }

    test("in the REPL the connector hint speaks REPL, not flags") {
        val e = dev.sophi.core.runbook.RunbookStopped("offboard needs slack, which isn't connected here. Nothing ran.", missingServer = "slack")
        val text = stopLines(e, repl = true).joinToString("\n")
        text shouldContain "Add slack to .sophi/mcp.json or ~/.sophi/mcp.json and restart (a remote server then needs /mcp login slack), then run it again."
        text shouldNotContain "--mcp-config"
    }

    test("stop lines are masked before they are cleaned") {
        val e = dev.sophi.core.runbook.RunbookStopped("Stopped: lookup r1 idp list_users: bad token sekret-1\u001b[2J. No plan was made.")
        val text = stopLines(e) { it.replace("sekret-1", "[REDACTED:secret]") }.joinToString("\n")
        text shouldContain "[REDACTED:secret]"
        text shouldNotContain "sekret-1"
        text shouldNotContain "\u001b"
    }

    test("in a terminal a typo'd input stops before anything is asked") {
        val f = fx(); val out = mutableListOf<String>()
        runAction(f.rt, "offboard", mapOf("nmae" to "x"), interactive = true, ScriptedInputSource(emptyList()), out::add) shouldBe 2
        val text = out.joinToString("\n")
        text shouldContain "has no input nmae; its inputs: name"
        text shouldNotContain "Full name"
        text shouldNotContain "name ("
    }

    test("a bad name or a broken file is one line, exit 2, in a terminal too") {
        val f = fx()
        for (bad in listOf("../x", "Offboard")) {
            val out = mutableListOf<String>()
            runAction(f.rt, bad, emptyMap(), interactive = true, ScriptedInputSource(emptyList()), out::add) shouldBe 2
            out.single() shouldContain "✗"
            out.single() shouldContain "Nothing ran."
        }
    }

    test("a usage error stops with exit 2 before any runtime is built") {
        var built = false
        val e = io.kotest.assertions.throwables.shouldThrow<com.github.ajalt.clikt.core.ProgramResult> {
            RunCommand { built = true; error("no runtime for a usage error") }.parse(listOf("offboard", "--name", "a", "--param", "name=b"))
        }
        e.statusCode shouldBe 2
        built shouldBe false
    }

    test("parseRunArgs refuses a stray argument, a valueless key and a repeated key") {
        for ((rest, param, why) in listOf(
            Triple(listOf("--name", "a", "extra"), emptyList<String>(), "unexpected argument extra"),
            Triple(listOf("--name"), emptyList(), "--name needs a value"),
            Triple(listOf("--name", "--other", "b"), emptyList(), "--name needs a value"),
            Triple(listOf("--name", "a"), listOf("name=b"), "name was given twice"),
            Triple(listOf("--name=a", "--name", "b"), emptyList(), "name was given twice"),
            Triple(emptyList(), listOf("name=a", "name=b"), "name was given twice"),
        )) {
            val e = io.kotest.assertions.throwables.shouldThrow<IllegalArgumentException> { parseRunArgs(rest, param) }
            e.message shouldContain why
            e.message shouldContain "Nothing ran."
        }
    }

    test("a blank answer or end of input at a prompt is a missing input, and the run stops") {
        for (answers in listOf(listOf("  "), emptyList())) {
            val f = fx(); val out = mutableListOf<String>()
            runAction(f.rt, "offboard", emptyMap(), interactive = true, ScriptedInputSource(answers), out::add) shouldBe 2
            out.joinToString("\n") shouldContain "needs input name"
            f.rt.plans().map { it.id } shouldBe listOf("plan_q")
        }
    }

    test("nothing to change is not printed as a failure") {
        val text = stopLines(dev.sophi.core.runbook.RunbookStopped("Nothing to change.", nothingToChange = true)).joinToString("\n")
        text shouldContain "Nothing to change"
        text shouldNotContain "✗"
    }

    test("piped sophi run takes the not-a-terminal path whatever the console says") {
        val f = fx()
        val r = RunCommand(isInteractive = { false }) { f.rt }.test(listOf("offboard", "--name", "Ari Novak"))
        r.statusCode shouldBe 0
        r.stdout.trimEnd().lines().last() shouldContain "Saved for approval: sophi plans approve plan_"
    }

    test("a console counts as a terminal only if it says so (JDK 22+), and there is one") {
        consoleIsTerminal(null) shouldBe false
        consoleIsTerminal(OldConsole()) shouldBe true
        consoleIsTerminal(PipedConsole()) shouldBe false
        consoleIsTerminal(TtyConsole()) shouldBe true
        consoleIsTerminal(BrokenConsole()) shouldBe false // it can tell but failed: not a terminal
    }

    test("a terminal asks for a missing input, then reviews") {
        val f = fx(); val out = mutableListOf<String>()
        runAction(f.rt, "offboard", emptyMap(), interactive = true, ScriptedInputSource(listOf("Ari Novak", "A")), out::add) shouldBe 0
        f.disable.calls shouldBe listOf("""{"user_id":"u-105"}""")
        out.joinToString("\n") shouldContain "name"
    }
})
