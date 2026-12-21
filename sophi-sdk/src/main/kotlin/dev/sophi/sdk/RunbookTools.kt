package dev.sophi.sdk

import dev.sophi.core.audit.AuditSink
import dev.sophi.core.audit.LOCAL_ACTOR
import dev.sophi.core.audit.auditEntry
import dev.sophi.core.audit.recordQuietly
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.ChangePlanStore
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
    @Suppress("unused") private val plans: ChangePlanStore,
    private val trustReadOnlyHints: Boolean,
    private val audit: AuditSink?,
) {
    fun list(): List<Runbook> = store.list()

    fun get(name: String): Runbook? = store.get(name)

    /** Writes version N+1 (a hand edit not yet recorded takes a number first) and records it. */
    fun save(plan: ChangePlan, name: String, params: Map<String, String>, description: String?): SaveResult =
        when (val r = draftRunbook(plan, name, params, description ?: "")) {
            is SaveResult.Refused -> r
            is SaveResult.Saved -> versions().use { vs ->
                val next = synced(vs, name) + 1
                val rb = r.runbook.copy(version = next)
                vs.record(ArtifactType.RUNBOOK, name, store.save(rb), ProducedBy.HUMAN)
                r.copy(runbook = rb)
            }
        }

    suspend fun bind(name: String, params: Map<String, String>, scope: RunbookScope): BoundRunbook {
        val (rb, n) = try {
            val rb = store.get(name) ?: throw RunbookStopped("No runbook $name. Nothing ran.")
            rb to versions().use { synced(it, name) }
        } catch (e: IllegalArgumentException) {
            throw RunbookStopped(oneLine(e.message ?: "can't read $name") + " Nothing ran.")
        }
        return bindRunbook(rb.copy(version = n), params, scope, trustReadOnlyHints)
    }

    fun remove(name: String): Boolean = store.remove(name)

    fun auditRun(planId: String, ref: String, sessionId: String, actor: String = LOCAL_ACTOR, tenant: String? = null) {
        audit?.recordQuietly {
            auditEntry(actor, tenant, sessionId, "runbook.run", RiskLevel.SAFE, """{"plan":"$planId","runbook":"$ref"}""",
                "user", "ok", "", System.currentTimeMillis(), plan = planId)
        }
    }

    private fun versions(): VersionStore = VersioningStores.versionStore(versionsHome)

    /** The number of recorded versions after recording the file as it is now, if a person changed it. */
    private fun synced(vs: VersionStore, name: String): Int {
        val last = vs.history(ArtifactType.RUNBOOK, name)
        val text = store.text(name) ?: return last.size
        if (last.lastOrNull()?.content == text) return last.size
        vs.record(ArtifactType.RUNBOOK, name, text, ProducedBy.HUMAN, note = "edited by hand")
        return last.size + 1
    }
}
