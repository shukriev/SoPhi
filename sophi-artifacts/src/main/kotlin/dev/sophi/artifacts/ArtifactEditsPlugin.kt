package dev.sophi.artifacts

import dev.sophi.core.tools.fenceAsData
import dev.sophi.extensions.AgentHook
import dev.sophi.extensions.ContextContributor
import dev.sophi.extensions.Placement
import dev.sophi.extensions.SophiPlugin

/**
 * Tells SoPhi, at the start of a turn, what you changed in this chat's artifacts since it last saw them. The list is
 * fenced as data (labels are yours, not instructions) and each artifact is then marked seen.
 */
class ArtifactEditsPlugin(private val store: ArtifactStore) : SophiPlugin, ContextContributor {
    override val name = "artifact-edits"
    override val placement = Placement.VOLATILE
    override fun hooks(): List<AgentHook> = emptyList()

    override suspend fun contribute(sessionId: String, userInput: String): String? {
        val blocks = store.list(sessionId).mapNotNull { meta ->
            val seen = store.seen(meta.id)
            if (meta.latest <= seen) return@mapNotNull null
            val latest = store.version(meta.id, meta.latest) ?: return@mapNotNull null
            if (latest.by != Author.YOU) return@mapNotNull null
            val from = seen.coerceAtLeast(1)
            val before = store.version(meta.id, from) ?: return@mapNotNull null
            val lines = EditList.describe(meta.kind, before.source, latest.source)
            store.markSeen(meta.id, latest.n)
            if (lines.isEmpty()) return@mapNotNull null
            "You edited ${meta.kind.wire} ${meta.id} “${meta.title}” (v$from → v${latest.n}):\n" + lines.joinToString("\n") { "- $it" }
        }
        return if (blocks.isEmpty()) null else fenceAsData("artifact-edits", blocks.joinToString("\n\n"))
    }
}
