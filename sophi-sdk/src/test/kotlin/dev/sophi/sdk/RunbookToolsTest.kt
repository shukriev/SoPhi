package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.runbook.Runbook
import dev.sophi.core.runbook.RunbookParam
import dev.sophi.core.runbook.RunbookRead
import dev.sophi.core.runbook.RunbookStep
import dev.sophi.core.runbook.RunbookStore
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path

private class FakeIdp(override val name: String, private val where: Reach, private val result: String = "ok") : Tool {
    val calls = mutableListOf<String>()
    override val description = "fake"
    override val parametersJson = "{}"
    override fun riskLevel(argumentsJson: String) = if (where == Reach.OUTSIDE_CHANGE) RiskLevel.DESTRUCTIVE else RiskLevel.SAFE
    override fun reach(argumentsJson: String) = where
    override suspend fun execute(argumentsJson: String): String { calls += argumentsJson; return result }
}

class RunbookToolsTest : FunSpec({
    val users = """[{"name":"Tomas Berg","id":"u-102"},{"name":"Quinn Tempest","id":"u-104"},{"name":"Bo","id":"u-1"}]"""
    fun use(vararg calls: ToolCall) = LLMResponse.ToolUse(calls.toList(), TokenUsage(1, 0))
    val done = LLMResponse.Text("done", TokenUsage(1, 1))
    fun provider(vararg rounds: LLMResponse): LLMProvider {
        var n = 0
        val llm = mockk<LLMProvider>()
        every { llm.stream(any()) } answers { rounds[(n++).coerceAtMost(rounds.size - 1)].toStreamFlow() }
        return llm
    }

    class Env(val rt: SophiRuntime, val dir: Path, val disable: FakeIdp, val service: RunbookService) {
        val events = mutableListOf<TurnEvent>()
        suspend fun turn(input: String) { rt.streamTurn(rt.newSession(), input) { events += it } }
        fun results(tool: String) = events.filterIsInstance<TurnEvent.ToolCallFinished>().filter { it.name == tool }.map { it.result }
        fun plan() = events.filterIsInstance<TurnEvent.PlanReady>().single().plan
    }

    fun env(llm: LLMProvider, planFirst: Boolean = true, rules: PermissionRules? = null, seed: Boolean = true): Env {
        val dir = tempdir().toPath()
        val disable = FakeIdp("idp__disable_user", Reach.OUTSIDE_CHANGE)
        val rt = RuntimeBuilder().apply {
            provider = llm
            sessionsDir = tempdir().toPath()
            model = "test-model"
            confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
            schedule(tempdir().toPath())
            tool(FakeIdp("idp__list_users", Reach.OUTSIDE_READ, users)); tool(disable); tool(FakeIdp("idp__revoke_tokens", Reach.OUTSIDE_CHANGE))
            rules?.let { permissions(it) }
            if (planFirst) { planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath()); runbooks(dir) }
        }.contextWindowTokens(100_000).build()
        if (seed) RunbookStore(dir).save(Runbook("offboard", description = "Offboard a person", params = mapOf("name" to RunbookParam()),
            reads = listOf(RunbookRead("r1", "idp__list_users")),
            steps = listOf("idp__disable_user", "idp__revoke_tokens").map { RunbookStep(it, buildJsonObject { put("user_id", "{{r1[name=name].id}}") }) }))
        return Env(rt, dir, disable, RunbookService(RunbookStore(dir), dir.resolve(".versions"), true, null))
    }
    val runTomas = ToolCall("c1", "run_runbook", """{"name":"offboard","params":{"name":"Tomas Berg"}}""")
    val refusedTwice = "Error: this turn's plan already has changes; a runbook plan holds only the runbook"

    test("run_runbook in a turn: steps become the turn's plan as s1.., reads in plan.reads, nothing runs") {
        val e = env(provider(use(runTomas), done))
        e.turn("Tomas Berg left today, offboard him.")
        val ready = e.plan()
        ready.runbook shouldBe "offboard@1"; ready.steps.map { it.n } shouldBe listOf(1, 2)
        ready.steps.first().args shouldBe """{"user_id":"u-102"}"""; ready.reads.map { it.tool } shouldBe listOf("idp__list_users")
        e.disable.calls shouldBe emptyList()
        e.results("run_runbook").single() shouldContain "Recorded runbook offboard@1 as this turn's plan"
    }

    test("the model's own change after run_runbook is refused") {
        val e = env(provider(use(runTomas), use(ToolCall("c2", "idp__disable_user", """{"user_id":"u-101"}""")), done))
        e.turn("offboard Tomas Berg")
        e.results("idp__disable_user").single() shouldContain "changes can't be added to it"
        e.plan().steps.map { it.args } shouldBe listOf("""{"user_id":"u-102"}""", """{"user_id":"u-102"}""")
    }

    test("run_runbook after a change in the same turn is refused, with no lookups run") {
        val e = env(provider(use(ToolCall("c1", "idp__disable_user", """{"user_id":"u-101"}""")), use(runTomas), done))
        e.turn("offboard")
        e.results("run_runbook").single() shouldBe refusedTwice
        e.plan().reads shouldBe emptyList(); e.plan().runbook shouldBe null
    }

    test("two run_runbook calls in one round: one wins, the other gets the refusal, one set of reads") {
        val e = env(provider(use(runTomas, ToolCall("c2", "run_runbook", """{"name":"offboard","params":{"name":"Quinn Tempest"}}""")), done))
        e.turn("offboard both")
        val r = e.results("run_runbook")
        r.count { it == refusedTwice } shouldBe 1
        r.count { it.startsWith("Recorded runbook") } shouldBe 1
        e.plan().reads.size shouldBe 1; e.plan().steps.size shouldBe 2
    }

    test("outside a plan-first scope run_runbook says so") {
        val e = env(provider(done))
        RunRunbookTool(e.service).execute("""{"name":"offboard","params":{}}""") shouldBe "Error: runbooks need plan first on"
    }

    test("save_runbook without plan_id saves the newest plan") {
        val e = env(provider(use(ToolCall("a", "idp__list_users", "{}")), use(ToolCall("b", "idp__disable_user", """{"user_id":"u-104"}""")), done,
            use(ToolCall("c", "save_runbook", """{"name":"offboard2","params":{"name":"Quinn Tempest"}}""")), done), seed = false)
        e.turn("offboard Quinn Tempest")
        val planId = e.plan().id
        e.turn("save that as a runbook")
        e.results("save_runbook").single() shouldContain "r1"
        e.rt.runbook("offboard2")!!.from shouldBe planId
    }

    test("a stop comes back as the tool's Error text, naming why") {
        val e = env(provider(use(ToolCall("a", "idp__list_users", "{}")), use(ToolCall("b", "idp__disable_user", """{"user_id":"u-104"}""")), done,
            use(ToolCall("c", "save_runbook", """{"name":"offboard2","params":{"name":"Quinn Tempes"}}""")), done), seed = false)
        e.turn("offboard Quinn Tempest")
        e.turn("save that as a runbook")
        e.results("save_runbook").single() shouldStartWith "Error: u-104 is at position 1"
        e.rt.runbooks() shouldBe emptyList()
    }

    test("the description lists runbooks") {
        RunRunbookTool(env(provider(done)).service).description shouldContain "offboard (name"
    }

    test("both tools are registered only when plan-first is on") {
        env(provider(done)).rt.toolNames().containsAll(listOf("run_runbook", "save_runbook")) shouldBe true
        env(provider(done), planFirst = false, seed = false).rt.toolNames().none { it.endsWith("_runbook") } shouldBe true
    }

    test("a deny rule on run_runbook(offboard) stops the call; subjects are the name") {
        val rules = PermissionRules(listOf(PermissionRule(tool = "run_runbook", pattern = "offboard", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        val e = env(provider(use(runTomas), done), rules = rules)
        e.turn("offboard Tomas Berg")
        e.events.filterIsInstance<TurnEvent.PlanReady>() shouldBe emptyList()
        e.results("run_runbook").single() shouldNotContain "Recorded runbook"
        val tool = RunRunbookTool(e.service)
        tool.permissionSubjects("""{"name":"offboard"}""") shouldBe listOf(PermissionSubject("offboard", allowable = true))
        tool.permissionSubjects("not json") shouldBe null
        tool.reach("{}") shouldBe Reach.LOCAL
    }
})
