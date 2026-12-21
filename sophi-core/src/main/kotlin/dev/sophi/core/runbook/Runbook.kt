package dev.sophi.core.runbook

import dev.sophi.core.agent.DirectCallResult
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.tools.ToolRegistry
import it.krzeminski.snakeyaml.engine.kmp.api.Dump
import it.krzeminski.snakeyaml.engine.kmp.api.DumpSettings
import it.krzeminski.snakeyaml.engine.kmp.api.Load
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import it.krzeminski.snakeyaml.engine.kmp.common.FlowStyle
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries

@Serializable
data class RunbookParam(val description: String = "", val default: String? = null, val pattern: String? = null)

@Serializable
data class RunbookRead(val id: String, val tool: String, val args: JsonObject = JsonObject(emptyMap()))

@Serializable
data class RunbookStep(val tool: String, val args: JsonObject = JsonObject(emptyMap()), val optional: Boolean = false)

@Serializable
data class Runbook(
    val name: String,
    val version: Int = 0,
    val description: String = "",
    val from: String? = null,
    val params: Map<String, RunbookParam> = emptyMap(),
    val reads: List<RunbookRead> = emptyList(),
    val steps: List<RunbookStep>,
)

/** `offboard@3`. */
fun Runbook.ref(): String = "$name@$version"

@Serializable
data class RunbookCall(val name: String, val params: Map<String, String> = emptyMap())

/** What a run may touch: the tools it can see, the permission rules, and the one way to call a tool. */
class RunbookScope @JvmOverloads constructor(
    val tools: ToolRegistry,
    val rules: PermissionRules?,
    val unattended: Boolean,
    /** Masks secrets in text a stop reason quotes; runs before the reason is cut, so a secret can't be left as a fragment. */
    val mask: (String) -> String = { it },
    val call: suspend (tool: String, argumentsJson: String) -> DirectCallResult,
)

/** A run that stops before it changes anything; [nothingToChange] marks a stop that made no plan on purpose; [missingServer] names a connector that isn't connected. */
class RunbookStopped(message: String, val nothingToChange: Boolean = false, val missingServer: String? = null) : Exception(message)

val RUNBOOK_NAME = Regex("[a-z0-9-]+")

// Unknown keys are an error: a typo like `stpes` must not be silently ignored.
private val rbJson = Json { encodeDefaults = false; explicitNulls = false; ignoreUnknownKeys = false }

/** One YAML file per runbook, `<dir>/<name>.yaml`. Writes are atomic (temp file + move). */
class RunbookStore(val dir: Path) {

    /** Newest file first (mtime); unreadable files are skipped. */
    fun list(): List<Runbook> {
        if (!dir.exists()) return emptyList()
        return dir.listDirectoryEntries("*.yaml")
            .sortedByDescending { runCatching { it.getLastModifiedTime() }.getOrNull() }
            .mapNotNull { f -> runCatching { get(f.fileName.toString().removeSuffix(".yaml")) }.getOrNull() }
    }

    /** null = no file; [IllegalArgumentException] `<name>.yaml: <why>` = bad name or unreadable file. */
    fun get(name: String): Runbook? {
        val file = file(name)
        if (!file.exists()) return null
        return parse(name, file)
    }

    fun text(name: String): String? = file(name).let { if (it.exists()) Files.readString(it) else null }

    /** Returns the text written. */
    fun save(runbook: Runbook): String {
        val text = dump(runbook)
        writeText(runbook.name, text)
        return text
    }

    /** Raw text, for `versions revert`; refused unless [get] would accept it. */
    fun writeText(name: String, text: String) {
        val target = file(name)
        parse(name, text)
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, name, ".tmp")
        try {
            Files.writeString(tmp, text)
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.deleteIfExists()
        }
    }

    fun remove(name: String): Boolean = file(name).deleteIfExists()

    private fun file(name: String): Path {
        require(RUNBOOK_NAME.matches(name)) { "$name.yaml: a runbook name is lowercase letters, digits and dashes" }
        return dir.resolve("$name.yaml")
    }

    private fun parse(name: String, file: Path): Runbook = parse(name) { Files.readString(file) } // strict UTF-8

    private fun parse(name: String, text: String): Runbook = parse(name) { text }

    private fun parse(name: String, read: () -> String): Runbook {
        val rb = try {
            val text = read()
            val root = Load(LoadSettings.builder().build()).loadOne(text) ?: error("the file is empty")
            rbJson.decodeFromJsonElement(Runbook.serializer(), toJson(root))
        } catch (e: Exception) {
            throw IllegalArgumentException("$name.yaml: ${e.message?.lineSequence()?.firstOrNull { it.isNotBlank() } ?: e.javaClass.simpleName}", e)
        }
        require(rb.name == name) { "$name.yaml: name is '${rb.name}', it must match the file name" }
        return rb
    }

    private fun dump(rb: Runbook): String =
        Dump(DumpSettings.builder().setDefaultFlowStyle(FlowStyle.BLOCK).build())
            .dumpToString(fromJson(rbJson.encodeToJsonElement(Runbook.serializer(), rb)))
}

private fun toJson(v: Any?): JsonElement = when (v) {
    null -> JsonNull
    is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJson(x) })
    is List<*> -> JsonArray(v.map(::toJson))
    is Boolean -> JsonPrimitive(v)
    is Number -> JsonPrimitive(v)
    else -> JsonPrimitive(v.toString()) // unexpected nodes and non-string keys are stringified
}

private fun fromJson(e: JsonElement): Any? = when (e) {
    is JsonNull -> null
    is JsonObject -> e.entries.associate { (k, x) -> k to fromJson(x) }
    is JsonArray -> e.map(::fromJson)
    is JsonPrimitive -> when {
        e.isString -> e.content
        e.content == "true" || e.content == "false" -> e.content.toBoolean()
        else -> e.content.toLongOrNull() ?: e.content.toDouble()
    }
}
