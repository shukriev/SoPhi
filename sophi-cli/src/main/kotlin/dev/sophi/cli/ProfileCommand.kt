package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.core.agent.AgentDefinition
import dev.sophi.core.agent.AgentProfiles
import dev.sophi.core.agent.PermissionMode
import dev.sophi.core.agent.profileNameProblem
import dev.sophi.core.agent.renderAgentDefinition
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.schedule.store.TaskStore
import java.nio.file.Path

/** The providers a profile may name: the ones `--provider` takes. */
private val PROVIDERS = listOf("local", "openai-compat", "claude")

/** `sophi profile create/edit` flags; null = leave as is, "" = clear. Lists are comma-separated. */
data class ProfileChanges(
    val description: String? = null,
    val model: String? = null,
    val provider: String? = null,
    val prompt: String? = null,
    val tools: String? = null,
    val mode: String? = null,
    val planFirst: String? = null,
    val skills: String? = null,
    val knowledge: String? = null,
)

private fun csv(s: String) = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }

private inline fun <reified E : Enum<E>> parseEnum(key: String, v: String): E? = if (v.isEmpty()) null else
    enumValues<E>().firstOrNull { it.name.equals(v, ignoreCase = true) }
        ?: throw IllegalArgumentException("$key is one of ${enumValues<E>().joinToString("|") { it.name.lowercase() }}, not '$v'")

/** [base] with [c] applied; throws IllegalArgumentException on a value that doesn't fit. */
internal fun applyChanges(base: AgentDefinition, c: ProfileChanges): AgentDefinition {
    c.provider?.takeIf { it.isNotEmpty() && it !in PROVIDERS }?.let { throw IllegalArgumentException("--provider is one of ${PROVIDERS.joinToString("|")}, not '$it'") }
    return base.copy(
        description = c.description ?: base.description,
        model = c.model?.let { it.ifEmpty { null } } ?: base.model.takeIf { c.model == null },
        provider = c.provider?.let { it.ifEmpty { null } } ?: base.provider.takeIf { c.provider == null },
        systemPrompt = c.prompt ?: base.systemPrompt,
        allowedTools = c.tools?.let(::csv) ?: base.allowedTools,
        permissionMode = c.mode?.let { parseEnum<PermissionMode>("--mode", it) } ?: base.permissionMode.takeIf { c.mode == null },
        planFirst = c.planFirst?.let { parseEnum<PlanFirst>("--plan-first", it) } ?: base.planFirst.takeIf { c.planFirst == null },
        skills = c.skills?.let(::csv) ?: base.skills,
        knowledge = c.knowledge?.let(::csv) ?: base.knowledge,
    )
}

/** What `sophi profile` does. Each returns false, after saying why, when it couldn't. */
class ProfileActions(private val store: AgentProfiles, private val echo: (String) -> Unit) {
    fun list() {
        val all = store.list(echo)
        if (all.isEmpty()) return echo("No profiles. Make one: sophi profile create <name> --tools read_file,web_search --mode ask")
        all.forEach { p -> echo("${p.name}  ${p.model ?: "(your model)"}  ${p.description}") }
    }

    fun show(name: String): Boolean = attempt {
        val p = store.find(name) ?: return@attempt missing(name)
        echo(store.file(name).toString())
        echo(renderAgentDefinition(p).trimEnd())
        if (p.knowledge.isNotEmpty()) echo("Knowledge stores aren't available in this build yet; ${p.knowledge.joinToString()} are kept for when they are.")
        true
    }

    fun create(name: String, c: ProfileChanges): Boolean = attempt {
        profileNameProblem(name)?.let { echo(it); return@attempt false }
        if (store.file(name).toFile().exists()) { echo("Profile $name exists — change it with: sophi profile edit $name"); return@attempt false }
        store.save(applyChanges(AgentDefinition(name, "Profile $name", "", emptyList()), c))
        echo("Created profile $name: ${store.file(name)}")
        true
    }

    fun edit(name: String, c: ProfileChanges): Boolean = attempt {
        val p = store.find(name) ?: return@attempt missing(name)
        store.save(applyChanges(p, c))
        echo("Saved profile $name")
        true
    }

    fun remove(name: String): Boolean =
        store.remove(name).also { echo(if (it) "Removed profile $name" else "No profile named $name") }

    private fun missing(name: String): Boolean = false.also { echo("No profile named $name — see sophi profile list") }

    private fun attempt(block: () -> Boolean): Boolean = try { block() } catch (e: IllegalArgumentException) { echo(e.message ?: "invalid profile"); false }
}

/** `sophi schedule profile <task-id> [<name>]`: narrows a task's runs by a profile; no name clears it. */
class ScheduleProfile(private val home: Path, private val profiles: AgentProfiles, private val echo: (String) -> Unit) {
    fun run(taskId: String, profile: String?): Boolean {
        if (profile != null && runCatching { profiles.find(profile) }.getOrNull() == null) {
            echo("No usable profile named $profile — see sophi profile list"); return false
        }
        val ok = TaskStore(home.resolve("tasks.json")).update(taskId) { it.copy(profile = profile) }
        echo(when {
            !ok -> "No task found with id $taskId"
            profile == null -> "Task $taskId runs without a profile"
            else -> "Task $taskId runs with profile $profile"
        })
        return ok
    }
}

class ProfileCommand : CliktCommand(name = "profile", help = "Named agent profiles: model, prompt, tools, permission mode, skills, knowledge") {
    override fun run() = Unit
}

private fun actions(echo: (String) -> Unit) = ProfileActions(AgentProfiles(), echo)
private fun done(ok: Boolean) { if (!ok) throw ProgramResult(1) }

class ProfileListCommand : CliktCommand(name = "list", help = "List profiles") {
    override fun run() = actions(::echo).list()
}

class ProfileShowCommand : CliktCommand(name = "show", help = "Show a profile's file") {
    private val name by argument()
    override fun run() = done(actions(::echo).show(name))
}

class ProfileRemoveCommand : CliktCommand(name = "remove", help = "Remove a profile") {
    private val name by argument()
    override fun run() = done(actions(::echo).remove(name))
}

/** The flags create and edit share. */
abstract class ProfileWriteCommand(name: String, help: String) : CliktCommand(name = name, help = help) {
    protected val profileName by argument("name")
    private val description by option("--description", help = "One line on what the profile is for")
    private val model by option("--model", help = "Model to use (\"\" = your usual one)")
    private val provider by option("--provider", help = "local, openai-compat or claude (\"\" = your usual one)")
    private val prompt by option("--prompt", help = "Text added to the system prompt")
    private val tools by option("--tools", help = "Comma-separated tool names, * as wildcard (\"\" = every tool)")
    private val mode by option("--mode", help = "ask, auto or god; never more than your own settings allow")
    private val planFirst by option("--plan-first", help = "off, outside or every; never less strict than your own")
    private val skills by option("--skills", help = "Comma-separated skill names (\"\" = every skill)")
    private val knowledge by option("--knowledge", help = "Comma-separated knowledge store names")
    protected fun changes() = ProfileChanges(description, model, provider, prompt, tools, mode, planFirst, skills, knowledge)
}

class ProfileCreateCommand : ProfileWriteCommand("create", "Make a profile") {
    override fun run() = done(actions(::echo).create(profileName, changes()))
}

class ProfileEditCommand : ProfileWriteCommand("edit", "Change a profile; flags not given stay, \"\" clears") {
    override fun run() = done(actions(::echo).edit(profileName, changes()))
}

class ScheduleProfileCommand : CliktCommand(name = "profile", help = "Run a scheduled task with an agent profile (--none to clear)") {
    private val scheduleDirStr: String by option("--schedule-dir").default(defaultScheduleDir().toString())
    private val id by argument("task-id")
    private val profile by argument("profile").optional()
    private val none by option("--none", help = "Run the task without a profile").flag()
    override fun run() {
        if ((profile == null) == !none) { echo("Give a profile name or --none"); throw ProgramResult(1) }
        done(ScheduleProfile(Path.of(scheduleDirStr), AgentProfiles(), ::echo).run(id, profile))
    }
}

/** The mode the user's own flags and settings give. */
internal fun userMode(auto: Boolean, god: Boolean): PermissionMode = when {
    god -> PermissionMode.GOD
    auto -> PermissionMode.AUTO
    else -> PermissionMode.ASK
}

/**
 * Provider type, base URL and model for a chat with [profile]: a flag beats the profile, the profile beats saved
 * settings and defaults. A profile that moves to another provider drops a saved base URL meant for the old one.
 */
internal fun profileProvider(type: String, baseUrl: String?, model: String?, profile: AgentDefinition?, flagged: Set<String>): Triple<String, String?, String?> {
    if (profile == null) return Triple(type, baseUrl, model)
    val t = if ("provider" in flagged) type else profile.provider ?: type
    val url = if (t == type || "base-url" in flagged) baseUrl else null
    val m = if ("model" in flagged) model else profile.model ?: model
    return Triple(t, url, m)
}

/** What `sophi --profile` says at start: a mode it can't have, knowledge stores this build can't attach. */
internal fun profileNotes(profile: AgentDefinition?, user: PermissionMode): List<String> = listOfNotNull(
    profile?.permissionMode?.takeIf { it > user }?.let {
        "profile ${profile.name} asks for ${it.name.lowercase()} mode; your settings allow ${user.name.lowercase()}, so it stays at ${user.name.lowercase()}"
    },
    profile?.knowledge?.takeIf { it.isNotEmpty() }?.let {
        "profile ${profile.name}: knowledge stores (${it.joinToString()}) aren't available in this build yet, so the chat runs without them"
    },
)
