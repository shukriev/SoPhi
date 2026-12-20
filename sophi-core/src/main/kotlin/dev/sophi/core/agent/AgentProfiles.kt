package dev.sophi.core.agent

import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.permissions.globMatches
import dev.sophi.core.tools.RESULT_READ_NAME
import dev.sophi.core.tools.TOOL_SEARCH_NAME
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

/** How much runs without asking, least first: a profile can only move down this list. */
enum class PermissionMode { ASK, AUTO, GOD }

/** The user's [user] mode, lowered to [profile]'s when that is lower; never raised. */
fun narrowMode(user: PermissionMode, profile: PermissionMode?): PermissionMode =
    if (profile == null) user else minOf(user, profile)

/** The stricter of the two (off < outside < every). */
fun stricterPlanFirst(user: PlanFirst, profile: PlanFirst?): PlanFirst =
    if (profile == null) user else maxOf(user, profile)

/** Whether a profile with [allowed] tool names (globs) keeps [tool]. Empty = every tool; result paging and tool search always stay. */
fun toolAllowedBy(allowed: List<String>, tool: String): Boolean =
    allowed.isEmpty() || tool == RESULT_READ_NAME || tool == TOOL_SEARCH_NAME || allowed.any { globMatches(it, tool) }

private val NAME = Regex("[a-z0-9][a-z0-9_-]{0,63}")
private val WINDOWS_DEVICES = setOf("con", "prn", "aux", "nul") + (1..9).flatMap { listOf("com$it", "lpt$it") }

/** Why [name] can't be a profile, or null. Same rule on every OS, so a profile file moves between machines. */
fun profileNameProblem(name: String): String? = when {
    !NAME.matches(name) -> "a profile name is lower-case letters, digits, - and _ (up to 64), starting with a letter or digit: '$name'"
    name in WINDOWS_DEVICES -> "'$name' is a reserved file name on Windows; pick another"
    else -> null
}

/**
 * Agent profiles: [AgentDefinition] files (the subagent format, plus provider, permission mode, plan-first,
 * skills and knowledge) in [dir], one `<name>.md` each. Read fresh on every call, so an edit applies at once.
 */
class AgentProfiles(val dir: Path = DEFAULT_DIR) {
    fun file(name: String): Path = dir.resolve("$name.md")

    /** Every readable profile by name; a broken file is reported to [onWarning] and skipped. */
    fun list(onWarning: (String) -> Unit = { System.err.println(it) }): List<AgentDefinition> =
        if (!dir.exists()) emptyList()
        else dir.listDirectoryEntries("*.md").filter { it.isRegularFile() }.sorted().mapNotNull { f ->
            runCatching { parse(f) }.onFailure { onWarning("profile ${f.fileName}: ${it.message}") }.getOrNull()
        }

    /** The profile named [name]; null when there is none. Throws when its file doesn't parse. */
    fun find(name: String): AgentDefinition? {
        if (profileNameProblem(name) != null) return null
        val f = file(name)
        return if (f.isRegularFile()) parse(f).takeIf { it.name == name } else null
    }

    fun save(profile: AgentDefinition) {
        profileNameProblem(profile.name)?.let { throw IllegalArgumentException(it) }
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, profile.name, ".tmp")
        Files.writeString(tmp, renderAgentDefinition(profile))
        Files.move(tmp, file(profile.name), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    fun remove(name: String): Boolean = profileNameProblem(name) == null && file(name).deleteIfExists()

    private fun parse(f: Path) = parseAgentDefinition(f.readText(), f, requireBody = false)

    companion object {
        val DEFAULT_DIR: Path = Path.of(System.getProperty("user.home"), ".sophi", "profiles")
    }
}
