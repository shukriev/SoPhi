package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.skills.CatalogueResult.*
import dev.sophi.skills.SkillCatalogue
import dev.sophi.skills.SkillInstaller
import dev.sophi.skills.SkillLoader
import dev.sophi.skills.SkillLock
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readText

/** A git URL, or something shaped like a path, rather than a catalogue name (catalogue names have no separators). */
fun isOutsideSource(arg: String): Boolean =
    listOf("http://", "https://", "git@", "file://").any { arg.startsWith(it) } ||
        '/' in arg || '\\' in arg || arg.startsWith(".") || arg.startsWith("~")

/**
 * `sophi skills ...`: SoPhi's starter catalogue (shipped in the jar) and skills installed from a
 * folder or git repo, in one place. Each call returns false when something was refused.
 */
class SkillsCatalogue(
    private val catalogue: SkillCatalogue,
    private val dir: Path,
    private val installer: SkillInstaller = SkillInstaller(),
    /** Asked once per outside skill the install scan flags. */
    private val confirm: (prompt: String) -> Boolean = { false },
    private val echo: (String) -> Unit
) {
    constructor(catalogue: SkillCatalogue, dir: Path, echo: (String) -> Unit) : this(catalogue, dir, SkillInstaller(), { false }, echo)

    private fun notFound(id: String) = echo("No skill '$id' installed or in the catalogue. See: sophi skills list")
    private fun file(id: String) = dir.resolve("$id.md")

    fun list(): Boolean {
        val pins = SkillLock.read(dir)
        val others = if (dir.isDirectory()) dir.listDirectoryEntries("*.md").map { it.nameWithoutExtension }
            .filter { it !in catalogue.ids }.sorted() else emptyList()
        val width = (catalogue.ids + others).maxOfOrNull { it.length } ?: 0
        catalogue.entries().forEach { (id, skill) ->
            val state = when (catalogue.status(dir, id)) {
                INSTALLED -> "  [installed]"
                EDITED -> "  [edited]"
                NOT_OURS -> pins[id]?.let { "  [installed from ${it.source}]" } ?: "  [your own skill has this name]"
                else -> ""
            }
            echo("${id.padEnd(width)}  ${skill.metadata.title} - ${skill.metadata.description}$state")
        }
        others.forEach { id ->
            val meta = runCatching { SkillLoader().loadFile(file(id)).metadata }.getOrNull()
            val about = meta?.let { "${it.title} - ${it.description}" } ?: "(its header doesn't parse)"
            val state = pins[id]?.let { "[installed from ${it.source}]" } ?: "[your own]"
            echo("${id.padEnd(width)}  $about  $state")
        }
        return true
    }

    /** The installed copy if there is one (it may hold your edits), else the catalogue's. */
    fun show(id: String): Boolean {
        val text = file(id).takeIf { it.isRegularFile() }?.readText() ?: catalogue.text(id)
            ?: return false.also { notFound(id) }
        echo(text)
        return true
    }

    /** Each source is a catalogue name, a folder or a git URL (`url#ref`). [force] replaces what is there; [only] picks skills from a folder or repo. */
    fun install(sources: List<String>, force: Boolean, only: String? = null): Boolean = sources.map { source ->
        if (isOutsideSource(source) || (source !in catalogue.ids && Path.of(source).isDirectory())) {
            val expanded = if (source == "~" || source.startsWith("~/") || source.startsWith("~\\"))
                System.getProperty("user.home") + source.drop(1) else source
            return@map runCatching { SkillInstall(installer, dir, expanded, only, force, confirm, echo).run() }
                .onFailure { echo("Nothing installed from $source: ${it.message}") }.isSuccess
        }
        val file = file(source)
        when (catalogue.install(dir, source, force)) {
            INSTALLED -> echo("Installed $source into $file. SoPhi can use it from your next chat.")
            UPDATED -> echo("Updated $source to the catalogue's latest version.")
            ALREADY_INSTALLED -> echo("$source is already installed and up to date.")
            EDITED -> return@map false.also { echo("$source was not installed: you edited $file. Use --force to replace your edits.") }
            NOT_OURS -> return@map false.also { echo("$source was not installed: $file already exists and didn't come from the catalogue. Use --force to replace it.") }
            else -> return@map false.also { notFound(source) }
        }
        true
    }.all { it }

    /** Catalogue skills and ones installed from a folder or repo; a skill you wrote yourself is never removed. */
    fun remove(ids: List<String>, force: Boolean): Boolean = ids.map { id ->
        if (id in SkillLock.read(dir)) {
            installer.remove(dir, id)
            echo("Removed $id.")
            return@map true
        }
        if (id !in catalogue.ids) {
            if (file(id).exists()) echo("$id was not removed: ${file(id)} is your own skill, so SoPhi leaves it alone. Delete the file yourself to remove it.")
            else notFound(id)
            return@map false
        }
        when (catalogue.remove(dir, id, force)) {
            REMOVED -> echo("Removed $id.")
            NOT_INSTALLED -> echo("$id is not installed.")
            EDITED -> return@map false.also { echo("$id was not removed: you edited it. Use --force to remove it anyway.") }
            NOT_OURS -> return@map false.also { echo("$id was not removed: ${file(id)} didn't come from the catalogue, so SoPhi leaves it alone.") }
            else -> return@map false.also { notFound(id) }
        }
        true
    }.all { it }
}

class SkillsCommand : CliktCommand(
    name = "skills",
    help = "Find, install and manage skills: SoPhi's starter catalogue (no download), a folder, or a git repo"
) {
    override fun run() = Unit
}

const val SKILL_RENAMED_NOTE = "`sophi skill` is now `sophi skills`; the old name goes away in the next release."

/** The old `sophi skill`: hidden, same subcommands as `sophi skills`, for one release. */
class SkillCommand : CliktCommand(name = "skill", hidden = true) {
    override fun run() = echo(SKILL_RENAMED_NOTE, err = true)
}

private fun skillsSubcommands() = listOf(
    SkillsListCommand(), SkillsShowCommand(), SkillsInstallCommand(), SkillsRemoveCommand(),
    SkillReviewCommand(), SkillVerifyCommand()
)

fun skillsCommand() = SkillsCommand().subcommands(skillsSubcommands())
fun legacySkillCommand() = SkillCommand().subcommands(skillsSubcommands())

class SkillsListCommand : CliktCommand(name = "list", help = "List the starter skills and every installed skill") {
    private val project by option("--project", help = "Check ./.sophi/skills instead of ~/.sophi/skills").flag()
    override fun run() { skillsRunner(project) { echo(it) }.list() }
}

class SkillsShowCommand : CliktCommand(name = "show", help = "Print a skill (your installed copy, else the catalogue's)") {
    private val id by argument()
    override fun run() { if (!skillsRunner(false) { echo(it) }.show(id)) throw ProgramResult(1) }
}

class SkillsInstallCommand : CliktCommand(
    name = "install",
    help = "Install skills by catalogue name (see: sophi skills list), from a folder, or from a git URL " +
        "(url#ref for a branch, tag or commit). Skills from a folder or repo are scanned first and pinned in " +
        "skills.lock.json. Nothing already there is replaced without --force."
) {
    private val sources by argument(help = "Catalogue names, folders or git URLs").multiple(required = true)
    private val force by option("--force", "--update", help = "Replace a skill already installed, your edits included").flag()
    private val only by option("--only", help = "From a folder or repo, install only these comma-separated skill ids")
    private val project by option("--project", help = "Install into ./.sophi/skills instead of ~/.sophi/skills").flag()
    override fun run() { if (!skillsRunner(project) { echo(it) }.install(sources, force, only)) throw ProgramResult(1) }
}

class SkillsRemoveCommand : CliktCommand(
    name = "remove",
    help = "Remove installed skills. An edited starter skill needs --force; a skill you wrote yourself is never removed."
) {
    private val ids by argument().multiple(required = true)
    private val force by option("--force", help = "Remove even if you edited it").flag()
    private val project by option("--project", help = "Remove from ./.sophi/skills instead of ~/.sophi/skills").flag()
    override fun run() { if (!skillsRunner(project) { echo(it) }.remove(ids, force)) throw ProgramResult(1) }
}

private fun skillsRunner(project: Boolean, echo: (String) -> Unit) = SkillsCatalogue(
    SkillCatalogue(),
    if (project) Path.of(".sophi", "skills") else Path.of(System.getProperty("user.home"), ".sophi", "skills"),
    SkillInstaller(),
    confirm = { prompt -> print(prompt); readlnOrNull()?.trim()?.lowercase() == "y" },
    echo = echo
)
