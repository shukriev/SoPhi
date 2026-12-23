package dev.sophi.core.dryrun

import dev.sophi.core.audit.AuditEntry
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files

private class Recording(override val name: String, private val where: Reach = Reach.OUTSIDE_CHANGE, private val subjectKey: String? = null, private val run: suspend (String) -> String = { "ok" }) : Tool {
    override fun permissionSubjects(argumentsJson: String) =
        if (subjectKey == null) emptyList() else listOf(dev.sophi.core.permissions.PermissionSubject(Regex("\"$subjectKey\":\"([^\"]*)\"").find(argumentsJson)?.groupValues?.get(1) ?: ""))
    val calls = mutableListOf<String>()
    override val description = "fake"
    override val parametersJson = "{}"
    override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
    override fun reach(argumentsJson: String) = where
    override suspend fun execute(argumentsJson: String): String { calls += argumentsJson; return run(argumentsJson) }
}

private fun approved(vararg steps: Pair<String, String>, dropped: Set<Int> = emptySet()): ChangePlan {
    val p = ChangePlan("plan_t", 1L, "offboard jane", "s1", actor = "alice", reads = emptyList(),
        steps = steps.mapIndexed { i, (t, a) -> PlanStep(i + 1, t, a, RiskLevel.DESTRUCTIVE, false) }, dropped = dropped)
    return p.copy(status = PlanStatus.APPROVED, approvedAtMs = 2L, approvedHash = p.stepsHash())
}

class PlanReplayerTest : FunSpec({
    fun store() = ChangePlanStore(Files.createTempDirectory("plans"))

    fun rb(vararg steps: Pair<String, String>, s: ChangePlanStore) =
        approved(*steps).copy(runbook = "onboard@1").let { it.copy(approvedHash = it.stepsHash()) }.also(s::save)
    val denyAdd = PermissionRules(listOf(PermissionRule(tool = "idp__add_to_group", effect = Effect.DENY)), emptyList(), null, null, emptySet())

    test("a runbook plan fills {{s1.id}} from step 1's result") {
        val create = Recording("idp__create_user") { """{"id":"u-106"}""" }; val add = Recording("idp__add_to_group")
        val s = store()
        val plan = rb("idp__create_user" to """{"name":"Lee Park"}""", "idp__add_to_group" to """{"id":"{{s1.id}}","group":"eng"}""", s = s)
        val audited = mutableListOf<AuditEntry>()
        val out = PlanReplayer(ToolRegistry().register(create).register(add), s, audit = { audited += it }).run(plan)
        out.status shouldBe PlanStatus.DONE
        add.calls shouldBe listOf("""{"id":"u-106","group":"eng"}""")
        out.stepsHash() shouldBe plan.approvedHash
        audited.last().args.contains("u-106") shouldBe true
    }
    test("a missing step result fails that step and stops") {
        val create = Recording("idp__create_user") { "created" }; val add = Recording("idp__add_to_group")
        val s = store()
        val out = PlanReplayer(ToolRegistry().register(create).register(add), s)
            .run(rb("idp__create_user" to "{}", "idp__add_to_group" to """{"id":"{{s1.id}}"}""", s = s))
        out.status shouldBe PlanStatus.FAILED
        out.results[1].result shouldBe "Error: step 1 gave no id"
        add.calls shouldBe emptyList()
    }
    test("the hash check still catches an edited runbook plan") {
        val s = store()
        val plan = rb("idp__create_user" to "{}", "idp__add_to_group" to """{"id":"{{s1.id}}"}""", s = s)
        val edited = plan.copy(steps = plan.steps.map { if (it.n == 2) it.copy(args = """{"id":"x"}""") else it }).also(s::save)
        shouldThrow<PlanNotRunnableException> {
            PlanReplayer(ToolRegistry().register(Recording("idp__create_user")).register(Recording("idp__add_to_group")), s).run(edited)
        }
    }
    test("a plan without runbook keeps {{ as plain text") {
        val t = Recording("a__x"); val s = store()
        PlanReplayer(ToolRegistry().register(t), s).run(approved("a__x" to """{"t":"{{s1.id}}"}""").also(s::save))
        t.calls shouldBe listOf("""{"t":"{{s1.id}}"}""")
    }
    test("filled args are checked against the permission rules; a deny stops the replay") {
        val create = Recording("idp__create_user") { """{"id":"u-106"}""" }; val add = Recording("idp__add_to_group"); val last = Recording("idp__last")
        val s = store()
        val out = PlanReplayer(ToolRegistry().register(create).register(add).register(last), s, rules = denyAdd)
            .run(rb("idp__create_user" to "{}", "idp__add_to_group" to """{"id":"{{s1.id}}"}""", "idp__last" to "{}", s = s))
        out.status shouldBe PlanStatus.FAILED
        out.results.map { it.result } shouldBe listOf("""{"id":"u-106"}""", "Error: step 2 is denied by a permission rule", "")
        add.calls shouldBe emptyList(); last.calls shouldBe emptyList()
    }
    test("a step with nothing filled isn't re-checked") {
        val add = Recording("idp__add_to_group"); val s = store()
        PlanReplayer(ToolRegistry().register(add), s, rules = denyAdd).run(rb("idp__add_to_group" to """{"g":"eng"}""", s = s)).status shouldBe PlanStatus.DONE
    }

    test("a runbook step with non-JSON args replays like before") {
        val t = Recording("a__x"); val s = store()
        PlanReplayer(ToolRegistry().register(t), s).run(rb("a__x" to "not json", s = s)).status shouldBe PlanStatus.DONE
        t.calls shouldBe listOf("not json")
    }
    test("the rule judges the filled value, not the template; the stop is audited as denied") {
        val create = Recording("idp__create_user") { """{"id":"u-106"}""" }; val add = Recording("idp__add_to_group", subjectKey = "id")
        val rule = PermissionRules(listOf(PermissionRule(tool = "idp__add_to_group", pattern = "u-106", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        rule.decide("idp__add_to_group", add.permissionSubjects("""{"id":"{{s1.id}}"}"""), unattended = false) shouldBe null
        val s = store(); val audited = mutableListOf<AuditEntry>()
        val out = PlanReplayer(ToolRegistry().register(create).register(add), s, audit = { audited += it }, rules = rule)
            .run(rb("idp__create_user" to "{}", "idp__add_to_group" to """{"id":"{{s1.id}}"}""", s = s))
        out.results[1].result shouldBe "Error: step 2 is denied by a permission rule"
        add.calls shouldBe emptyList()
        audited.last().outcome shouldBe "denied"
        audited.last().args shouldBe """{"id":"u-106"}"""
    }
    test("an unfillable step is audited as unfilled") {
        val create = Recording("idp__create_user") { "created" }; val add = Recording("idp__add_to_group")
        val s = store(); val audited = mutableListOf<AuditEntry>()
        PlanReplayer(ToolRegistry().register(create).register(add), s, audit = { audited += it })
            .run(rb("idp__create_user" to "{}", "idp__add_to_group" to """{"id":"{{s1.id}}"}""", s = s))
        audited.last().outcome shouldBe "unfilled"
    }

    test("replays approved steps in order with the same arguments") {
        val order = mutableListOf<String>()
        val a = Recording("okta__deactivate_user") { order += "a"; "ok" }
        val b = Recording("github__remove_member") { order += "b"; "ok" }
        val s = store()
        val plan = approved("okta__deactivate_user" to """{"id":"00u9"}""", "github__remove_member" to """{"u":"jdoe"}""").also(s::save)
        val done = PlanReplayer(ToolRegistry().register(a).register(b), s).run(plan)

        order shouldBe listOf("a", "b")
        a.calls shouldBe listOf("""{"id":"00u9"}""")
        b.calls shouldBe listOf("""{"u":"jdoe"}""")
        done.status shouldBe PlanStatus.DONE
        done.results.map { it.outcome } shouldBe listOf("ok", "ok")
        s.get("plan_t")!!.status shouldBe PlanStatus.DONE
    }

    test("dropped steps don't run") {
        val a = Recording("a__x"); val b = Recording("b__y")
        val s = store()
        val plan = approved("a__x" to "{}", "b__y" to "{}", dropped = setOf(1)).also(s::save)
        PlanReplayer(ToolRegistry().register(a).register(b), s).run(plan)
        a.calls shouldBe emptyList()
        b.calls.size shouldBe 1
    }

    test("stops at the first failure and marks the rest not run") {
        val a = Recording("a__x") { "Error: user not found" }; val b = Recording("b__y")
        val s = store()
        val plan = approved("a__x" to "{}", "b__y" to "{}").also(s::save)
        val out = PlanReplayer(ToolRegistry().register(a).register(b), s).run(plan)
        out.status shouldBe PlanStatus.FAILED
        out.results.map { it.n to it.outcome } shouldBe listOf(1 to "error", 2 to "not-run")
        out.results[0].result shouldBe "Error: user not found"
        b.calls shouldBe emptyList()
    }

    test("a thrown error is a failed step too") {
        val a = Recording("a__x") { throw IllegalStateException("boom") }
        val s = store()
        val out = PlanReplayer(ToolRegistry().register(a), s).run(approved("a__x" to "{}").also(s::save))
        out.status shouldBe PlanStatus.FAILED
        out.results.single().result shouldBe "Error: boom"
    }

    test("a plan edited after approval doesn't run") {
        val a = Recording("a__x")
        val s = store()
        val p = approved("a__x" to """{"id":"1"}""")
        val edited = p.copy(steps = p.steps.map { it.copy(args = """{"id":"2"}""") }).also(s::save)
        shouldThrow<PlanNotRunnableException> { PlanReplayer(ToolRegistry().register(a), s).run(edited) }
            .message shouldBe "This plan changed after it was approved"
        a.calls shouldBe emptyList()
    }

    test("a pending plan doesn't run") {
        val a = Recording("a__x")
        val s = store()
        val p = approved("a__x" to "{}").copy(status = PlanStatus.PENDING).also(s::save)
        shouldThrow<PlanNotRunnableException> { PlanReplayer(ToolRegistry().register(a), s).run(p) }
            .message shouldBe "This plan wasn't approved"
        a.calls shouldBe emptyList()
    }

    test("a done plan doesn't run again") {
        val a = Recording("a__x")
        val s = store()
        val replayer = PlanReplayer(ToolRegistry().register(a), s)
        val done = replayer.run(approved("a__x" to "{}").also(s::save))
        shouldThrow<PlanNotRunnableException> { replayer.run(done) }
        a.calls.size shouldBe 1
    }

    test("each replayed call is audited with its plan step") {
        val entries = mutableListOf<AuditEntry>()
        val s = store()
        PlanReplayer(ToolRegistry().register(Recording("a__x")).register(Recording("b__y")), s, audit = { entries += it })
            .run(approved("a__x" to "{}", "b__y" to "{}").also(s::save))
        entries.map { it.plan } shouldBe listOf("plan_t#1", "plan_t#2")
        entries.forEach { it.actor shouldBe "alice"; it.rule shouldBe "plan"; it.outcome shouldBe "ok" }
    }

    test("a local step takes one checkpoint first, and the plan keeps its id") {
        var checkpoints = 0
        val s = store()
        val out = PlanReplayer(ToolRegistry().register(Recording("okta__x")).register(Recording("write_file", Reach.LOCAL)).register(Recording("rm", Reach.LOCAL)),
            s, checkpoint = { checkpoints++; "cp1" })
            .run(approved("okta__x" to "{}", "write_file" to "{}", "rm" to "{}").also(s::save))
        checkpoints shouldBe 1
        out.checkpoint shouldBe "cp1"
        s.get(out.id)!!.checkpoint shouldBe "cp1"
    }

    test("a plan with no local step keeps no checkpoint") {
        val s = store()
        PlanReplayer(ToolRegistry().register(Recording("okta__x")), s, checkpoint = { "cp1" })
            .run(approved("okta__x" to "{}").also(s::save)).checkpoint shouldBe null
    }

    test("cancelling mid-replay saves which steps ran") {
        val started = CompletableDeferred<Unit>()
        val a = Recording("a__x")
        val b = Recording("b__y") { started.complete(Unit); awaitCancellation() }
        val c = Recording("c__z")
        val s = store()
        coroutineScope {
            val job = async { PlanReplayer(ToolRegistry().register(a).register(b).register(c), s).run(approved("a__x" to "{}", "b__y" to "{}", "c__z" to "{}").also(s::save)) }
            started.await()
            job.cancelAndJoin()
        }
        val saved = s.get("plan_t")!!
        saved.status shouldBe PlanStatus.CANCELLED
        saved.results.map { it.n to it.outcome } shouldBe listOf(1 to "ok", 2 to "cancelled", 3 to "not-run")
        c.calls shouldBe emptyList()
    }

    test("a step stopped mid-call is audited as cancelled") {
        val entries = mutableListOf<AuditEntry>()
        val started = CompletableDeferred<Unit>()
        val a = Recording("a__x") { started.complete(Unit); awaitCancellation() }
        val s = store()
        coroutineScope {
            val job = async { PlanReplayer(ToolRegistry().register(a), s, audit = { entries += it }).run(approved("a__x" to "{}").also(s::save)) }
            started.await()
            job.cancelAndJoin()
        }
        entries.single().let { it.outcome shouldBe "cancelled"; it.plan shouldBe "plan_t#1" }
    }

    test("a plan another process is starting doesn't run twice") {
        val a = Recording("a__x")
        val s = store()
        val plan = approved("a__x" to "{}").also(s::save)
        s.startLock(plan.id)!!.use {
            shouldThrow<PlanNotRunnableException> { PlanReplayer(ToolRegistry().register(a), s).run(plan) }
                .message shouldBe "This plan is starting elsewhere right now"
        }
        a.calls shouldBe emptyList()
        PlanReplayer(ToolRegistry().register(a), s).run(plan).status shouldBe PlanStatus.DONE
    }

    test("a plan whose tools aren't connected doesn't start and stays approved") {
        val a = Recording("a__x")
        val s = store()
        val plan = approved("a__x" to "{}", "gone__y" to "{}").also(s::save)
        shouldThrow<PlanNotRunnableException> { PlanReplayer(ToolRegistry().register(a), s).run(plan) }
            .message shouldBe "This plan needs tools that aren't connected here: gone__y"
        a.calls shouldBe emptyList()
        s.get("plan_t")!!.status shouldBe PlanStatus.APPROVED
    }
})
