package dev.sophi.sdk

import dev.sophi.core.audit.AuditSink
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
