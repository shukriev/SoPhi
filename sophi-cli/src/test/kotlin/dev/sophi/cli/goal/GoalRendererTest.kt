package dev.sophi.cli.goal

import dev.sophi.cli.LiveRegion
import dev.sophi.cli.plainWidth
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.plan.DecompositionTrigger
import dev.sophi.core.agent.plan.Plan
import dev.sophi.core.agent.plan.PlanProgressEvent
import dev.sophi.core.agent.plan.PlanStep
import dev.sophi.core.agent.plan.StepStatus
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking

class GoalRendererTest : FunSpec({
    fun plan() = Plan(id = "plan_1", goalPrompt = "goal", steps = listOf(PlanStep(id = "s1", instruction = "do it")))

    fun renderer(session: AgentSession, output: MutableList<String>) = GoalRenderer(
        session, plan(), LiveRegion(StringBuilder()) { 80 }, { output.add(it) },
        autoExitTokenView = true
    )

    test("a thought line flushed at ask_user's start does not redraw the spinner over the question") {
        val output = mutableListOf<String>()
        val screen = StringBuilder()
        val r = GoalRenderer(AgentSession(id = "s"), plan(), LiveRegion(screen) { 80 }, { output.add(it) }, autoExitTokenView = true)
        r.handleTurnEvent(TurnEvent.ReasoningToken("hmm"))
        r.handleTurnEvent(TurnEvent.ToolCallStarted("ask_user", "{}"))
        output.single() shouldContain "Thought for"
        screen.toString() shouldBe ""
    }

    val six = Plan(id = "plan_1", goalPrompt = "goal", steps = (1..6).map { PlanStep(id = "s$it", instruction = "instruction $it") })
    fun fixture(height: Int = 40, cols: Int = 80): Triple<GoalRenderer, MutableList<String>, LongArray> {
        val t = longArrayOf(0L)
        val out = mutableListOf<String>()
        val r = GoalRenderer(AgentSession(id = "s"), six, LiveRegion(StringBuilder()) { cols }, { out.add(it) },
            autoExitTokenView = true, model = "qwen3-30b-a3b", now = { t[0] }, height = { height })
        return Triple(r, out, t)
    }
    fun done(i: Int) = six.steps[i - 1].copy(status = StepStatus.Done)

    test("checklist: header, bar, one row per step with its mark, and the hint") {
        val (r, _, t) = fixture()
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1)); t[0] += 400
            r.handle(PlanProgressEvent.StepFinished("plan_1", done(1), 1, "ok"))
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[1], 1)); t[0] += 41_000
        }
        val lines = r.checklist(spinner = "⠹ bash  ls   1.0s").lines()
        lines[0] shouldBe "Plan · 1 of 6   41s · qwen3-30b-a3b"
        lines[1] shouldBe "  " + "▰".repeat(12) + "▱".repeat(64)
        lines.any { it.startsWith("  ✓  1  ") && it.endsWith("0.4s") } shouldBe true
        lines.any { it.startsWith("  ◉  2  ") && it.endsWith("running · 41s") } shouldBe true
        lines.any { it.startsWith("  ○  3  ") } shouldBe true
        lines.any { it.trim() == "⠹ bash  ls   1.0s" } shouldBe true
        lines.last().trim() shouldBe "Esc stops the goal"
    }

    test("a retry note sits under the running step; a replan adds a ↻ row") {
        val (r, _, _) = fixture()
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            r.handle(PlanProgressEvent.Escalating("plan_1", "s1", 0.42, "m"))
        }
        r.checklist(null).lines().any { it.trim() == "↑ Retrying with m: confidence 0.42 was below the threshold" } shouldBe true
        runBlocking { r.handle(PlanProgressEvent.Replanned(six, "s2", "lag")) }
        r.checklist(null).lines().any { it == "  ↻     Replanned after step 2: lag" } shouldBe true
    }

    test("more steps than height - 8 fold the finished ones") {
        val (r, _, _) = fixture(height = 10)
        runBlocking {
            for (i in 1..4) {
                r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[i - 1], 1))
                r.handle(PlanProgressEvent.StepFinished("plan_1", done(i), 1, "ok"))
            }
        }
        val lines = r.checklist(null).lines()
        lines.any { it == "  ✓  4 steps done" } shouldBe true
        lines.any { it.startsWith("  ✓  1  ") } shouldBe false
        lines.any { it.startsWith("  ○  5  ") } shouldBe true
    }

    test("no line is wider than the terminal, even at 20 columns") {
        for (cols in 1..40) {
            val (r, _, t) = fixture(cols = cols)
            runBlocking {
                r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1)); t[0] += 41_000
                r.handle(PlanProgressEvent.Escalating("plan_1", "s1", 0.42, "a-rather-long-model-name"))
                r.handle(PlanProgressEvent.Replanned(six, "s1", "a very long reason that overflows"))
            }
            r.checklist("⠹ bash 1.0s").lines().forEach { (it.length <= cols) shouldBe true }
        }
    }

    test("a 30-step plan never renders more than height - 2 rows and keeps the running step") {
        val big = Plan(id = "p", goalPrompt = "g", steps = (1..30).map { PlanStep(id = "s$it", instruction = "instruction $it") })
        for (h in listOf(24, 10)) for (at in listOf(1, 15, 30)) {
            val out = mutableListOf<String>()
            val r = GoalRenderer(AgentSession(id = "s"), big, LiveRegion(StringBuilder()) { 80 }, { out.add(it) },
                autoExitTokenView = true, now = { 0L }, height = { h })
            runBlocking {
                r.handle(PlanProgressEvent.StepStarted("p", big.steps[at - 1], 1))
                r.handle(PlanProgressEvent.Escalating("p", "s$at", 0.4, "m"))
                repeat(3) { r.handle(PlanProgressEvent.Replanned(big, "s${(it % 30) + 1}", "r$it")) }
            }
            val lines = r.checklist("⠹ bash 1.0s").lines()
            (lines.size <= h - 2) shouldBe true
            lines.any { it.startsWith("  ◉  ${at.toString().padStart(2)}  ") } shouldBe true
            lines.any { it.trim() == "⠹ bash 1.0s" } shouldBe true
            lines.last().trim() shouldBe "Esc stops the goal"
            if (at == 15) lines.any { it.trim().endsWith("more") } shouldBe true
        }
    }

    test("a multi-line token-view frame is indented and counted in the height cap") {
        val frame = "tok one\ntok two\ntok three"
        for (h in listOf(24, 10)) {
            val out = mutableListOf<String>()
            val r = GoalRenderer(AgentSession(id = "s"), six, LiveRegion(StringBuilder()) { 80 }, { out.add(it) },
                autoExitTokenView = true, now = { 0L }, height = { h })
            runBlocking { r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[2], 1)) }
            val lines = r.checklist(frame).lines()
            (lines.size <= h - 2) shouldBe true
            lines.any { it == "        tok one" } shouldBe true
            if (h == 24) lines.count { it.startsWith("        tok ") } shouldBe 3
        }
    }

    test("many replans fold into one count row and the cap holds") {
        val (r, _, _) = fixture(height = 10)
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            repeat(10) { r.handle(PlanProgressEvent.Replanned(six, "s1", "reason $it")) }
        }
        val lines = r.checklist("⠹ bash 1.0s").lines()
        (lines.size <= 8) shouldBe true
        lines.any { it.contains("reason 9") } shouldBe true
        lines.any { it.contains("reason 0") } shouldBe false
        lines.any { it.trim() == "↻  9 replans" } shouldBe true
        lines.any { it.startsWith("  ◉  1  ") } shouldBe true
    }

    test("the height cap is unconditional: heights 1..24 x widths 1..40, worst combined state") {
        val big = Plan(id = "p", goalPrompt = "g", steps = (1..30).map { PlanStep(id = "s$it", instruction = "instruction number $it") })
        for (h in 1..24) for (cols in 1..40) {
            val r = GoalRenderer(AgentSession(id = "s"), big, LiveRegion(StringBuilder()) { cols }, { },
                autoExitTokenView = true, model = "qwen3-30b-a3b", now = { 0L }, height = { h })
            runBlocking {
                r.handle(PlanProgressEvent.StepStarted("p", big.steps[14], 1))
                r.handle(PlanProgressEvent.Escalating("p", "s15", 0.4, "qwen3-30b-a3b"))
                repeat(9) { r.handle(PlanProgressEvent.Replanned(big, "s${it + 1}", "older $it")) }
                r.handle(PlanProgressEvent.Replanned(big, "s15", "latest"))
            }
            val text = r.checklist("tok one\ntok two\ntok three")
            val lines = if (text.isEmpty()) emptyList() else text.lines()
            (lines.size <= maxOf(h - 2, 0)) shouldBe true
            lines.forEach { (it.length <= cols) shouldBe true }
            if (h == 3 && cols >= 12) lines.single().contains("15") shouldBe true
        }
    }

    test("rows go in the documented order as the cap shrinks; the replan count never outlives its replan row; header and running row last") {
        fun kind(l: String) = when {
            l.startsWith("Plan") -> "header"; "▱" in l || "▰" in l -> "bar"; "more" in l -> "more"; "◉" in l -> "run"
            "tok one" in l -> "spin"; "tok two" in l -> "spinx"; "Retrying" in l -> "note"; "replans" in l -> "count"
            "Replanned" in l -> "replan"; "Esc stops" in l -> "hint"; else -> "step"
        }
        val p = Plan(id = "p", goalPrompt = "g", steps = (1..3).map { PlanStep(id = "s$it", instruction = "step $it") })
        fun kinds(cap: Int): List<String> {
            val r = GoalRenderer(AgentSession(id = "s"), p, LiveRegion(StringBuilder()) { 60 }, { }, autoExitTokenView = true, model = "qwen3-30b-a3b", now = { 0L }, height = { cap + 2 })
            runBlocking {
                r.handle(PlanProgressEvent.StepStarted("p", p.steps[1], 1))
                r.handle(PlanProgressEvent.Escalating("p", "s2", 0.4, "qwen3-30b-a3b"))
                repeat(3) { r.handle(PlanProgressEvent.Replanned(p, "s2", "older $it")) }
            }
            return r.checklist("tok one\ntok two").lines().map(::kind)
        }
        kinds(12) shouldBe listOf("header", "bar", "step", "run", "spin", "spinx", "note", "replan", "replan", "replan", "step", "hint")
        kinds(11) shouldBe listOf("header", "bar", "step", "run", "spin", "spinx", "note", "count", "replan", "step", "hint")   // old replans fold
        kinds(10) shouldBe listOf("header", "bar", "more", "run", "spin", "spinx", "count", "replan", "more", "hint")           // note goes, steps window
        kinds(9) shouldBe listOf("header", "bar", "more", "run", "spin", "count", "replan", "more", "hint")                      // extra spinner lines go
        kinds(8) shouldBe listOf("header", "bar", "more", "run", "spin", "more", "hint")                                          // the replan row and its count go together
        kinds(6) shouldBe listOf("header", "bar", "more", "run", "spin", "hint")                                                  // the bottom "more"
        kinds(5) shouldBe listOf("header", "bar", "run", "spin", "hint")
        kinds(4) shouldBe listOf("header", "run", "spin", "hint")                                                                 // the bar
        kinds(3) shouldBe listOf("header", "run", "hint")                                                                         // the spinner
        kinds(2) shouldBe listOf("header", "run")                                                                                 // the hint: header and running row survive
    }

    test("the final checklist has no hint and shows an interrupted step as stopped") {
        val (r, _, t) = fixture()
        runBlocking { r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1)); t[0] += 5_000 }
        val lines = r.checklist(null, final = true).lines()
        lines.any { it.contains("Esc stops") } shouldBe false
        lines.any { it.startsWith("  ○  1  ") && it.endsWith("stopped") } shouldBe true
        lines.any { it.contains("running") } shouldBe false
    }

    test("a retry note's model name is sanitised") {
        val (r, _, _) = fixture()
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            r.handle(PlanProgressEvent.Escalating("plan_1", "s1", 0.4, "m\u001b[31mred\nx"))
        }
        r.checklist(null).contains("\u001b") shouldBe false
    }

    test("step output still goes to scrollback; no ▸ step lines any more") {
        val (r, out, _) = fixture()
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            r.handleTurnEvent(TurnEvent.Token("the text"))
            r.handle(PlanProgressEvent.StepFinished("plan_1", done(1), 1, "ok"))
        }
        out.any { it.contains("step 1 · instruction 1") } shouldBe true
        out.any { it.contains("the text") } shouldBe true
        out.any { it.contains("step 1/") || it.contains("▸") } shouldBe false
    }

    test("a piped log marks each step's outcome and prints each replan once") {
        val out = mutableListOf<String>()
        val r = GoalRenderer(AgentSession(id = "s"), six, LiveRegion(StringBuilder()) { 80 }, { out.add(it) }, autoExitTokenView = true, interactive = false)
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            r.handle(PlanProgressEvent.StepFinished("plan_1", done(1), 1, "ok"))
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[1], 1))
            r.handle(PlanProgressEvent.StepFinished("plan_1", six.steps[1].copy(status = StepStatus.Failed), 1, "boom\nsecond line"))
            r.handle(PlanProgressEvent.Replanned(six, "s2", "step s2 failed"))
        }
        out.any { it == "✓ step 1 · instruction 1" } shouldBe true
        out.any { it == "✗ step 2 · instruction 2 failed" } shouldBe true
        out.count { it == "↻ Replanned after step 2: step s2 failed" } shouldBe 1
    }

    test("on a terminal the replan is not repeated in scrollback; the checklist shows it") {
        val (r, out, _) = fixture()
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[1], 1))
            r.handle(PlanProgressEvent.Replanned(six, "s2", "step s2 failed"))
        }
        out.any { it.startsWith("↻ Replanned") } shouldBe false
    }

    test("step text in scrollback is masked") {
        val out = mutableListOf<String>()
        val r = GoalRenderer(AgentSession(id = "s"), six, LiveRegion(StringBuilder()) { 80 }, { out.add(it) }, autoExitTokenView = true, mask = { it.replace("sekret-value-123", "[REDACTED:secret]") })
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            r.handleTurnEvent(TurnEvent.Token("the key is sekret-value-123"))
            r.handle(PlanProgressEvent.StepFinished("plan_1", done(1), 1, "ok"))
        }
        out.joinToString("\n") shouldContain "[REDACTED:secret]"
        out.joinToString("\n") shouldNotContain "sekret-value-123"
    }

    test("two replans fold to a singular count") {
        val (r, _, _) = fixture(height = 11)
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            repeat(2) { r.handle(PlanProgressEvent.Replanned(six, "s1", "reason $it")) }
        }
        val text = r.checklist("⠹ bash 1.0s\n⠹ two\n⠹ three")
        io.kotest.assertions.withClue(text) { text.lines().any { it.trim() == "↻  1 replan" } shouldBe true }
    }

    test("a goal's tool row in scrollback uses the full width, not width minus the spinner indent") {
        val (r, out, _) = fixture(cols = 112)
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", six.steps[0], 1))
            r.handleTurnEvent(TurnEvent.ToolCallStarted("bash", """{"command":"${"x".repeat(200)}"}""", "c1"))
            r.handleTurnEvent(TurnEvent.ToolCallFinished("bash", "ok", false, 100L, "c1"))
        }
        plainWidth(out.first { it.contains("bash") }.lines().first()) shouldBe 112
    }

    test("Decomposed reports the sub-plan a step expanded into") {
        val output = mutableListOf<String>()
        val r = renderer(AgentSession(id = "s"), output)
        runBlocking { r.handle(PlanProgressEvent.Decomposed("plan_1", "s1", "plan_2", DecompositionTrigger.Declared)) }
        output.single() shouldContain "plan_2"
    }

    test("StepFinished appends a replay=false entry to the anchor session and updates lastStepOutput") {
        val session = AgentSession(id = "s")
        val output = mutableListOf<String>()
        val r = renderer(session, output)
        runBlocking {
            r.handle(PlanProgressEvent.StepStarted("plan_1", plan().steps[0], 1))
            r.handleTurnEvent(TurnEvent.Token("all done"))
            r.handle(
                PlanProgressEvent.StepFinished("plan_1", plan().steps[0].copy(status = StepStatus.Done, confidence = 0.9), 1, "output")
            )
        }
        r.lastStepOutput shouldBe "all done"
        val entry = session.entries.single()
        entry.role shouldBe EntryRole.ASSISTANT
        entry.metadata["replay"] shouldBe "false"
        entry.metadata["stepId"] shouldBe "s1"
        entry.content shouldContain "all done"
    }

    test("Replanned swaps in the new plan") {
        val output = mutableListOf<String>()
        val r = renderer(AgentSession(id = "s"), output)
        val newPlan = plan().copy(steps = listOf(PlanStep(id = "s1b", instruction = "retry")), version = 2)
        runBlocking { r.handle(PlanProgressEvent.Replanned(newPlan, "s1", "step s1 failed")) }
        r.currentPlan shouldBe newPlan
        r.checklist(null) shouldContain "Replanned after step 1: step s1 failed"
    }
})
