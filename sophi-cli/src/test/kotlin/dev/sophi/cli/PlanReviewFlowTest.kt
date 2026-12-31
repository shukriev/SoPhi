package dev.sophi.cli

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.session.AgentSession
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.sdk.Sophi
import dev.sophi.sdk.SophiRuntime
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

private class Change(override val name: String = "okta__deactivate_user", private val where: Reach = Reach.OUTSIDE_CHANGE, private val fails: Boolean = false, private val during: (suspend () -> Unit)? = null) : Tool {
    var calls = 0
    override val description = "fake"
    override val parametersJson = "{}"
    override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
    override fun reach(argumentsJson: String) = where
    override suspend fun execute(argumentsJson: String): String { calls++; during?.invoke(); if (fails) error("401 token expired\nretry later"); return "done" }
}

/** Like a real terminal: the control-key reader takes a moment to give the terminal back after it's cancelled. */
private class SlowHandoffInput(lines: List<String>) : InputSource by ScriptedInputSource(lines) {
    @Volatile var keysActive = false
    val activeAtRead = mutableListOf<Boolean>()
    private val lines = ArrayDeque(lines)
    override suspend fun readLine(prefill: String, hints: Boolean): String? { activeAtRead += keysActive; return lines.removeFirstOrNull() }
    override suspend fun awaitControlKeys(toggleKey: Char, onToggle: suspend () -> Unit, onKey: (suspend (TurnKey) -> Unit)?) {
        keysActive = true
        try { kotlinx.coroutines.awaitCancellation() } finally { withContext(NonCancellable) { delay(150) }; keysActive = false }
    }
}

class PlanReviewFlowTest : FunSpec({
    fun runtime(change: Change): SophiRuntime {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", change.name, """{"id":"00u9"}""")))),
            flowOf(StreamEvent.Content("I'll deactivate Jane once you approve.")),
        )
        return Sophi.runtime {
            this.provider = provider; model = "m"; contextWindowTokens(100_000); sessionsDir = tempdir().toPath()
            confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
            tool(change)
            planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath())
        }
    }

    test("the review reads the terminal only after the turn's key reader let go of it") {
        val change = Change()
        val rt = runtime(change)
        val input = SlowHandoffInput(listOf("y"))
        val tc = TurnController(rt, input, LiveRegion(StringBuilder()) { 80 }, planFirst = PlanFirstHost(rt, input) {}) {}
        runBlocking { tc.runTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") }
        input.activeAtRead shouldBe listOf(false)
        change.calls shouldBe 1
    }

    test("after an approved replay the turn's session carries the outcome, for the next turn") {
        val change = Change()
        val rt = runtime(change)
        val input = ScriptedInputSource(listOf("y"))
        val tc = TurnController(rt, input, LiveRegion(StringBuilder()) { 80 }, planFirst = PlanFirstHost(rt, input) {}) {}
        val after = runBlocking { tc.runTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") }
        after.tip!!.metadata["plan"] shouldBe rt.plans().single().id
        after.tip!!.content shouldContain "1 ok"
    }

    test("an approved replay prints aligned result rows and the summary; an error shows its message") {
        val change = Change()
        val rt = runtime(change)
        val out = mutableListOf<String>()
        runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
        runBlocking { PlanFirstHost(rt, ScriptedInputSource(listOf("a")), output = out::add).review(rt.plans().single()) }
        val text = out.joinToString("\n")
        text shouldContain "✓ okta  deactivate_user  done"
        text.lines().dropLast(1).last() shouldBe "1 of 1 changes done · each one is in the audit log"
        text.lines().last() shouldContain "Save it to run again: /runbooks save"
    }

    test("a done plan that is no runbook run offers the save hint with its plan id; a runbook plan doesn't") {
        val rt = runtime(Change())
        val out = mutableListOf<String>()
        runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
        val plan = rt.plans().single()
        runBlocking { PlanFirstHost(rt, ScriptedInputSource(listOf("a")), output = out::add).review(plan) }
        out.last() shouldBe "Save it to run again: /runbooks save ${plan.id} <name> <input>=<value>"
        out.dropLast(1).last() shouldBe planSummary(rt.plan(plan.id)!!)
        val out2 = mutableListOf<String>()
        val rbPlan = plan.copy(id = "plan_rb", runbook = "x@1")
        rt.planFirst!!.store.save(rbPlan)
        runBlocking { PlanFirstHost(rt, ScriptedInputSource(listOf("a")), output = out2::add).review(rbPlan) }
        rt.plan("plan_rb")!!.status shouldBe dev.sophi.core.dryrun.PlanStatus.DONE
        out2.joinToString("\n") shouldNotContain "Save it to run again"
        val out3 = mutableListOf<String>()
        val rt3 = runtime(Change())
        runBlocking { rt3.streamTurn(rt3.sessionManager.load(rt3.newSession()), "offboard jane") {} }
        runBlocking { PlanFirstHost(rt3, ScriptedInputSource(listOf("c")), output = out3::add).review(rt3.plans().single()) }
        out3.joinToString("\n") shouldNotContain "Save it to run again"
    }

    test("/plans <id> approve and run in the REPL end with the hint; the CLI's plansAction stays without") {
        for (action in listOf("approve", "run")) {
            val rt = runtime(Change())
            val out = mutableListOf<String>()
            runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
            val id = rt.plans().single().id
            if (action == "run") rt.approvePlan(id)
            runBlocking { PlanFirstHost(rt, ScriptedInputSource(emptyList()), output = out::add).command(action, id) }
            out.last() shouldBe saveHint(id)
        }
        val rt = runtime(Change())
        val out = mutableListOf<String>()
        runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
        runBlocking { plansAction("approve", rt.plans().single().id, rt, ScriptedInputSource(emptyList()), out::add) }
        out.joinToString("\n") shouldNotContain "Save it to run again"
    }

    test("a failing step prints its message; the summary counts what worked, mixed too") {
        fun run(vararg changes: Change): String {
            val provider = mockk<LLMProvider>()
            every { provider.stream(any()) } returnsMany listOf(
                flowOf(StreamEvent.ToolCallsReady(changes.mapIndexed { i, c -> ToolCall("c$i", c.name, """{"id":"$i"}""") })),
                flowOf(StreamEvent.Content("planned")),
            )
            val rt = Sophi.runtime {
                this.provider = provider; model = "m"; contextWindowTokens(100_000); sessionsDir = tempdir().toPath()
                confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
                changes.forEach { tool(it) }
                planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath())
            }
            val out = mutableListOf<String>()
            runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
            runBlocking { PlanFirstHost(rt, ScriptedInputSource(listOf("a")), output = out::add).review(rt.plans().single()) }
            return out.joinToString("\n")
        }
        val one = run(Change("okta__deactivate_user", fails = true))
        one shouldContain "✗ okta  deactivate_user  401 token expired retry later"
        one.lines().last() shouldBe "0 of 1 changes done · each one is in the audit log"
        val three = run(Change("okta__a_step"), Change("github__b_step", fails = true), Change("slack__c_step"))
        three shouldContain "✓ okta"
        three shouldContain "✗ github"
        three shouldContain "· slack"
        three.lines().last() shouldBe "1 of 3 changes done · each one is in the audit log"
    }

    test("Esc mid-call prints the stopped row and the summary from the stored plan") {
        val input = ScriptedInputSource(listOf("a"))
        val change = Change(during = { input.signalEsc(); delay(60_000) })
        val rt = runtime(change)
        val out = mutableListOf<String>()
        runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
        runBlocking { PlanFirstHost(rt, input, output = out::add).review(rt.plans().single()) }
        val text = out.joinToString("\n")
        text shouldContain "? okta  deactivate_user  stopped mid-call, it may have run"
        text shouldContain "sophi plans show"
        out.last() shouldBe planSummary(rt.plans().single())
        out.last() shouldBe "0 of 1 changes done · each one is in the audit log"
    }

    test("the error row is painted DEL") {
        withDslPalette {
            val step = dev.sophi.core.dryrun.PlanStep(1, "okta__deactivate_user", "{}", RiskLevel.DESTRUCTIVE, false)
            val p = dev.sophi.core.dryrun.ChangePlan("p", 1L, "t", "s", reads = emptyList(), steps = listOf(step))
            resultLine(p, dev.sophi.core.dryrun.StepResult(1, "error", "Error: boom")).startsWith("\uE000del\uE001✗") shouldBe true
        }
    }

    test("resultLine: stopped mid-call and not-run rows") {
        val step = dev.sophi.core.dryrun.PlanStep(1, "okta__deactivate_user", "{}", RiskLevel.DESTRUCTIVE, false)
        val p = dev.sophi.core.dryrun.ChangePlan("p", 1L, "t", "s", reads = emptyList(), steps = listOf(step))
        resultLine(p, dev.sophi.core.dryrun.StepResult(1, "cancelled", "")) shouldBe "? okta  deactivate_user  stopped mid-call, it may have run"
        resultLine(p, dev.sophi.core.dryrun.StepResult(1, "not-run", "")) shouldBe "· okta  deactivate_user  not run"
    }

    test("a result row never exceeds the row width: the message is cut, the columns stay whole") {
        val step = dev.sophi.core.dryrun.PlanStep(1, "okta__deactivate_user", "{}", RiskLevel.DESTRUCTIVE, false)
        val p = dev.sophi.core.dryrun.ChangePlan("p", 1L, "t", "s", reads = emptyList(), steps = listOf(step))
        val row = resultLine(p, dev.sophi.core.dryrun.StepResult(1, "error", "Error: " + "boom ".repeat(60)), width = 60)
        plainWidth(row) shouldBe 60
        row shouldContain "okta  deactivate_user  boom"
        row shouldContain "…"
    }

    test("piped, a long error message is cut at 112, not at the 80-column fallback") {
        val step = dev.sophi.core.dryrun.PlanStep(1, "okta__deactivate_user", "{}", RiskLevel.DESTRUCTIVE, false)
        val p = dev.sophi.core.dryrun.ChangePlan("p", 1L, "t", "s", reads = emptyList(), steps = listOf(step))
        plainWidth(resultLine(p, dev.sophi.core.dryrun.StepResult(1, "error", "Error: " + "boom ".repeat(60)))) shouldBe 112
    }

    test("a failed step's error text is masked before it is cut and printed") {
        val step = dev.sophi.core.dryrun.PlanStep(1, "okta__deactivate_user", "{}", RiskLevel.DESTRUCTIVE, false)
        val p = dev.sophi.core.dryrun.ChangePlan("p", 1L, "t", "s", reads = emptyList(), steps = listOf(step))
        val secret = "sk-" + "a1b2".repeat(15)
        val row = resultLine(p, dev.sophi.core.dryrun.StepResult(1, "error", "Error: 401 for token $secret"), width = 112) { it.replace(secret, "[REDACTED:secret]") }
        row shouldContain "[REDACTED:secret]"
        row shouldNotContain "sk-a1b2"
    }

    test("the Scheduled line never exceeds the row width and still names the plan") {
        val rt = runtime(Change())
        val out = mutableListOf<String>()
        runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
        val plan = rt.plans().single()
        runBlocking { applyPlanChoice(rt, plan, PlanChoice.RunAt(System.currentTimeMillis() + 3_600_000, emptySet()), ScriptedInputSource(emptyList()), out::add, width = 80) }
        (plainWidth(out.single()) <= 80) shouldBe true
        out.single() shouldContain "sophi plans show ${plan.id}"
    }

    test("a plan that changed state elsewhere is reported, not thrown") {
        val change = Change()
        val rt = runtime(change)
        val out = mutableListOf<String>()
        val input = ScriptedInputSource(listOf("y"))
        runBlocking { rt.streamTurn(rt.sessionManager.load(rt.newSession()), "offboard jane") {} }
        val plan = rt.plans().single()
        rt.cancelPlan(plan.id) // e.g. the companion cancelled it meanwhile
        runBlocking { PlanFirstHost(rt, input, output = out::add).review(plan, AgentSession(id = "x")) }
        out.joinToString("\n") shouldContain "cancelled"
        change.calls shouldBe 0
    }

    test("a turn that only ran read-only-per-server lookups lists them after the reply") {
        val find = Change("okta__find_user", Reach.OUTSIDE_HINTED_READ)
        val rt = runtime(find)
        val out = mutableListOf<String>()
        val input = ScriptedInputSource(emptyList())
        val tc = TurnController(rt, input, LiveRegion(StringBuilder()) { 80 }, planFirst = PlanFirstHost(rt, input) {}) { out.add(it) }
        runBlocking { tc.runTurn(rt.sessionManager.load(rt.newSession()), "who is jane") }
        out.joinToString("\n") shouldContain "Ran without asking (its server says read-only): okta find_user"
    }
})
