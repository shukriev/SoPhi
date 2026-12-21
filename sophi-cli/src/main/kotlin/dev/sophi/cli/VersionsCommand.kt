package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.versioning.ArtifactType
import dev.sophi.versioning.ProducedBy
import dev.sophi.versioning.Version
import dev.sophi.versioning.VersionStore
import dev.sophi.versioning.VersioningStores
import java.nio.file.Path
import java.time.Instant

private fun versionStoreHomeFor(type: ArtifactType, project: Boolean): Path = when (type) {
    ArtifactType.SKILL ->
        if (project) Path.of(".sophi", "skills", ".versions")
        else Path.of(System.getProperty("user.home"), ".sophi", "skills", ".versions")
    ArtifactType.LESSON -> Path.of(System.getProperty("user.home"), ".sophi", "learning", ".versions")
    ArtifactType.CONFIG -> VersioningStores.DEFAULT_VERSIONING_HOME
    ArtifactType.AGENT_DEFINITION -> Path.of(System.getProperty("user.home"), ".sophi", "agents", ".versions")
    ArtifactType.MEMORY_CONSOLIDATION -> VersioningStores.DEFAULT_MEMORY_VERSIONS_HOME
    ArtifactType.RUNBOOK -> Path.of(System.getProperty("user.home"), ".sophi", "runbooks", ".versions")
}

/** A runbook revert writes the YAML back through the store, which parses it first: a version that no longer parses is refused. */
internal fun runbookRevertHook(home: Path, versions: VersionStore): (Version) -> Unit = { v ->
    val rb = dev.sophi.core.runbook.RunbookStore(home.resolve(".sophi").resolve("runbooks"))
    // a hand edit nobody has read yet is in no version: record it before the write replaces it
    rb.text(v.artifactId)?.takeIf { it != versions.history(ArtifactType.RUNBOOK, v.artifactId).lastOrNull()?.content }
        ?.let { versions.record(ArtifactType.RUNBOOK, v.artifactId, it, ProducedBy.HUMAN, note = "edited by hand") }
    rb.writeText(v.artifactId, v.content)
}

internal fun revertHookFor(type: ArtifactType, home: Path, versions: VersionStore): (Version) -> Unit =
    if (type == ArtifactType.RUNBOOK) runbookRevertHook(home, versions) else ({ _: Version -> })

private fun parseType(raw: String): ArtifactType =
    ArtifactType.entries.find { it.name.equals(raw, ignoreCase = true) }
        ?: throw IllegalArgumentException("Unknown artifact type '$raw' — expected one of ${ArtifactType.entries.joinToString(", ")}")

class VersionsList(
    private val store: VersionStore,
    private val artifactType: ArtifactType,
    private val artifactId: String,
    private val echo: (String) -> Unit
) {
    fun run() {
        val versions = store.history(artifactType, artifactId)
        if (versions.isEmpty()) { echo("No versions recorded for $artifactId."); return }
        versions.asReversed().forEach { echo("${it.id}  ${Instant.ofEpochMilli(it.createdAtMs)}  producedBy=${it.producedBy}") }
    }
}

class VersionsShow(
    private val store: VersionStore,
    private val versionId: String,
    private val echo: (String) -> Unit
) {
    fun run() {
        val version = store.get(versionId)
        if (version == null) {
            echo("No version found with id $versionId")
            return
        }
        echo("id=${version.id}  artifactId=${version.artifactId}  producedBy=${version.producedBy}  createdAt=${Instant.ofEpochMilli(version.createdAtMs)}")
        version.note?.let { echo("note: $it") }
        echo("---")
        echo(version.content)
    }
}

class VersionsRevert(
    private val store: VersionStore,
    private val artifactType: ArtifactType,
    private val artifactId: String,
    private val versionId: String,
    /** Puts the target's content back where the artifact lives; throwing refuses the revert (nothing is recorded). */
    private val onReverted: (Version) -> Unit = {},
    private val echo: (String) -> Unit
) {
    fun run() {
        val target = store.get(versionId)
        if (target == null) {
            echo("No version found with id $versionId for $artifactId")
            return
        }
        try { onReverted(target) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { echo("Not reverted: ${e.message}"); return }
        val reverted = try { store.revert(artifactType, artifactId, versionId) } catch (e: Exception) {
            echo("$artifactId was put back, but recording the new version failed: ${e.message}"); return
        }
        echo("$artifactId reverted to version $versionId (new version: ${reverted.id})")
    }
}

class VersionsListCommand : CliktCommand(name = "list", help = "List recorded versions of an artifact") {
    private val type by argument()
    private val id by argument()
    private val project by option("--project", help = "For type=SKILL: look under ./.sophi/skills instead of ~/.sophi/skills").flag()

    override fun run() {
        val artifactType = parseType(type)
        openVersionStore(versionStoreHomeFor(artifactType, project)).use {
            VersionsList(it, artifactType, id) { line -> echo(line) }.run()
        }
    }
}

class VersionsShowCommand : CliktCommand(name = "show", help = "Show a specific version's content and metadata") {
    private val type by argument()
    private val id by argument()
    private val versionId by argument(name = "version-id")
    private val project by option("--project", help = "For type=SKILL: look under ./.sophi/skills instead of ~/.sophi/skills").flag()

    override fun run() {
        val artifactType = parseType(type)
        openVersionStore(versionStoreHomeFor(artifactType, project)).use {
            VersionsShow(it, versionId) { line -> echo(line) }.run()
        }
    }
}

class VersionsRevertCommand : CliktCommand(
    name = "revert",
    help = "Revert an artifact to a previously recorded version. For MEMORY_CONSOLIDATION this " +
        "only rewrites the audit record's stored content — it does not restore any actual memory; " +
        "use `sophi memory consolidations restore <id>` for real recovery."
) {
    private val type by argument()
    private val id by argument()
    private val versionId by argument(name = "version-id")
    private val project by option("--project", help = "For type=SKILL: look under ./.sophi/skills instead of ~/.sophi/skills").flag()

    override fun run() {
        val artifactType = parseType(type)
        openVersionStore(versionStoreHomeFor(artifactType, project)).use {
            val hook = revertHookFor(artifactType, Path.of(System.getProperty("user.home")), it)
            VersionsRevert(it, artifactType, id, versionId, hook) { line -> echo(line) }.run()
        }
    }
}

class VersionsCommand : CliktCommand(name = "versions", help = "List, show, and revert versioned artifacts (skills, lessons, configs, agent definitions)") {
    override fun run() = Unit
}
