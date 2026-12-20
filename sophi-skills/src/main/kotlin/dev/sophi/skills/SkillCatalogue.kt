package dev.sophi.skills

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.writeText

enum class CatalogueResult { INSTALLED, UPDATED, ALREADY_INSTALLED, EDITED, NOT_OURS, NOT_FOUND, REMOVED, NOT_INSTALLED }

/**
 * Starter skills shipped inside this jar (`skill-catalogue/<id>.md`); no network. What it
 * installs is recorded in [LOCK] (not `skills.lock.json`, whose pins refuse an edited skill),
 * so a user may edit an installed starter skill and it keeps loading, and an edit is never
 * overwritten or removed without `force`. A skill the catalogue didn't install is NOT_OURS.
 */
class SkillCatalogue(
    val ids: List<String> = STARTER_IDS,
    private val read: (String) -> String? = { id ->
        SkillCatalogue::class.java.getResourceAsStream("/skill-catalogue/$id.md")?.use { it.readBytes().decodeToString() }
    }
) {
    fun text(id: String): String? = if (id in ids) read(id) else null

    fun entries(): List<Pair<String, Skill>> = ids.mapNotNull { id ->
        text(id)?.let { val (meta, body) = parseFrontmatter(it); id to Skill(meta, body, Path.of("skill-catalogue", "$id.md")) }
    }

    /** INSTALLED (ours, unedited), EDITED, NOT_OURS or NOT_INSTALLED. */
    fun status(dir: Path, id: String): CatalogueResult {
        if (!dir.resolve("$id.md").exists()) return CatalogueResult.NOT_INSTALLED
        val pin = SkillLock.read(dir, LOCK)[id] ?: return CatalogueResult.NOT_OURS
        return if (skillContentHash(dir, id) == pin.sha256) CatalogueResult.INSTALLED else CatalogueResult.EDITED
    }

    fun install(dir: Path, id: String, force: Boolean = false): CatalogueResult {
        val content = text(id) ?: return CatalogueResult.NOT_FOUND
        val status = status(dir, id)
        if (!force && status in setOf(CatalogueResult.EDITED, CatalogueResult.NOT_OURS)) return status
        val file = dir.resolve("$id.md")
        if (!force && status == CatalogueResult.INSTALLED && file.toFile().readText() == content) return CatalogueResult.ALREADY_INSTALLED
        dir.createDirectories()
        file.writeText(content)
        // A git pin on this id would make the registry refuse the replaced file.
        SkillLock.read(dir).let { if (id in it) SkillLock.write(dir, it - id) }
        SkillLock.write(dir, SkillLock.read(dir, LOCK) + (id to SkillPin(SOURCE, null, skillContentHash(dir, id))), LOCK)
        return if (status == CatalogueResult.INSTALLED && !force) CatalogueResult.UPDATED else CatalogueResult.INSTALLED
    }

    fun remove(dir: Path, id: String, force: Boolean = false): CatalogueResult {
        if (id !in ids) return CatalogueResult.NOT_FOUND
        when (val status = status(dir, id)) {
            CatalogueResult.NOT_OURS -> return status
            CatalogueResult.EDITED -> if (!force) return status
            else -> {}
        }
        val existed = dir.resolve("$id.md").deleteIfExists()
        SkillLock.read(dir, LOCK).let { if (id in it) SkillLock.write(dir, it - id, LOCK) }
        return if (existed) CatalogueResult.REMOVED else CatalogueResult.NOT_INSTALLED
    }

    companion object {
        const val LOCK = "catalogue.lock.json"
        const val SOURCE = "sophi-catalogue"
        val STARTER_IDS = listOf(
            "meeting-notes", "weekly-review", "commit-message", "summarise-pdf",
            "plan-trip", "triage-email", "decision-memo"
        )
    }
}
