package dev.sophi.sdk

import dev.sophi.core.agent.ToolCallScope
import dev.sophi.core.audit.ActorContext
import dev.sophi.core.audit.AuditSink
import dev.sophi.core.audit.LOCAL_ACTOR
import dev.sophi.core.dryrun.ChangePlanStore
import dev.sophi.core.dryrun.PlanRecorder
import dev.sophi.core.permissions.PermissionScope
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.runbook.RUNBOOK_NAME
import dev.sophi.core.runbook.ref
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.fenceAsData
import dev.sophi.core.tools.Unattended
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import dev.sophi.core.audit.auditEntry
import dev.sophi.core.audit.recordQuietly
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.runbook.BoundRunbook
import dev.sophi.core.runbook.Runbook
import dev.sophi.core.runbook.RunbookScope
import dev.sophi.core.runbook.RunbookStopped
import dev.sophi.core.runbook.RunbookStore
import dev.sophi.core.runbook.SaveResult
import dev.sophi.core.runbook.bindRunbook
import dev.sophi.core.runbook.draftRunbook
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.oneLine
import dev.sophi.versioning.ArtifactType
import dev.sophi.versioning.ProducedBy
import dev.sophi.versioning.VersionStore
import dev.sophi.versioning.VersioningStores
import java.nio.file.Path

/**
 * The runbook files, their versions and the `runbook.run` audit entry. Versions live in [versionsHome]; the recorded
 * version number is the history size, and the file's own `version` is what Sophi last wrote (a hand edit is recorded,
 * not rewritten, so the user's comments survive).
 */
internal class RunbookService(
    val store: RunbookStore,
    private val versionsHome: Path,
    private val trustReadOnlyHints: Boolean,
    private val audit: AuditSink?,
) {
    /** The recorded version count, not the file's own `version` (a hand edit never rewrites it). */
    fun list(): List<Runbook> = versions().use { vs -> store.list().map { it.copy(version = synced(vs, it.name)) } }

    fun get(name: String): Runbook? = store.get(name)?.let { rb -> rb.copy(version = versions().use { synced(it, name) }) }

    /** Writes version N+1 (a hand edit not yet recorded takes a number first) and records it. */
    fun save(plan: ChangePlan, name: String, params: Map<String, String>, description: String?): SaveResult =
        when (val r = draftRunbook(plan, name, params, description ?: runCatching { store.get(name)?.description }.getOrNull() ?: "")) {
            is SaveResult.Refused -> r
            is SaveResult.Saved -> versions().use { vs ->
                val next = synced(vs, name) + 1
                val rb = r.runbook.copy(version = next)
                vs.record(ArtifactType.RUNBOOK, name, store.save(rb), ProducedBy.HUMAN)
                r.copy(runbook = rb)
            }
        }

    suspend fun bind(name: String, params: Map<String, String>, scope: RunbookScope, trustHints: Boolean = trustReadOnlyHints): BoundRunbook {
        val (rb, n) = try {
            val rb = store.get(name) ?: throw RunbookStopped("No runbook $name. Nothing ran.")
            rb to versions().use { synced(it, name) }
        } catch (e: IllegalArgumentException) {
            throw RunbookStopped(oneLine(e.message ?: "can't read $name").removeSuffix(".") + ". Nothing ran.")
        }
        return bindRunbook(rb.copy(version = n), params, scope, trustHints)
    }

    fun remove(name: String): Boolean = store.remove(name)

    fun auditRun(plan: ChangePlan) {
        audit?.recordQuietly {
            auditEntry(plan.actor, plan.tenant, plan.sessionId, "runbook.run", RiskLevel.SAFE, """{"plan":"${plan.id}","runbook":"${plan.runbook}"}""",
                "user", "ok", "", System.currentTimeMillis(), plan = plan.id)
        }
    }

    private fun versions(): VersionStore = VersioningStores.versionStore(versionsHome)

    // ponytail: history is ordered by millisecond and there is no lock; two records in one ms or two concurrent prepares of a hand-edited file can double-record it. Add a lock/sequence if that shows up.
    /** The number of recorded versions after recording the file as it is now, if a person changed it. */
    private fun synced(vs: VersionStore, name: String): Int {
        val last = vs.history(ArtifactType.RUNBOOK, name)
        val text = store.text(name) ?: return last.size
        if (last.lastOrNull()?.content == text) return last.size
        vs.record(ArtifactType.RUNBOOK, name, text, ProducedBy.HUMAN, note = "edited by hand")
        return last.size + 1
    }
}

private const val RESULT_CAP = 2_000
private const val PLAN_HAS_CHANGES = "Error: this turn's plan already has changes; a runbook plan holds only the runbook"

private data class ToolArgs(val name: String, val params: Map<String, String>, val description: String?, val planId: String?)

/** Null = the arguments aren't an object with a string `name` and an object of scalar `params`. */
private fun readArgs(json: String): ToolArgs? = runCatching {
    val o = Json.parseToJsonElement(json).jsonObject
    fun str(e: JsonElement?): String? = (e as? JsonPrimitive)?.takeIf { it.isString }?.content
    // a JSON null is not a value: it is dropped, so the run stops on the missing input; any other non-string makes the args unreadable
    val params = (o["params"] as? JsonObject).orEmpty().mapNotNull { (k, v) -> if (v is JsonNull) null else k to str(v)!! }.toMap()
    ToolArgs(str(o["name"])!!, params, str(o["description"]), str(o["plan_id"]))
}.getOrNull()

/** An error whose [reason] quotes outside text (a server's error, a plan's values): fixed lead, the reason fenced as data. The loop does not fence a LOCAL tool's error itself. */
private fun fencedError(tool: String, lead: String, reason: String) = "Error: $lead\n" + fenceAsData(tool, reason.take(RESULT_CAP))

private const val BAD_ARGS = "Error: name must be a string and params an object of strings"

private const val PARAMS_SCHEMA = """"params":{"type":"object","additionalProperties":{"type":"string"}}"""

/** Saves a recorded plan as a runbook; no model is called. */
internal class SaveRunbookTool(private val service: RunbookService, private val plans: ChangePlanStore) : Tool {
    override val name = "save_runbook"
    /** Its report quotes lookup results, so the read check judges it; a refusal is fenced here (the loop skips a LOCAL tool's error). */
    override val outsideText = true
    /** It writes a file under the runbooks folder. */
    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)
    override val description = "Save a change plan as a reusable runbook. params maps each input name to the value it had in that plan."
    override val parametersJson =
        """{"type":"object","properties":{"plan_id":{"type":"string"},"name":{"type":"string"},$PARAMS_SCHEMA,"description":{"type":"string"}},"required":["name","params"]}"""
    // ponytail: newest in the store, not per session; add a session filter when hosts share one store.
    override suspend fun execute(argumentsJson: String): String {
        val a = readArgs(argumentsJson) ?: return BAD_ARGS
        val plan = (a.planId?.let { plans.get(it) ?: return "Error: no plan ${oneLine(it).take(80)}" } ?: plans.list().firstOrNull { it.runbook == null })
            ?: return "Error: there is no plan to save"
        return when (val r = service.save(plan, a.name, a.params, a.description)) {
            is SaveResult.Refused -> fencedError(name, "the runbook was not saved; the reason quotes the plan and its lookups:", r.why)
            is SaveResult.Saved -> buildString {
                append("Saved runbook ${r.runbook.ref()} from ${plan.id}")
                r.bindings.forEach { append("\nstep ${it.step} ${it.arg} <- ${it.source}") }
                r.notes.forEach { append("\n$it") }
            }.take(RESULT_CAP)
        }
    }
}

private val claims: MutableSet<PlanRecorder> = java.util.Collections.newSetFromMap(java.util.Collections.synchronizedMap(java.util.WeakHashMap()))

/** Binds a runbook into this turn's plan: its lookups run now, its changes wait for the user's approval. */
internal class RunRunbookTool(private val service: RunbookService, private val mask: (String) -> String = { it }) : Tool {
    override val name = "run_runbook"
    override val outsideText = true
    // Newest first, as the store lists them; reported by ToolPrefixSizeTest, not held (it reads the real home).
    override val description: String
        get() = "Run a saved runbook: its lookups run now and its changes become this turn's plan for the user to approve. Runbooks:" +
            runCatching { service.store.list() }.getOrDefault(emptyList()).take(20).joinToString("") { rb ->
                val inputs = rb.params.entries.joinToString(", ") { (k, p) -> if (p.description.isNullOrEmpty()) k else "$k: ${p.description}" }
                "\n" + oneLine("${rb.name}${if (inputs.isEmpty()) "" else " ($inputs)"}${if (rb.description.isEmpty()) "" else " - " + rb.description}").take(160)
            }
    override val parametersJson = """{"type":"object","properties":{"name":{"type":"string"},$PARAMS_SCHEMA},"required":["name","params"]}"""
    /** `deny run_runbook(offboard)` works: the subject is the whole runbook name, and only a valid name (safe text) is one. */
    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        readArgs(argumentsJson)?.name?.takeIf { RUNBOOK_NAME.matches(it) }?.let { listOf(PermissionSubject(it, allowable = true)) }

    override suspend fun execute(argumentsJson: String): String {
        val ctx = currentCoroutineContext()
        val recorder = ctx[PlanRecorder] ?: return "Error: runbooks need plan first on"
        val a = readArgs(argumentsJson) ?: return BAD_ARGS
        // Calls of one round can run side by side: the first one in owns the plan while its lookups run, the rest are refused.
        if (!claims.add(recorder)) return PLAN_HAS_CHANGES
        try {
            // before any lookup, so a losing call leaves no reads in the plan
            if (recorder.runbook != null || recorder.steps.isNotEmpty()) return PLAN_HAS_CHANGES
            return bindAndRecord(a, recorder, ctx)
        } finally {
            claims.remove(recorder)
        }
    }

    private suspend fun bindAndRecord(a: ToolArgs, recorder: PlanRecorder, ctx: kotlin.coroutines.CoroutineContext): String {
        val calls = ctx[ToolCallScope]
        val callRaw = calls?.callRaw ?: return "Error: run_runbook can only run inside a turn"
        val scope = RunbookScope(calls.registry ?: return "Error: run_runbook can only run inside a turn",
            ctx[PermissionScope]?.rules, ctx[Unattended.Key] != null, mask, callRaw)
        val bound = try {
            service.bind(a.name, a.params, scope, recorder.trustReadOnlyHints)
        } catch (e: RunbookStopped) {
            return fencedError(name, "the runbook stopped; the reason may quote a server's text:", e.message ?: "stopped")
        }
        try {
            recorder.recordRunbook(bound.ref, bound.steps, bound.notes)
        } catch (e: IllegalStateException) {
            return PLAN_HAS_CHANGES
        }
        val actor = ctx[ActorContext]
        // runbook.run is written here, before the turn saves the plan: a turn cancelled after this names a plan that never exists.
        service.auditRun(recorder.toPlan(bound.task, ctx[SessionIdContext]?.sessionId ?: "runbook:${a.name}", actor?.actorId ?: LOCAL_ACTOR, actor?.tenantId))
        return buildString {
            append("Recorded runbook ${bound.ref} as this turn's plan (not run yet; the user approves it after this turn):")
            bound.steps.forEach { append("\n${it.n}. ${oneLine("${it.tool.replace("__", " ")} ${it.args}").take(200)}") }
            bound.notes.forEach { append("\n${oneLine(it).take(200)}") }
        }.take(RESULT_CAP)
    }
}
