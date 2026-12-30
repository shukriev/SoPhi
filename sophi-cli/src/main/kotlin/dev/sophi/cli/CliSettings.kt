package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.parameters.options.OptionDelegate
import com.github.ajalt.clikt.sources.ExperimentalValueSourceApi
import com.github.ajalt.clikt.sources.MapValueSource
import dev.sophi.core.tools.BashSandbox
import dev.sophi.core.tools.HostOs
import dev.sophi.core.tools.SandboxMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

val DEFAULT_SETTINGS_FILE: Path = Path.of(System.getProperty("user.home"), ".sophi", "settings.json")

sealed interface SettingKind {
    object Bool : SettingKind
    data class Choice(val values: List<String>) : SettingKind
    object Int : SettingKind
    /** A number >= 0, e.g. dollars. */
    object Decimal : SettingKind
    object Text : SettingKind
}

/** One `sophi` start flag (its long name without `--`); [live] ones change the running session, the rest apply next start. */
data class Setting(val key: String, val kind: SettingKind, val live: Boolean = false, val group: String, val label: String = defaultLabel(key))

/** `auto-exit-token-view` → `Auto exit token view`. */
internal fun defaultLabel(key: String): String = key.replace('-', ' ').replaceFirstChar { it.uppercase() }

/** The menu's sections, in order. */
val SETTING_GROUPS = listOf("MODEL", "SAFETY", "TOOLS", "MEMORY", "DISPLAY", "CONNECTIONS")

private fun live(key: String, kind: SettingKind, group: String, label: String = defaultLabel(key)) = Setting(key, kind, live = true, group = group, label = label)
private fun next(key: String, kind: SettingKind, group: String, label: String = defaultLabel(key)) = Setting(key, kind, group = group, label = label)

/** Every `sophi` start flag, in menu order: by group, the ones that change the running session first within it. */
val CLI_SETTINGS: List<Setting> = listOf(
    live("model", SettingKind.Text, "MODEL"),
    next("setup", SettingKind.Text, "MODEL", "Setup"),
    next("provider", SettingKind.Choice(listOf("local", "openai-compat", "claude")), "MODEL"),
    next("base-url", SettingKind.Text, "MODEL", "Base URL"),
    next("fallback-models", SettingKind.Text, "MODEL"),
    next("context-window-tokens", SettingKind.Int, "MODEL", "Context window"),
    next("max-tokens", SettingKind.Int, "MODEL"),
    next("llm-timeout-seconds", SettingKind.Int, "MODEL", "LLM timeout (s)"),
    next("llm-max-retries", SettingKind.Int, "MODEL", "LLM retries"),
    next("system", SettingKind.Text, "MODEL"),
    next("goal-escalation-model", SettingKind.Text, "MODEL", "Goal escalation"),
    next("catalog-refresh", SettingKind.Bool, "MODEL"),
    live("sandbox", SettingKind.Choice(listOf("off", "native", "seatbelt", "docker")), "SAFETY"),
    live("network", SettingKind.Bool, "SAFETY"),
    live("docker-image", SettingKind.Text, "SAFETY"),
    live("auto", SettingKind.Bool, "SAFETY"),
    live("max-cost-usd", SettingKind.Decimal, "SAFETY", "Max cost per session"),
    next("guardian", SettingKind.Bool, "SAFETY"),
    next("guardian-model", SettingKind.Text, "SAFETY"),
    next("read-check", SettingKind.Choice(listOf("off", "shadow", "hold")), "SAFETY"),
    next("plan-first", SettingKind.Choice(listOf("outside", "every", "off")), "SAFETY"),
    next("trust-read-only-hints", SettingKind.Bool, "SAFETY"),
    next("other-agent-skills", SettingKind.Bool, "TOOLS"),
    next("other-agent-hooks", SettingKind.Bool, "TOOLS"),
    next("other-agent-user-hooks", SettingKind.Bool, "TOOLS"),
    next("subagent-worktrees", SettingKind.Bool, "TOOLS"),
    next("code-mode", SettingKind.Bool, "TOOLS"),
    next("task-brief", SettingKind.Bool, "TOOLS"),
    next("os-calendar", SettingKind.Bool, "TOOLS", "OS calendar"),
    next("result-page-chars", SettingKind.Int, "TOOLS", "Result page size"),
    next("agents-dir", SettingKind.Text, "TOOLS"),
    next("schedule-dir", SettingKind.Text, "TOOLS"),
    next("reports-dir", SettingKind.Text, "TOOLS"),
    next("schedule-workdir", SettingKind.Text, "TOOLS", "Schedule workdir"),
    next("alert-channels", SettingKind.Text, "TOOLS"),
    next("alert-telegram-chat", SettingKind.Text, "TOOLS", "Alert Telegram chat"),
    next("plans-dir", SettingKind.Text, "TOOLS"),
    next("memory", SettingKind.Bool, "MEMORY"),
    next("embedding-model", SettingKind.Text, "MEMORY"),
    next("embedding-base-url", SettingKind.Text, "MEMORY", "Embedding base URL"),
    next("embedding-dimensions", SettingKind.Int, "MEMORY"),
    next("sessions-dir", SettingKind.Text, "MEMORY"),
    live("status-bar", SettingKind.Bool, "DISPLAY"),
    next("token-view-key", SettingKind.Text, "DISPLAY"),
    next("auto-exit-token-view", SettingKind.Bool, "DISPLAY"),
    next("open-artifacts", SettingKind.Bool, "DISPLAY"),
    next("octopus", SettingKind.Bool, "DISPLAY"),
    next("update-check", SettingKind.Bool, "DISPLAY"),
    next("mcp-config", SettingKind.Text, "CONNECTIONS", "MCP config"),
    next("hub-port", SettingKind.Int, "CONNECTIONS"),
    next("no-remote", SettingKind.Bool, "CONNECTIONS"),
)

/**
 * Per-run (`session`), secret (API keys stay in env vars or flags, never in a plain file), or too
 * dangerous to switch on for every later run by one key press (`god-mode`), or how this one run talks to its caller (`mode`),
 * or picked per run (`profile`: it already holds its own settings).
 */
val EXCLUDED_FROM_SETTINGS = setOf("session", "api-key", "brave-api-key", "god-mode", "mode", "kb", "profile")

/** `~/.sophi/settings.json`: a flat object from setting key to string value. Keys it doesn't know are kept. */
class CliSettingsStore(val file: Path = DEFAULT_SETTINGS_FILE, private val onWarning: (String) -> Unit) {
    /** The last parse, kept while the file's time and size are unchanged: the menu reads it for every row. */
    private class Parsed(val stamp: Pair<Long, Long>, val values: Map<String, String>, val broken: Boolean, val raw: JsonObject = JsonObject(emptyMap()))
    private var parsed: Parsed? = null

    fun saved(): Map<String, String> = parse().values

    private fun parse(): Parsed {
        if (!file.exists()) return Parsed(0L to -1L, emptyMap(), broken = false)
        val stamp = Files.getLastModifiedTime(file).toMillis() to Files.size(file)
        parsed?.takeIf { it.stamp == stamp }?.let { return it }
        return runCatching {
            val raw = Json.parseToJsonElement(file.readText()).jsonObject
            Parsed(stamp, raw.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeUnless { it is JsonNull }?.let { k to it.content } }.toMap(), broken = false, raw = raw)
        }.getOrElse {
            onWarning("settings: $file isn't valid JSON (${it.message?.lineSequence()?.first()}) — using defaults")
            Parsed(stamp, emptyMap(), broken = true)
        }.also { parsed = it }
    }

    /** Why a change can't be saved now: overwriting a file that doesn't parse would lose what was typed into it. */
    fun cannotSave(): String? = if (parse().broken) "$file isn't valid JSON — fix or delete it to save settings" else null

    /**
     * What `sophi` reads at start: known settings whose value fits, booleans normalised. Anything
     * else is warned about and skipped, so a hand-edited value can't stop every `sophi` command.
     */
    fun usable(): Map<String, String> = saved().mapNotNull { (key, value) ->
        val setting = CLI_SETTINGS.firstOrNull { it.key == key }
        when {
            key in EXCLUDED_FROM_SETTINGS -> null.also { onWarning("settings: $key isn't read from $file — pass --$key when you want it") }
            setting == null -> null // a newer version's setting
            else -> {
                val problem = validate(setting, value)
                if (problem != null) { onWarning("settings: ignoring $key in $file: $problem"); null }
                else key to normalise(setting, value)
            }
        }
    }.toMap()

    /** Why [value] doesn't fit [setting], or null. */
    fun validate(setting: Setting, value: String): String? = when (val kind = setting.kind) {
        SettingKind.Bool -> if (value.lowercase() in BOOLS) null else "${setting.key} is on or off"
        is SettingKind.Choice -> if (value in kind.values) null else "${setting.key} is one of ${kind.values.joinToString("|")}"
        SettingKind.Int -> when {
            value.toIntOrNull() == null -> if (value.isNotEmpty() && value.all { it.isDigit() }) "${setting.key} is too large" else "${setting.key} is a whole number"
            value.toInt() < 0 -> "${setting.key} is a whole number"
            setting.key == "hub-port" && value.toInt() !in 1..65535 -> "hub-port is 1 to 65535"
            else -> null
        }
        SettingKind.Decimal -> if (value.toDoubleOrNull()?.let { it.isFinite() && it >= 0 } == true) null else "${setting.key} is a number, 0 or more"
        SettingKind.Text -> null
    }

    /** The form the file and Clikt read: booleans as true/false. */
    fun normalise(setting: Setting, value: String): String =
        if (setting.kind == SettingKind.Bool) (value.lowercase() in TRUE).toString() else value

    /** Null when saved, otherwise [cannotSave]'s reason. */
    fun save(key: String, value: String): String? = cannotSave() ?: null.also { write(JsonObject(parse().raw + (key to JsonPrimitive(value)))) }
    fun reset(key: String): String? = cannotSave() ?: null.also { write(JsonObject(parse().raw - key)) }

    /** Writes [values] whole: keys this store doesn't edit keep their JSON, whatever its type. */
    private fun write(values: JsonObject) {
        parsed = null // the file is rewritten: never serve the old parse, even if time and size happen to match
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, "settings", ".json")
        tmp.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), values))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        val TRUE = setOf("true", "on")
        val BOOLS = TRUE + setOf("false", "off")
    }
}

/**
 * Saved settings become this command's option defaults: a flag beats the file, the file beats the
 * built-in default. Subcommand options are keyed `goal.run.model`, so only the root reads the file.
 */
@OptIn(ExperimentalValueSourceApi::class)
fun CliktCommand.readSettingsFrom(store: CliSettingsStore) {
    context { valueSource = MapValueSource(store.usable()) }
}

/** After parsing: each option's value this run, by long name without `--` (null as ""). */
fun CliktCommand.effectiveValues(): Map<String, String> = registeredOptions()
    .filterIsInstance<OptionDelegate<*>>()
    .associate { o -> o.names.maxBy { it.length }.removePrefix("--") to (runCatching { o.value }.getOrNull()?.toString() ?: "") }

/** Where [key]'s value this run came from. */
fun origin(key: String, argv: List<String>, store: CliSettingsStore): String = when {
    argv.any { it == "--$key" || it == "--no-$key" || it.startsWith("--$key=") } -> "flag"
    key in store.saved() -> "saved"
    else -> "default"
}

/** One line on where `bash` runs. */
fun sandboxStatus(sb: BashSandbox): String {
    val net = if (sb.network) "network on" else "network off"
    return when (sb.mode) {
        SandboxMode.OFF -> "Sandbox: off — bash runs unsandboxed"
        SandboxMode.SEATBELT -> "Sandbox: seatbelt, $net — bash can write only to the workspace, temp folders and tool caches"
        SandboxMode.NATIVE -> nativeSandboxStatus(HostOs.current, sb.network)
        SandboxMode.DOCKER -> "Sandbox: docker (${sb.image}), $net — bash runs in a container; only the workspace is shared"
    }
}

/** The native sandbox's status line: what [os]'s own sandbox really lets bash write, and whether the network can go off. */
fun nativeSandboxStatus(os: HostOs, network: Boolean): String {
    val net = if (network) "network on" else "network off"
    return when (os) {
        HostOs.MAC, HostOs.LINUX -> "Sandbox: native, $net — bash can write only to the workspace, temp folders and tool caches"
        HostOs.WINDOWS -> "Sandbox: native, $net — bash can write only to the workspace and its own temp folder; " +
            "tool caches under %LOCALAPPDATA% aren't writable, and the network can't be turned off on Windows yet"
        HostOs.OTHER -> "Sandbox: native — isn't available on this computer yet; use the Docker sandbox"
    }
}
