package dev.sophi.extensions.hooks

import dev.sophi.core.permissions.PermissionRules
import dev.sophi.extensions.HookPoint
import java.io.File
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class HookSource(val label: String, val defaultTimeoutSeconds: Long) {
    CLAUDE_CODE("Claude Code", 60), CODEX("Codex", 600)
}

/** One command hook from another agent's file, at the SoPhi [point] its [event] maps to. */
data class ForeignHook(
    val file: Path,
    val source: HookSource,
    val event: String,
    val point: HookPoint,
    val matcher: String?,
    val command: String,
    val commandWindows: String? = null,
    val timeoutSeconds: Long = source.defaultTimeoutSeconds,
)

/** What a file gave: hooks to run, entries [skipped] with the reason, [notes] on hooks kept with a limit. */
data class ParsedHooks(val hooks: List<ForeignHook>, val skipped: List<String>, val notes: List<String> = emptyList())

/** A hook file as loaded: project files run only when [trusted]. */
data class HookFile(val path: Path, val source: HookSource, val project: Boolean, val trusted: Boolean, val parsed: ParsedHooks) {
    val active: Boolean get() = !project || trusted
}

/** A hook's answer: [block] reason, [context] for the model, [rewrite] of the tool input, [warning] for the user. */
data class HookAnswer(val block: String? = null, val context: String? = null, val rewrite: JsonElement? = null, val warning: String? = null)

/** Claude Code (`settings.json` "hooks") and Codex (`hooks.json`) command hooks, read in place and mapped to SoPhi. */
object ForeignHooks {
    private val json = Json { ignoreUnknownKeys = true }

    val EVENTS: Map<String, HookPoint> = mapOf(
        "PreToolUse" to HookPoint.BEFORE_TOOL,
        "PermissionRequest" to HookPoint.ON_CONFIRMATION,
        "PostToolUse" to HookPoint.AFTER_TOOL,
        "UserPromptSubmit" to HookPoint.BEFORE_TURN,
        "SessionStart" to HookPoint.ON_SESSION_START,
        "Stop" to HookPoint.AFTER_TURN,
        "SessionEnd" to HookPoint.ON_SESSION_END,
        "PreCompact" to HookPoint.BEFORE_COMPACTION,
        "PostCompact" to HookPoint.AFTER_COMPACTION,
    )
    private val TOOL_EVENTS = setOf("PreToolUse", "PermissionRequest", "PostToolUse")

    /** SoPhi tool -> the names other agents call it (first = the name a hook is shown). */
    private val CLAUDE_NAMES = mapOf(
        "bash" to listOf("Bash"), "read_file" to listOf("Read"), "write_file" to listOf("Write"),
        "edit_file" to listOf("Edit"), "apply_patch" to listOf("apply_patch", "Edit", "Write"),
        "glob" to listOf("Glob"), "grep" to listOf("Grep"), "fetch_url" to listOf("WebFetch"), "web_search" to listOf("WebSearch"),
    )
    // ponytail: SoPhi's built-in tool names, copied for load-time matcher checks; add a name here when a tool is added
    private val SOPHI_TOOLS = setOf(
        "apply_patch", "archive_extract", "archive_list", "ask_user", "bash", "bash_kill", "bash_output", "delete_file",
        "edit_file", "fetch_url", "get_current_datetime", "glob", "grep", "install_skill", "invoke_claude_code", "move_file",
        "read_file", "result_read", "session_search", "sqlite_show", "subagent_cancel", "subagent_result", "todo",
        "web_inspect", "web_search", "write_file",
    )
    private val KNOWN_NAMES = SOPHI_TOOLS + CLAUDE_NAMES.values.flatten()
    private val PLAIN = Regex("[\\w|]+")

    /** The names a matcher is tested against: other agents' names for [sophiName], then the SoPhi name. MCP `s__t` is `mcp__s__t`. */
    fun names(sophiName: String): List<String> =
        (CLAUDE_NAMES[sophiName] ?: if ("__" in sophiName) listOf("mcp__$sophiName") else emptyList()) + sophiName

    fun claudeName(sophiName: String): String = names(sophiName).first()

    /** `*`, empty or none = all; a plain `A|B` list matches whole names; anything else is a regex searched in the name. */
    fun matches(matcher: String?, names: List<String>): Boolean {
        if (matcher.isNullOrEmpty() || matcher == "*") return true
        val re = Regex(matcher)
        return if (PLAIN.matches(matcher)) names.any { re.matches(it) } else names.any { re.containsMatchIn(it) }
    }

    fun toolMatches(matcher: String?, sophiName: String): Boolean = matches(matcher, names(sophiName))

    fun parse(text: String, file: Path, source: HookSource): ParsedHooks {
        val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse {
            return ParsedHooks(emptyList(), listOf("could not read the file: ${it.message?.lineSequence()?.first()}"))
        }
        val events = (root["hooks"] as? JsonObject) ?: return ParsedHooks(emptyList(), emptyList())
        if ((root["disableAllHooks"] as? JsonPrimitive)?.booleanOrNull == true) {
            return ParsedHooks(emptyList(), listOf("all hooks: the file sets disableAllHooks"))
        }
        val hooks = mutableListOf<ForeignHook>()
        val skipped = mutableListOf<String>()
        val notes = mutableListOf<String>()
        for ((event, groups) in events) {
            val point = EVENTS[event]
            val groupList = runCatching { groups.jsonArray.map { it.jsonObject } }.getOrElse {
                skipped += "$event: not a list of matcher groups"; continue
            }
            if (point == null) {
                skipped += "$event: SoPhi has no matching event (${groupList.sumOf { g -> (g["hooks"] as? JsonArray)?.size ?: 0 }} hook(s))"
                continue
            }
            for (group in groupList) {
                val matcher = (group["matcher"] as? JsonPrimitive)?.contentOrNull
                val label = if (matcher.isNullOrEmpty()) event else "$event '$matcher'"
                val problem = matcherProblem(event, matcher)
                if (problem != null) { skipped += "$label: $problem"; continue }
                if (event in TOOL_EVENTS && matcher != null && PLAIN.matches(matcher)) {
                    val unknown = matcher.split('|').filter { it.isNotEmpty() && it !in KNOWN_NAMES }
                    if (unknown.isNotEmpty()) notes += "$label: ${unknown.joinToString()} has no SoPhi tool; the other names still match"
                }
                for (h in (group["hooks"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }) {
                    val type = (h["type"] as? JsonPrimitive)?.contentOrNull ?: "command"
                    val command = (h["command"] as? JsonPrimitive)?.contentOrNull
                    when {
                        type != "command" -> skipped += "$label: a '$type' hook — SoPhi runs command hooks only"
                        command.isNullOrBlank() -> skipped += "$label: a command hook with no command"
                        else -> {
                            if ((h["async"] as? JsonPrimitive)?.booleanOrNull == true) notes += "$label: async hook runs in line (SoPhi waits for it)"
                            hooks += ForeignHook(
                                file, source, event, point, matcher?.takeIf { it.isNotEmpty() }, command,
                                ((h["commandWindows"] ?: h["command_windows"]) as? JsonPrimitive)?.contentOrNull,
                                (h["timeout"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: source.defaultTimeoutSeconds,
                            )
                        }
                    }
                }
            }
        }
        return ParsedHooks(hooks, skipped, notes)
    }

    /** Why a matcher can never fire in SoPhi, or null when it can. */
    private fun matcherProblem(event: String, matcher: String?): String? {
        if (matcher.isNullOrEmpty() || matcher == "*") return null
        if (runCatching { Regex(matcher) }.isFailure) return "the matcher isn't a valid pattern"
        return when (event) {
            in TOOL_EVENTS -> if ("mcp__" in matcher || matches(matcher, KNOWN_NAMES.toList())) null else "matches no SoPhi tool"
            "SessionStart" -> if (matches(matcher, listOf("startup"))) null else "SoPhi sessions only start as 'startup'"
            else -> null // UserPromptSubmit, Stop: matcher ignored, as in Claude Code; compaction: manual or auto
        }
    }

    /** The files SoPhi reads: user level, then project level ([cwd]). A project path that is a user path counts as user. */
    fun files(home: Path, codexHome: Path, cwd: Path): List<Triple<Path, HookSource, Boolean>> {
        val user = listOf(home.resolve(".claude/settings.json") to HookSource.CLAUDE_CODE, codexHome.resolve("hooks.json") to HookSource.CODEX)
        val project = listOf(
            cwd.resolve(".claude/settings.json") to HookSource.CLAUDE_CODE,
            cwd.resolve(".claude/settings.local.json") to HookSource.CLAUDE_CODE,
            cwd.resolve(".codex/hooks.json") to HookSource.CODEX,
        )
        val userPaths = user.map { it.first.toAbsolutePath().normalize() }.toSet()
        return user.map { Triple(it.first, it.second, false) } +
            project.filter { it.first.toAbsolutePath().normalize() !in userPaths }.map { Triple(it.first, it.second, true) }
    }

    /** Every hook file that exists and has hooks, with project trust from [trustFile] (see [PermissionRules.contentTrusted]). */
    fun load(home: Path, codexHome: Path, cwd: Path, trustFile: Path): List<HookFile> =
        files(home, codexHome, cwd).filter { it.first.exists() }.mapNotNull { (path, source, project) ->
            val parsed = runCatching { parse(path.readText(), path, source) }
                .getOrElse { ParsedHooks(emptyList(), listOf("could not read the file: ${it.message}")) }
            if (parsed.hooks.isEmpty() && parsed.skipped.isEmpty()) null
            else HookFile(path, source, project, project && PermissionRules.contentTrusted(trustFile, path), parsed)
        }

    /** Default `$CODEX_HOME`, else `~/.codex`. */
    fun codexHome(home: Path): Path = System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: home.resolve(".codex")

    /** Claude-shaped `tool_input`: `file_path` (absolute) next to SoPhi's `path`, `command` next to apply_patch's `patch`. */
    fun toolInput(sophiName: String, argumentsJson: String, cwd: Path): JsonObject {
        val args = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }.getOrElse { return JsonObject(emptyMap()) }
        val extra = buildMap {
            (args["path"] as? JsonPrimitive)?.contentOrNull?.takeIf { sophiName in CLAUDE_NAMES && sophiName != "apply_patch" }
                ?.let { put("file_path", JsonPrimitive(cwd.resolve(it).normalize().toString())) }
            if (sophiName == "apply_patch") args["patch"]?.let { put("command", it) }
        }
        return JsonObject(args + extra)
    }

    /** A hook's `updatedInput` back to SoPhi arguments (the inverse of [toolInput]). */
    fun fromToolInput(sophiName: String, input: JsonObject): String {
        val out = input.toMutableMap()
        if (sophiName == "apply_patch") out.remove("command")?.let { out["patch"] = it }
        else out.remove("file_path")?.let { out["path"] = it }
        return JsonObject(out).toString()
    }

    /** The process for a hook. Windows: Codex `commandWindows` via cmd, else Git Bash as Claude Code does, else cmd. */
    fun shell(windows: Boolean, command: String, commandWindows: String?, gitBash: String?): List<String> = when {
        !windows -> listOf("sh", "-c", command)
        commandWindows != null -> listOf("cmd.exe", "/d", "/s", "/c", commandWindows)
        gitBash != null -> listOf(gitBash, "-c", command)
        else -> listOf("cmd.exe", "/d", "/s", "/c", command)
    }

    /** `bash.exe` on [path], skipping System32 (that one is the WSL launcher, not Git Bash). */
    fun gitBashOn(path: String, separator: String, exists: (String) -> Boolean): String? =
        path.split(separator).filter { it.isNotBlank() && !it.contains("system32", ignoreCase = true) }
            .map { it.trimEnd('\\', '/') + "\\bash.exe" }.firstOrNull(exists)

    /** Reads a finished hook the way Claude Code and Codex do. */
    fun answer(event: String, exit: Int, stdout: String, stderr: String): HookAnswer {
        if (exit == 2) return HookAnswer(block = stderr.trim().ifEmpty { "blocked by a hook" })
        if (exit != 0) return HookAnswer(warning = "exited $exit${stderr.trim().takeIf { it.isNotEmpty() }?.let { ": $it" } ?: ""}")
        val out = stdout.trim()
        val obj = if (out.startsWith("{")) runCatching { json.parseToJsonElement(out).jsonObject }.getOrNull() else null
        if (obj == null) {
            return HookAnswer(context = out.takeIf { it.isNotEmpty() && event in setOf("UserPromptSubmit", "SessionStart") })
        }
        fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
        val specific = obj["hookSpecificOutput"] as? JsonObject
        val decision = specific?.get("decision") as? JsonObject
        val block = when {
            specific?.str("permissionDecision") == "deny" -> specific.str("permissionDecisionReason") ?: "denied by a hook"
            decision?.str("behavior") == "deny" -> decision.str("message") ?: "denied by a hook"
            obj.str("decision") == "block" -> obj.str("reason") ?: "blocked by a hook"
            else -> null
        }
        val stop = obj["continue"].let { (it as? JsonPrimitive)?.booleanOrNull == false }
        val warning = listOfNotNull(obj.str("systemMessage"), obj.str("stopReason")?.takeIf { stop }).joinToString(" — ").ifEmpty { null }
        return HookAnswer(block, specific?.str("additionalContext"), specific?.get("updatedInput")?.takeIf { it !is JsonNull }, warning)
    }

    internal val windows: Boolean get() = System.getProperty("os.name").orEmpty().startsWith("Windows")

    internal fun detectGitBash(): String? =
        System.getenv("CLAUDE_CODE_GIT_BASH_PATH")?.takeIf { File(it).isFile }
            ?: gitBashOn(System.getenv("PATH").orEmpty(), File.pathSeparator) { File(it).isFile }
}
