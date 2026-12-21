package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.audit.AuditEntry
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.dryrun.PlanRead
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.runbook.Runbook
import dev.sophi.core.runbook.RunbookRead
import dev.sophi.core.runbook.RunbookStep
import dev.sophi.core.runbook.RunbookParam
import dev.sophi.core.runbook.RunbookStopped
import dev.sophi.core.runbook.RunbookStore
import dev.sophi.core.runbook.SaveResult
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.versioning.ArtifactType
import dev.sophi.versioning.VersioningStores
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path

private class IdpTool(override val name: String, private val where: Reach, private val result: String = "ok") : Tool {
    val calls = mutableListOf<String>()
    override val description = "fake"
    override val parametersJson = "{}"
    override fun riskLevel(argumentsJson: String) = if (where == Reach.OUTSIDE_CHANGE) RiskLevel.DESTRUCTIVE else RiskLevel.SAFE
    override fun reach(argumentsJson: String) = where
    override fun permissionSubjects(argumentsJson: String) =
        listOf(PermissionSubject(Regex("\"user_id\":\"([^\"]*)\"").find(argumentsJson)?.groupValues?.get(1) ?: ""))
    override suspend fun execute(argumentsJson: String): String { calls += argumentsJson; return result }
}

class SophiRuntimeRunbooksTest : FunSpec({
    val users = """[{"name":"Ari Novak","id":"u-105"},{"name":"Quinn Tempest","id":"u-104"},{"name":"Bo","id":"u-1"},{"name":"Cy","id":"u-2"},{"name":"Di","id":"u-3"}]"""
    val quinnPlan = ChangePlan(
        id = "plan_q", createdAtMs = 1, task = "offboard Quinn Tempest", sessionId = "s",
        reads = listOf(PlanRead("idp__list_users", "{}", users, false)),
        steps = listOf(
            PlanStep(1, "idp__disable_user", """{"user_id":"u-104"}""", RiskLevel.DESTRUCTIVE, false),
            PlanStep(2, "idp__revoke_tokens", """{"user_id":"u-104"}""", RiskLevel.DESTRUCTIVE, false),
        ),
    )

    class Env(val rt: SophiRuntime, val dir: Path, val list: IdpTool, val disable: IdpTool, val get: IdpTool, val audit: MutableList<AuditEntry>)

    fun env(planFirst: Boolean = true, rules: PermissionRules? = null, onAudit: (AuditEntry) -> Unit = {}): Env {
        val dir = tempdir().toPath()
        val list = IdpTool("idp__list_users", Reach.OUTSIDE_READ, users)
        val get = IdpTool("idp__get_user", Reach.OUTSIDE_READ, "{}")
        val disable = IdpTool("idp__disable_user", Reach.OUTSIDE_CHANGE)
        val revoke = IdpTool("idp__revoke_tokens", Reach.OUTSIDE_CHANGE)
        val audit = mutableListOf<AuditEntry>()
        val rt = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>() // no answers: any model call throws
            sessionsDir = tempdir().toPath()
            model = "test-model"
            confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
            schedule(tempdir().toPath())
            tool(list); tool(get); tool(disable); tool(revoke)
            audit { audit += it; onAudit(it) }
            rules?.let { permissions(it) }
            if (planFirst) { planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath()); runbooks(dir) }
        }.contextWindowTokens(100_000).build()
        return Env(rt, dir, list, disable, get, audit)
    }
    val quinn = mapOf("name" to "Quinn Tempest")
    fun Env.saveQuinn() = rt.saveRunbook(quinnPlan.id, "offboard", quinn).also { }
    fun Env.withPlan() = apply { rt.planFirst!!.store.save(quinnPlan) }

    test("save from a pending plan writes v1; saving again makes v2") {
        val e = env().withPlan()
        (e.saveQuinn() as SaveResult.Saved).runbook.version shouldBe 1
        e.saveQuinn()
        e.rt.runbook("offboard")!!.version shouldBe 2
        e.rt.runbooks().map { it.name } shouldBe listOf("offboard")
    }

    test("prepare makes a pending plan named offboard@N, with no model call") {
        val e = env().withPlan(); e.saveQuinn()
        val plan = runBlocking { e.rt.prepareRunbook("offboard", mapOf("name" to "Ari Novak")) }
        plan.status shouldBe PlanStatus.PENDING; plan.runbook shouldBe "offboard@1"; plan.task shouldBe "offboard Ari Novak"
        plan.steps.map { it.args } shouldBe listOf("""{"user_id":"u-105"}""", """{"user_id":"u-105"}""")
        plan.reads.single().tool shouldBe "idp__list_users"
        e.rt.plan(plan.id) shouldBe plan; e.disable.calls shouldBe emptyList()
        e.audit.map { it.tool }.takeLast(2) shouldBe listOf("runbook.run", "plan.create")
        e.audit.last { it.tool == "runbook.run" }.args shouldContain """"runbook":"offboard@1""""
    }

    test("a hand edit is recorded as a new version first") {
        val e = env().withPlan(); e.saveQuinn()
        val f = e.dir.resolve("offboard.yaml")
        Files.writeString(f, Files.readString(f) + "# tweaked by hand\n")
        runBlocking { e.rt.prepareRunbook("offboard", mapOf("name" to "Ari Novak")) }.runbook shouldBe "offboard@2"
        // the user's comment survives: the file is not rewritten
        Files.readString(f) shouldContain "# tweaked by hand"
        runBlocking { e.rt.prepareRunbook("offboard", mapOf("name" to "Ari Novak")) }.runbook shouldBe "offboard@2"
    }

    test("missing connector: RunbookStopped and no tool saw a call") {
        val e = env()
        RunbookStore(e.dir).save(Runbook("slacky", params = mapOf("name" to RunbookParam()),
            steps = listOf(RunbookStep("slack__deactivate_user", buildJsonObject { put("id", "{{name}}") }))))
        val s = shouldThrow<RunbookStopped> { runBlocking { e.rt.prepareRunbook("slacky", quinn) } }
        s.message shouldContain "needs slack, which isn't connected here. Nothing ran."
        e.list.calls shouldBe emptyList(); e.rt.plans() shouldBe emptyList()
    }

    test("an unreadable file is a RunbookStopped naming the file") {
        val e = env()
        Files.writeString(e.dir.resolve("broken.yaml"), "name: [oops\n")
        shouldThrow<RunbookStopped> { runBlocking { e.rt.prepareRunbook("broken", emptyMap()) } }.message shouldContain "broken.yaml"
        shouldThrow<RunbookStopped> { runBlocking { e.rt.prepareRunbook("nothere", emptyMap()) } }.message shouldContain "nothere"
    }

    test("remove deletes the file and keeps the versions") {
        val e = env().withPlan(); e.saveQuinn()
        e.rt.removeRunbook("offboard")
        e.rt.runbook("offboard") shouldBe null
        VersioningStores.versionStore(e.dir.resolve(".versions")).use { it.history(ArtifactType.RUNBOOK, "offboard").size } shouldBe 1
        shouldThrow<IllegalArgumentException> { e.rt.removeRunbook("offboard") }
    }

    test("without planFirst there are no runbooks") {
        val e = env(planFirst = false)
        shouldThrow<IllegalStateException> { e.rt.runbooks() }.message shouldBe "runbooks need plan-first on this runtime"
        shouldThrow<IllegalStateException> { runBlocking { e.rt.prepareRunbook("x", emptyMap()) } }
    }

    test("a deny rule on a lookup's bound value stops the run before the tool executes") {
        val rules = PermissionRules(listOf(PermissionRule(tool = "idp__get_user", pattern = "u-105", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        val e = env(rules = rules)
        RunbookStore(e.dir).save(Runbook("deep", params = mapOf("name" to RunbookParam()),
            reads = listOf(RunbookRead("r1", "idp__list_users"),
                RunbookRead("r2", "idp__get_user", buildJsonObject { put("user_id", "{{r1[name=name].id}}") })),
            steps = listOf(RunbookStep("idp__disable_user", buildJsonObject { put("user_id", "{{r1[name=name].id}}") }))))
        val s = shouldThrow<RunbookStopped> { runBlocking { e.rt.prepareRunbook("deep", mapOf("name" to "Ari Novak")) } }
        s.message shouldContain "denied by a permission rule"
        e.get.calls shouldBe emptyList(); e.disable.calls shouldBe emptyList(); e.rt.plans() shouldBe emptyList()
        // another user is not denied: the same runbook runs
        runBlocking { e.rt.prepareRunbook("deep", quinn) }.steps.single().args shouldBe """{"user_id":"u-104"}"""
        e.get.calls shouldBe listOf("""{"user_id":"u-104"}""")
    }

    test("a cancel during the first audit entry still leaves the plan with both entries") {
        lateinit var job: Job
        val e = env(onAudit = { if (it.tool == "runbook.run") job.cancel() })
        e.withPlan(); e.saveQuinn()
        runBlocking {
            job = launch { e.rt.prepareRunbook("offboard", quinn) }
            job.join()
        }
        e.rt.plans().count { it.runbook != null } shouldBe 1
        e.audit.map { it.tool }.takeLast(2) shouldBe listOf("runbook.run", "plan.create")
    }
})
