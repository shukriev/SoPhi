package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.skills.CatalogueResult.*
import dev.sophi.skills.SkillCatalogue
import java.nio.file.Path

/** `sophi skills ...`: the starter-skill catalogue shipped in the jar. Each call returns false when something was refused. */
class SkillsCatalogue(private val catalogue: SkillCatalogue, private val dir: Path, private val echo: (String) -> Unit) {
    private fun notFound(id: String) = echo("No skill '$id' in the catalogue. See: sophi skills list")

    fun list(): Boolean {
        val width = catalogue.ids.maxOfOrNull { it.length } ?: 0
        catalogue.entries().forEach { (id, skill) ->
            val state = when (catalogue.status(dir, id)) {
                INSTALLED -> "  [installed]"
                EDITED -> "  [edited]"
                NOT_OURS -> "  [your own skill has this name]"
                else -> ""
            }
            echo("${id.padEnd(width)}  ${skill.metadata.title} - ${skill.metadata.description}$state")
        }
        return true
    }

    fun show(id: String): Boolean {
        val text = catalogue.text(id) ?: return false.also { notFound(id) }
        echo(text)
        return true
    }

    fun install(ids: List<String>, force: Boolean): Boolean = ids.map { id ->
        val file = dir.resolve("$id.md")
        when (catalogue.install(dir, id, force)) {
            INSTALLED -> echo("Installed $id into $file. SoPhi can use it from your next chat.")
            UPDATED -> echo("Updated $id to the catalogue's latest version.")
            ALREADY_INSTALLED -> echo("$id is already installed and up to date.")
            EDITED -> return@map false.also { echo("$id was not installed: you edited $file. Use --force to replace your edits.") }
            NOT_OURS -> return@map false.also { echo("$id was not installed: $file already exists and didn't come from the catalogue. Use --force to replace it.") }
            else -> return@map false.also { notFound(id) }
        }
        true
    }.all { it }

    fun remove(ids: List<String>, force: Boolean): Boolean = ids.map { id ->
        when (catalogue.remove(dir, id, force)) {
            REMOVED -> echo("Removed $id.")
            NOT_INSTALLED -> echo("$id is not installed.")
            EDITED -> return@map false.also { echo("$id was not removed: you edited it. Use --force to remove it anyway.") }
            NOT_OURS -> return@map false.also { echo("$id was not removed: ${dir.resolve("$id.md")} didn't come from the catalogue, so SoPhi leaves it alone.") }
            else -> return@map false.also { notFound(id) }
        }
        true
    }.all { it }
}

class SkillsCommand : CliktCommand(name = "skills", help = "Browse and install SoPhi's starter skills (shipped with SoPhi, no download)") {
    override fun run() = Unit
}

class SkillsListCommand : CliktCommand(name = "list", help = "List the starter skills and which are installed") {
    private val project by option("--project", help = "Check ./.sophi/skills instead of ~/.sophi/skills").flag()
    override fun run() { skillsRunner(project) { echo(it) }.list() }
}

class SkillsShowCommand : CliktCommand(name = "show", help = "Print a starter skill") {
    private val id by argument()
    override fun run() { if (!skillsRunner(false) { echo(it) }.show(id)) throw ProgramResult(1) }
}

class SkillsInstallCommand : CliktCommand(
    name = "install",
    help = "Install starter skills into your skills folder. A skill you edited is never replaced without --force."
) {
    private val ids by argument().multiple(required = true)
    private val force by option("--force", help = "Replace your edited copy or your own skill with the same name").flag()
    private val project by option("--project", help = "Install into ./.sophi/skills instead of ~/.sophi/skills").flag()
    override fun run() { if (!skillsRunner(project) { echo(it) }.install(ids, force)) throw ProgramResult(1) }
}

class SkillsRemoveCommand : CliktCommand(
    name = "remove",
    help = "Remove starter skills installed from the catalogue. An edited one needs --force; your own skills are never removed."
) {
    private val ids by argument().multiple(required = true)
    private val force by option("--force", help = "Remove even if you edited it").flag()
    private val project by option("--project", help = "Remove from ./.sophi/skills instead of ~/.sophi/skills").flag()
    override fun run() { if (!skillsRunner(project) { echo(it) }.remove(ids, force)) throw ProgramResult(1) }
}

private fun skillsRunner(project: Boolean, echo: (String) -> Unit) = SkillsCatalogue(
    SkillCatalogue(),
    if (project) Path.of(".sophi", "skills") else Path.of(System.getProperty("user.home"), ".sophi", "skills"),
    echo
)
