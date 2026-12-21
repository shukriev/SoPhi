package dev.sophi.core.runbook

import dev.sophi.core.agent.DirectCallResult
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.dryrun.PlanRecorder
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private class FakeTool(
    override val name: String,
    private val reach: Reach = Reach.LOCAL,
    private val risk: RiskLevel = RiskLevel.SAFE,
    private val result: String = "ok",
    private val subject: String? = null,
    private val effects: Set<EffectKind>? = null,
    private val reachOf: ((String) -> Reach)? = null,
) : Tool {
    override val description = "fake"
    override val parametersJson = "{}"
    val calls = mutableListOf<String>()
    override fun riskLevel(argumentsJson: String) = risk
    override fun reach(argumentsJson: String) = reachOf?.invoke(argumentsJson) ?: reach
    override fun effects(argumentsJson: String) = effects ?: super.effects(argumentsJson)
    override fun permissionSubjects(argumentsJson: String) =
        if (subject == null) emptyList() else listOf(PermissionSubject(Regex("\"$subject\":\"([^\"]*)\"").find(argumentsJson)?.groupValues?.get(1) ?: ""))
    override suspend fun execute(argumentsJson: String): String { calls += argumentsJson; return result }
}

private fun obj(vararg kv: Pair<String, String>): JsonObject = buildJsonObject { kv.forEach { (k, v) -> put(k, v) } }

class RunbookPrepareTest : FunSpec({
    val users = """[{"name":"Sam","email":"sam@acme.com","id":"u-9"}]"""
    val sams = """[{"login":"sam","email":"sam@acme.com","id":"g-1"}]"""
    val pattern = ".+@.+"

    fun scope(vararg tools: Tool, rules: PermissionRules? = null, unattended: Boolean = false, counter: IntArray = IntArray(1), mask: (String) -> String = { it },
              call: (suspend (ToolRegistry, String, String) -> DirectCallResult)? = null): RunbookScope {
        val reg = ToolRegistry().also { r -> tools.forEach { r.register(it) } }
        return RunbookScope(reg, rules, unattended, mask) { t, a ->
            counter[0]++
            call?.invoke(reg, t, a) ?: DirectCallResult(reg.getOrNull(t)!!.execute(a), false)
        }
    }

    val okta = FakeTool("okta__list_users", Reach.OUTSIDE_READ, result = users)
    val github = FakeTool("github__list_org_members", Reach.OUTSIDE_READ, result = sams)
    val removeMember = FakeTool("github__remove_org_member", Reach.OUTSIDE_CHANGE, RiskLevel.DESTRUCTIVE)
    val deactivate = FakeTool("slack__deactivate_user", Reach.OUTSIDE_CHANGE, RiskLevel.DESTRUCTIVE)
    val suspendUser = FakeTool("okta__suspend_user", Reach.OUTSIDE_CHANGE, RiskLevel.CAUTION)

    fun offboard(optional2: Boolean = true, step3Args: JsonObject = obj("user" to "{{s2.id}}")) = Runbook(
        name = "offboard", version = 3,
        params = mapOf("user" to RunbookParam(pattern = pattern)),
        reads = listOf(
            RunbookRead("r1", "okta__list_users"),
            RunbookRead("r2", "github__list_org_members"),
            RunbookRead("r3", "okta__list_users"),
        ),
        steps = listOf(
            RunbookStep("okta__suspend_user", obj("id" to "{{r1[email=user].id}}")),
            RunbookStep("github__remove_org_member", obj("id" to "{{r2[email=user].id}}"), optional = optional2),
            RunbookStep("slack__deactivate_user", step3Args),
        ),
    )
    val sam = mapOf("user" to "sam@acme.com")
    val all = arrayOf<Tool>(okta, github, removeMember, deactivate, suspendUser)
    // three reads is more than these tests need; the slack connector is the one that goes missing
    val offboard3 = offboard().copy(reads = listOf(RunbookRead("r1", "okta__list_users"), RunbookRead("r2", "github__list_org_members"), RunbookRead("r3", "slack__list_users")))

    test("missing connector stops before any call") {
        val n = IntArray(1)
        val e = shouldThrow<RunbookStopped> { bindRunbook(offboard3, sam, scope(okta, github, counter = n), true) }
        e.message shouldContain "needs slack, which isn't connected here. Nothing ran."
        n[0] shouldBe 0
    }
    test("a stop reason is masked before it is cut, so no fragment of a secret is left") {
        val secret = "SECRETVALUE1234567"
        val bad = FakeTool("okta__list_users", Reach.OUTSIDE_READ, result = "Error: " + "a".repeat(290) + secret + " tail")
        val e = shouldThrow<RunbookStopped> { bindRunbook(offboard3.copy(reads = listOf(RunbookRead("r1", "okta__list_users"))), sam,
            scope(github, removeMember, deactivate, suspendUser, bad, mask = { it.replace(secret, "[R]") }), true) }
        e.message!! shouldContain "[R]"
        e.message!!.contains("SEC") shouldBe false
    }
    test("a missing local tool says tool <name>") {
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "read_file")))
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(), true) }.message shouldContain "needs tool read_file"
    }
    test("a read tool that can change things now is refused") {
        val n = IntArray(1)
        val changer = FakeTool("github__list_org_members", Reach.OUTSIDE_CHANGE)
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "github__list_org_members")))
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(changer, okta, removeMember, deactivate, suspendUser, counter = n), true) }
            .message shouldContain "Nothing ran."
        n[0] shouldBe 0
    }
    test("a hinted read runs only with trust in hints on") {
        val hinted = FakeTool("github__list_org_members", Reach.OUTSIDE_HINTED_READ, result = sams)
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "github__list_org_members")),
            steps = listOf(RunbookStep("slack__deactivate_user", obj("id" to "{{r1[email=user].id}}"))))
        val n = IntArray(1)
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(hinted, deactivate, counter = n), false) }
            .message shouldContain "needs trust in read-only hints turned on"
        n[0] shouldBe 0
        bindRunbook(rb, sam, scope(hinted, deactivate), true).steps.single().args shouldBe """{"id":"g-1"}"""
    }
    test("a local SAFE read is allowed, a local non-SAFE one is not") {
        val local = FakeTool("read_file", Reach.LOCAL, RiskLevel.SAFE, result = sams)
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "read_file")),
            steps = listOf(RunbookStep("slack__deactivate_user", obj("id" to "{{r1[email=user].id}}"))))
        bindRunbook(rb, sam, scope(local, deactivate), true).steps.size shouldBe 1
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(FakeTool("read_file", Reach.LOCAL, RiskLevel.CAUTION), deactivate), true) }
    }
    test("a deny rule on a read or a step stops it, no calls") {
        val n = IntArray(1)
        val rules = PermissionRules(listOf(PermissionRule(tool = "slack__deactivate_user", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "okta__list_users"), RunbookRead("r2", "github__list_org_members")))
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(*all, rules = rules, counter = n), true) }
            .message shouldContain "step 3 slack deactivate_user is denied by a permission rule. Nothing ran."
        val readDeny = PermissionRules(listOf(PermissionRule(tool = "okta__list_users", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(*all, rules = readDeny, counter = n), true) }
            .message shouldContain "Nothing ran."
        n[0] shouldBe 0
    }
    test("a deny on a bound subject stops after binding, with No plan was made") {
        val local = FakeTool("write_file", Reach.LOCAL, RiskLevel.CAUTION, subject = "path")
        val rules = PermissionRules(listOf(PermissionRule(tool = "write_file", pattern = "/etc/*", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        val rb = Runbook("w", 1, params = mapOf("p" to RunbookParam()), reads = listOf(RunbookRead("r1", "okta__list_users")),
            steps = listOf(RunbookStep("write_file", obj("path" to "{{p}}"))))
        // the template subject "{{p}}" matches no rule; the bound one does
        shouldThrow<RunbookStopped> { bindRunbook(rb, mapOf("p" to "/etc/passwd"), scope(okta, local, rules = rules), true) }
            .message shouldBe "Stopped: step 1 write_file is denied by a permission rule. No plan was made."
        bindRunbook(rb, mapOf("p" to "/tmp/x"), scope(okta, local, rules = rules), true).steps.single().allowedByRule shouldBe false
    }
    test("missing input, bad pattern, unknown input") {
        val n = IntArray(1)
        val s = scope(*all, counter = n)
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), emptyMap(), s, true) }.message shouldContain "needs input user"
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), mapOf("user" to "sam"), s, true) }.message shouldContain ".+@.+"
        // Review Focus 1: a typo'd input
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), mapOf("usr" to "sam@acme.com"), s, true) }.message shouldContain "inputs: user"
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), mapOf("user" to "sam@acme.com", "extra" to "x"), s, true) }.message shouldContain "inputs: user"
        n[0] shouldBe 0
    }
    test("defaults fill in") {
        val rb = Runbook("onboard", 1, params = mapOf("user" to RunbookParam(), "group" to RunbookParam(default = "eng")),
            steps = listOf(RunbookStep("slack__deactivate_user", obj("who" to "{{user}}", "group" to "{{group}}"))))
        val b = bindRunbook(rb, sam, scope(deactivate), true)
        b.steps.single().args shouldBe """{"who":"sam@acme.com","group":"eng"}"""
        b.task shouldBe "onboard sam@acme.com eng"
    }
    test("reads run in file order; a read binds from an earlier read") {
        val seen = mutableListOf<String>()
        val rb = offboard().copy(
            reads = listOf(RunbookRead("r1", "okta__list_users"), RunbookRead("r2", "github__list_org_members", obj("id" to "{{r1[email=user].id}}"))),
            steps = listOf(RunbookStep("slack__deactivate_user", obj("id" to "{{r2[email=user].id}}"))))
        val s = scope(okta, github, deactivate) { reg, t, a -> seen += "$t $a"; DirectCallResult(reg.getOrNull(t)!!.execute(a), false) }
        bindRunbook(rb, sam, s, true)
        seen shouldBe listOf("okta__list_users {}", """github__list_org_members {"id":"u-9"}""")
    }
    test("a denied or Error: read stops the run, naming it") {
        val n = IntArray(1)
        val e = shouldThrow<RunbookStopped> {
            bindRunbook(offboard(), sam, scope(*all, counter = n) { _, _, _ -> DirectCallResult("Error: no", true) }, true)
        }
        e.message shouldContain "Stopped: lookup r1 okta list_users"
        e.message shouldContain "Error: no"
        n[0] shouldBe 1
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), sam, scope(*all) { _, _, _ -> DirectCallResult("Error: boom", false) }, true) }
            .message shouldContain "lookup r1"
    }
    test("an unattended scope denying an ungranted read stops") {
        shouldThrow<RunbookStopped> {
            bindRunbook(offboard(), sam, scope(*all, unattended = true) { _, _, _ -> DirectCallResult("[denied: not granted]", true) }, true)
        }.message shouldContain "lookup r1"
    }
    test("a read binding failure stops the run") {
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "okta__list_users", obj("id" to "{{r9.id}}"))))
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(*all), true) }.message shouldContain "lookup r1"
    }
    test("binding failure on a required step: No plan was made") {
        val rb = offboard(optional2 = false).copy(reads = listOf(RunbookRead("r1", "okta__list_users"), RunbookRead("r2", "github__list_org_members")))
        val s = scope(okta, github, suspendUser, removeMember, deactivate) { reg, t, a ->
            DirectCallResult(if (t.startsWith("github")) """[{"email":"x@y.z","id":"1"}]""" else reg.getOrNull(t)!!.execute(a), false)
        }
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, s, true) }.message shouldBe
            "Stopped: step 2 github remove_org_member: no match for email = sam@acme.com in r2. No plan was made."
    }
    // the second step's lookup has no Sam in it
    val miss: suspend (ToolRegistry, String, String) -> DirectCallResult = { reg, t, a ->
        DirectCallResult(if (t.startsWith("github")) """[{"email":"x@y.z","id":"1"}]""" else reg.getOrNull(t)!!.execute(a), false)
    }
    val two = offboard().copy(reads = listOf(RunbookRead("r1", "okta__list_users"), RunbookRead("r2", "github__list_org_members")))
    test("an optional step is skipped and noted, keeping file numbering") {
        val b = bindRunbook(two.copy(steps = two.steps.take(2) + RunbookStep("slack__deactivate_user", obj("who" to "{{user}}"))),
            sam, scope(*all, call = miss), true)
        b.steps.map { it.n } shouldBe listOf(1, 3)
        b.notes.single() shouldContain "skipped 2 github remove_org_member"
        b.ref shouldBe "offboard@3"
        b.task shouldBe "offboard sam@acme.com"
    }
    test("Review Focus 3: a step using a skipped step's result") {
        // step 3 uses {{s2.id}}; step 2 was skipped
        val optionalThree = two.copy(steps = two.steps.take(2) + RunbookStep("slack__deactivate_user", obj("user" to "{{s2.id}}"), optional = true))
        val b = bindRunbook(optionalThree, sam, scope(*all, call = miss), true)
        b.steps.map { it.n } shouldBe listOf(1)
        b.notes.size shouldBe 2
        shouldThrow<RunbookStopped> { bindRunbook(two, sam, scope(*all, call = miss), true) }.message shouldBe
            "Stopped: step 3 slack deactivate_user: needs step 2's result, which was skipped. No plan was made."
    }
    test("zero changes after skips: nothingToChange") {
        val rb = two.copy(steps = listOf(RunbookStep("github__remove_org_member", obj("id" to "{{r2[email=user].id}}"), optional = true)))
        val e = shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(*all, call = miss), true) }
        e.nothingToChange shouldBe true
        e.message shouldContain "skipped 1 github remove_org_member"
    }
    test("{{sN}} stays in the args; risk and allowedByRule come from the tool and rules") {
        val rules = PermissionRules(listOf(PermissionRule(tool = "okta__suspend_user", effect = Effect.ALLOW)), emptyList(), null, null, emptySet())
        val b = bindRunbook(two, sam, scope(*all, rules = rules), true)
        b.steps.map { it.risk } shouldBe listOf(RiskLevel.CAUTION, RiskLevel.DESTRUCTIVE, RiskLevel.DESTRUCTIVE)
        b.steps.map { it.allowedByRule } shouldBe listOf(true, false, false)
        b.steps[2].args shouldBe """{"user":"{{s2.id}}"}"""
        b.steps[0].args shouldBe """{"id":"u-9"}"""
    }
    test("reads land in BoundRunbook.reads with viaHint, or in an outer PlanRecorder when one is in the context") {
        val hinted = FakeTool("github__list_org_members", Reach.OUTSIDE_HINTED_READ, result = sams)
        val rb = two.copy(reads = listOf(RunbookRead("r1", "okta__list_users"), RunbookRead("r2", "github__list_org_members")),
            steps = listOf(RunbookStep("slack__deactivate_user", obj("id" to "{{r2[email=user].id}}"))))
        val record: suspend (ToolRegistry, String, String) -> DirectCallResult = { reg, t, a ->
            val res = reg.getOrNull(t)!!.execute(a)
            currentCoroutineContext()[PlanRecorder]?.read(t, a, res, viaHint = t.startsWith("github"))
            DirectCallResult(res, false)
        }
        val b = bindRunbook(rb, sam, scope(okta, hinted, deactivate, call = record), true)
        b.reads.map { it.tool to it.viaHint } shouldBe listOf("okta__list_users" to false, "github__list_org_members" to true)
        val outer = PlanRecorder(PlanFirst.OUTSIDE)
        withContext(outer) { bindRunbook(rb, sam, scope(okta, hinted, deactivate, call = record), true) }.reads shouldBe emptyList()
        outer.reads.size shouldBe 2
    }
    test("cancellation is never swallowed") {
        shouldThrow<CancellationException> {
            bindRunbook(offboard(), sam, scope(*all) { _, _, _ -> throw CancellationException("stop") }, true)
        }
    }
    test("a local SAFE tool with write effects, or one that starts work, is not a read") {
        val rb = { tool: String -> offboard().copy(reads = listOf(RunbookRead("r1", tool)), steps = listOf(RunbookStep("slack__deactivate_user", obj("x" to "y")))) }
        val n = IntArray(1)
        val writer = FakeTool("manage_task", Reach.LOCAL, RiskLevel.SAFE, effects = setOf(EffectKind.WRITES))
        shouldThrow<RunbookStopped> { bindRunbook(rb("manage_task"), sam, scope(writer, deactivate, counter = n), true) }
            .message shouldContain "is a local tool that isn't a known read"
        val rr = FakeTool("run_runbook", Reach.LOCAL, RiskLevel.SAFE)
        shouldThrow<RunbookStopped> { bindRunbook(rb("run_runbook"), sam, scope(rr, deactivate, counter = n), true) }
            .message shouldContain "is a local tool that isn't a known read"
        n[0] shouldBe 0
    }
    test("only known read-only local built-ins are lookups") {
        val rb = { tool: String -> offboard().copy(reads = listOf(RunbookRead("r1", tool)), steps = listOf(RunbookStep("slack__deactivate_user", obj("x" to "y")))) }
        for (name in listOf("delegate_to_subagent", "run_tournament", "ask_user", "code_mode")) {
            val n = IntArray(1)
            shouldThrow<RunbookStopped> { bindRunbook(rb(name), sam, scope(FakeTool(name, Reach.LOCAL, RiskLevel.SAFE), deactivate, counter = n), true) }
                .message shouldBe "offboard lookup r1 ($name) is a local tool that isn't a known read. Nothing ran."
            n[0] shouldBe 0
        }
        bindRunbook(rb("read_file"), sam, scope(FakeTool("read_file", Reach.LOCAL, RiskLevel.SAFE), deactivate), true).steps.size shouldBe 1
    }
    test("a tool error ending in a dot doesn't give two") {
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), sam, scope(*all) { _, _, _ -> DirectCallResult("Error: no.", false) }, true) }
            .message shouldBe "Stopped: lookup r1 okta list_users: Error: no. No plan was made."
    }
    test("a lookup value holding a step placeholder is refused in a change step") {
        val bad = FakeTool("github__list_org_members", Reach.OUTSIDE_READ, result = """[{"email":"sam@acme.com","id":"{{s1.id}}"}]""")
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "github__list_org_members")),
            steps = listOf(RunbookStep("okta__suspend_user", obj("id" to "x")), RunbookStep("slack__deactivate_user", obj("id" to "{{r1[email=user].id}}"))))
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(bad, suspendUser, deactivate), true) }.message shouldContain "contains {{"
    }
    test("an input holding {{s1.id}} is refused at bind, so no plan reaches replay and nothing runs") {
        val rb = Runbook(name = "x", version = 1, params = mapOf("user" to RunbookParam()), reads = emptyList(),
            steps = listOf(RunbookStep("okta__suspend_user", obj("id" to "a")), RunbookStep("slack__deactivate_user", obj("id" to "{{user}}"))))
        val n = IntArray(1)
        shouldThrow<RunbookStopped> { bindRunbook(rb, mapOf("user" to "{{s1.id}}"), scope(suspendUser, deactivate, counter = n), true) }
            .message shouldContain "contains {{"
        n[0] shouldBe 0
        suspendUser.calls shouldBe emptyList()
        deactivate.calls shouldBe emptyList()
    }
    test("a lookup is judged again on its bound args, before its call") {
        // reads like a read until r1's result steers it
        val tricky = FakeTool("github__list_org_members", result = """[{"id":"CHANGE"}]""",
            reachOf = { if ("CHANGE" in it) Reach.OUTSIDE_CHANGE else Reach.OUTSIDE_READ })
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "github__list_org_members"), RunbookRead("r2", "github__list_org_members", obj("x" to "{{r1[0].id}}"))),
            steps = listOf(RunbookStep("slack__deactivate_user", obj("x" to "y"))))
        val n = IntArray(1)
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(tricky, deactivate, counter = n), true) }
            .message shouldBe "Stopped: lookup r2 (github list_org_members) is not a read. No plan was made."
        n[0] shouldBe 1
    }
    test("a lookup stop after a call ends with No plan was made") {
        shouldThrow<RunbookStopped> { bindRunbook(offboard(), sam, scope(*all) { _, _, _ -> DirectCallResult("Error: no", false) }, true) }
            .message shouldBe "Stopped: lookup r1 okta list_users: Error: no. No plan was made."
    }
    test("a lookup's own error text is one line and capped") {
        val big = "x\ny\u001b[31m" + "z".repeat(500)
        val m = shouldThrow<RunbookStopped> { bindRunbook(offboard(), sam, scope(*all) { _, _, _ -> DirectCallResult("Error: $big", false) }, true) }.message!!
        m.contains('\n') shouldBe false
        m.contains('\u001b') shouldBe false
        (m.length < 450) shouldBe true
    }
    test("a step result in a lookup's args stops the run") {
        val rb = offboard().copy(reads = listOf(RunbookRead("r1", "okta__list_users", obj("id" to "{{s1.id}}"))))
        val n = IntArray(1)
        shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(*all, counter = n), true) }.message shouldContain "a lookup can't use a step's result"
        n[0] shouldBe 0
    }
    test("a step result from itself, a later step or a missing step is refused") {
        for (ref in listOf("{{s2.id}}", "{{s3.id}}", "{{s9.id}}", "{{s0.id}}")) {
            val rb = two.copy(steps = listOf(RunbookStep("okta__suspend_user", obj("id" to "{{r1[email=user].id}}")), RunbookStep("slack__deactivate_user", obj("u" to ref))))
            shouldThrow<RunbookStopped> { bindRunbook(rb, sam, scope(*all), true) }.message shouldContain "doesn't run before it"
        }
        val ok = two.copy(steps = listOf(RunbookStep("okta__suspend_user", obj("id" to "{{r1[email=user].id}}")), RunbookStep("slack__deactivate_user", obj("u" to "{{s1.id}}"))))
        bindRunbook(ok, sam, scope(*all), true).steps.size shouldBe 2
    }
    test("a kind rule that only applies unattended doesn't stop a change step") {
        val rules = PermissionRules(listOf(PermissionRule(effect = Effect.DENY, kind = EffectKind.NETWORK, unattended = true)), emptyList(), null, null, emptySet())
        bindRunbook(two, sam, scope(*all, rules = rules, unattended = true), true).steps.size shouldBe 3
    }
})
