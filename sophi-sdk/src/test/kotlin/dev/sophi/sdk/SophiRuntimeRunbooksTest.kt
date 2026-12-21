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
import kotlinx.coroutines.coroutineScope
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

    fun env(planFirst: Boolean = true, rules: PermissionRules? = null, onAudit: (AuditEntry) -> Unit = {},
            policy: ConfirmationPolicy = ConfirmationPolicy.ALLOW_ALL): Env {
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
            confirmationPolicy(policy)
            schedule(tempdir().toPath())
            tool(list); tool(get); tool(disable); tool(revoke)
            audit { audit += it; onAudit(it) }
            rules?.let { permissions(it) }
            if (planFirst) { planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath()); runbooks(dir) }
        }.contextWindowTokens(100_000).build()
        return Env(rt, dir, list, disable, get, audit)
    }
    val quinn = mapOf("name" to "Quinn Tempest")
    fun Env.saveQuinn() = rt.saveRunbook(quinnPlan.id, "offboard", quinn)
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
        val plan = e.rt.prepareRunbook("offboard", mapOf("name" to "Ari Novak"))
        plan.status shouldBe PlanStatus.PENDING; plan.runbook shouldBe "offboard@1"; plan.task shouldBe "offboard Ari Novak"
        plan.steps.map { it.args } shouldBe listOf("""{"user_id":"u-105"}""", """{"user_id":"u-105"}""")
        plan.reads.single().tool shouldBe "idp__list_users"
        e.rt.plan(plan.id) shouldBe plan; e.disable.calls shouldBe emptyList()
        e.audit.map { it.tool }.takeLast(2) shouldBe listOf("runbook.run", "plan.create")
        e.audit.last { it.tool == "runbook.run" }.args shouldContain """"runbook":"offboard@1""""
    }

    test("a scheduled runbook task leaves a pending plan and never runs it; a missing input fails naming it") {
        val e = env().withPlan(); e.saveQuinn()
        val home = tempdir().toPath()
        val store = dev.sophi.schedule.store.TaskStore(home.resolve("tasks.json"))
        val engine = e.rt.scheduleEngine(store, dev.sophi.schedule.store.RunLog(home.resolve("runs.jsonl")), dev.sophi.schedule.notify.Notifier { _, _ -> })
        fun task(params: Map<String, String>) = store.add(dev.sophi.schedule.model.ScheduledTask(name = "leavers", trigger = dev.sophi.schedule.model.Trigger.Manual,
            mode = dev.sophi.schedule.model.TaskMode.Recurring, prompt = "offboard", runbook = dev.sophi.core.runbook.RunbookCall("offboard", params)))
        val ariTask = task(mapOf("name" to "Ari Novak"))
        val ok = engine.runNow(ariTask.id)!!
        ok.outcome shouldBe dev.sophi.schedule.model.RunOutcome.Succeeded
        e.rt.plan(ok.pendingPlanId!!)!!.let { it.status shouldBe PlanStatus.PENDING; it.runbook shouldBe "offboard@1" }
        e.disable.calls shouldBe emptyList()
        engine.runNow(ariTask.id)!!.pendingPlanId shouldBe ok.pendingPlanId // still pending: not prepared again
        e.rt.plan(ok.pendingPlanId!!)!!.sessionId shouldBe "schedule:${ariTask.id}"
        e.saveQuinn() // the runbook is now @2: an edited runbook gets a fresh plan, the old one stays pending
        val again = engine.runNow(ariTask.id)!!.pendingPlanId!!
        (again != ok.pendingPlanId) shouldBe true
        e.rt.plan(again)!!.runbook shouldBe "offboard@2"
        e.rt.plan(ok.pendingPlanId!!)!!.status shouldBe PlanStatus.PENDING
        val missing = engine.runNow(task(emptyMap()).id)!!
        (missing.outcome as dev.sophi.schedule.model.RunOutcome.Failed).error shouldContain "needs input name"
        e.rt.plans().size shouldBe 3 // quinnPlan and the two prepared; the missing input made none
    }

    test("a hand edit is recorded as a new version first") {
        val e = env().withPlan(); e.saveQuinn()
        val f = e.dir.resolve("offboard.yaml")
        Files.writeString(f, Files.readString(f) + "# tweaked by hand\n")
        e.rt.prepareRunbook("offboard", mapOf("name" to "Ari Novak")).runbook shouldBe "offboard@2"
        e.rt.runbook("offboard")!!.version shouldBe 2
        e.rt.runbooks().single().version shouldBe 2
        // the user's comment survives: the file is not rewritten
        Files.readString(f) shouldContain "# tweaked by hand"
        e.rt.prepareRunbook("offboard", mapOf("name" to "Ari Novak")).runbook shouldBe "offboard@2"
    }

    test("missing connector: RunbookStopped and no tool saw a call") {
        val e = env()
        RunbookStore(e.dir).save(Runbook("slacky", params = mapOf("name" to RunbookParam()),
            steps = listOf(RunbookStep("slack__deactivate_user", buildJsonObject { put("id", "{{name}}") }))))
        val s = shouldThrow<RunbookStopped> { e.rt.prepareRunbook("slacky", quinn) }
        s.message shouldContain "needs slack, which isn't connected here. Nothing ran."
        e.list.calls shouldBe emptyList(); e.rt.plans() shouldBe emptyList()
    }

    test("an unreadable file is a RunbookStopped naming the file") {
        val e = env()
        Files.writeString(e.dir.resolve("broken.yaml"), "name: [oops\n")
        shouldThrow<RunbookStopped> { e.rt.prepareRunbook("broken", emptyMap()) }.message shouldContain "broken.yaml"
        shouldThrow<RunbookStopped> { e.rt.prepareRunbook("nothere", emptyMap()) }.message shouldContain "nothere"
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
        shouldThrow<IllegalStateException> { e.rt.prepareRunbook("x", emptyMap()) }
    }

    test("a deny rule on a lookup's bound value stops the run before the tool executes") {
        val rules = PermissionRules(listOf(PermissionRule(tool = "idp__get_user", pattern = "u-105", effect = Effect.DENY)), emptyList(), null, null, emptySet())
        val e = env(rules = rules)
        RunbookStore(e.dir).save(Runbook("deep", params = mapOf("name" to RunbookParam()),
            reads = listOf(RunbookRead("r1", "idp__list_users"),
                RunbookRead("r2", "idp__get_user", buildJsonObject { put("user_id", "{{r1[name=name].id}}") })),
            steps = listOf(RunbookStep("idp__disable_user", buildJsonObject { put("user_id", "{{r1[name=name].id}}") }))))
        val s = shouldThrow<RunbookStopped> { e.rt.prepareRunbook("deep", mapOf("name" to "Ari Novak")) }
        s.message shouldContain "denied by a permission rule"
        e.get.calls shouldBe emptyList(); e.disable.calls shouldBe emptyList(); e.rt.plans() shouldBe emptyList()
        // another user is not denied: the same runbook runs
        e.rt.prepareRunbook("deep", quinn).steps.single().args shouldBe """{"user_id":"u-104"}"""
        e.get.calls shouldBe listOf("""{"user_id":"u-104"}""")
    }

    test("a cancel during the audit writes still leaves the plan and both entries") {
        // guards a future sink that suspends; today nothing inside the NonCancellable block does
        lateinit var job: Job
        val e = env(onAudit = { if (it.tool == "runbook.run") job.cancel() })
        e.withPlan(); e.saveQuinn()
        coroutineScope {
            job = launch { e.rt.prepareRunbook("offboard", quinn) }
            job.join()
        }
        e.rt.plans().count { it.runbook != null } shouldBe 1
        e.audit.map { it.tool }.takeLast(2) shouldBe listOf("runbook.run", "plan.create")
    }

    test("the pipeline itself refuses a lookup the pre-check lets through") {
        // ASK is not a DENY, so bindRunbook's own check passes; DENY_ALL answers the ask. Bypassing callTool would run the tool.
        val rules = PermissionRules(listOf(PermissionRule(tool = "idp__get_user", pattern = "u-105", effect = Effect.ASK)), emptyList(), null, null, emptySet())
        val e = env(rules = rules, policy = ConfirmationPolicy.DENY_ALL)
        RunbookStore(e.dir).save(Runbook("deep", params = mapOf("name" to RunbookParam()),
            reads = listOf(RunbookRead("r1", "idp__list_users"),
                RunbookRead("r2", "idp__get_user", buildJsonObject { put("user_id", "{{r1[name=name].id}}") })),
            steps = listOf(RunbookStep("idp__disable_user", buildJsonObject { put("user_id", "{{r1[name=name].id}}") }))))
        val s = shouldThrow<RunbookStopped> { e.rt.prepareRunbook("deep", mapOf("name" to "Ari Novak")) }
        s.message shouldContain "No plan was made."
        e.get.calls shouldBe emptyList(); e.rt.plans() shouldBe emptyList()
        e.audit.any { it.tool == "idp__get_user" } shouldBe true
    }

    test("saving after a hand edit records the edit as v2 and the save as v3, keeping the description") {
        val e = env().withPlan()
        e.rt.saveRunbook(quinnPlan.id, "offboard", quinn, "Offboard a person")
        val f = e.dir.resolve("offboard.yaml")
        Files.writeString(f, Files.readString(f) + "# by hand\n")
        (e.rt.saveRunbook(quinnPlan.id, "offboard", quinn) as SaveResult.Saved).runbook.version shouldBe 3
        e.rt.runbook("offboard")!!.description shouldBe "Offboard a person"
        VersioningStores.versionStore(e.dir.resolve(".versions")).use { it.history(ArtifactType.RUNBOOK, "offboard") }
            .map { it.note } shouldBe listOf(null, "edited by hand", null)
    }
})
