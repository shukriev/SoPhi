package dev.sophi.core.tools

import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.permissions.pathSubject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/** A language server SoPhi can start when the user has it installed: [program] on PATH, run with [args]. */
data class LspServer(val program: String, val args: List<String>, val languageIds: Map<String, String>, val install: String)

val LSP_SERVERS = listOf(
    LspServer("kotlin-language-server", emptyList(), mapOf("kt" to "kotlin", "kts" to "kotlin"), "kotlin-language-server"),
    LspServer("jdtls", emptyList(), mapOf("java" to "java"), "jdtls (Eclipse JDT Language Server)"),
    LspServer("typescript-language-server", listOf("--stdio"),
        mapOf("ts" to "typescript", "tsx" to "typescriptreact", "js" to "javascript", "jsx" to "javascriptreact", "mjs" to "javascript", "cjs" to "javascript"),
        "typescript-language-server (npm i -g typescript-language-server typescript)"),
    LspServer("pyright-langserver", listOf("--stdio"), mapOf("py" to "python"), "pyright (it brings pyright-langserver)"),
    LspServer("gopls", emptyList(), mapOf("go" to "go"), "gopls"),
    LspServer("rust-analyzer", emptyList(), mapOf("rs" to "rust"), "rust-analyzer"),
)

private const val DIAGNOSTICS_WAIT_MS = 10_000L

@Serializable private data class LspArgs(val action: String, val path: String, val line: Int? = null, val column: Int? = null)

/**
 * `lsp`: diagnostics, go-to-definition, references and hover from the language server the user already has installed
 * (see [LSP_SERVERS]). One server per program, started on first use and kept until [close]. [find] locates a program
 * (PATH by default); [connect] starts it (tests pass a fake). Servers start through [sandbox] like a bash command.
 */
class LspTool(
    private val root: Path,
    private val sandbox: BashSandbox?,
    private val find: (String) -> Path? = { findOnPath(it) },
    private val connect: (LspServer, List<String>) -> LspClient = { _, cmd -> launch(root, sandbox, cmd) },
) : Tool, AutoCloseable {
    override val name = "lsp"
    override val description = "Ask the project's language server (when installed: kotlin-language-server, jdtls, " +
        "typescript-language-server, pyright, gopls, rust-analyzer) about code: diagnostics (compile errors and warnings in a file), " +
        "definition (where the symbol at line:column is defined), references (where it is used), hover (its type and docs). " +
        "Line and column are 1-based, as read_file and grep show them."
    override val parametersJson = """
        {"type":"object","properties":{"action":{"type":"string","enum":["diagnostics","definition","references","hover"]},"path":{"type":"string","description":"File, relative to the working directory"},"line":{"type":"integer","description":"1-based line of the symbol (not for diagnostics)"},"column":{"type":"integer","description":"1-based column of the symbol (not for diagnostics)"}},"required":["action","path"]}
    """.trimIndent()
    override val deferred = true
    // a language server reads the project and some run its build scripts: a program, never a plain read
    override fun riskLevel(argumentsJson: String) = RiskLevel.CAUTION
    override fun effects(argumentsJson: String) = setOf(EffectKind.PROCESS)
    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        runCatching { json.decodeFromString<LspArgs>(argumentsJson) }.getOrNull()
            ?.let { pathSubject(root, root.resolve(it.path).normalize()) }?.let { listOf(it) }

    private class Running(val client: LspClient) { val versions = HashMap<String, Pair<Int, String>>() }
    private val running = HashMap<String, Running>()
    private val json = Json { ignoreUnknownKeys = true }
    private val shutdownHook = Thread(::close, "sophi-lsp-cleanup").also { Runtime.getRuntime().addShutdownHook(it) }

    override suspend fun execute(argumentsJson: String): String = withContext(Dispatchers.IO) {
        val args = json.decodeFromString<LspArgs>(argumentsJson)
        val file = root.resolve(args.path).normalize()
        if (!file.startsWith(root)) return@withContext "Error: ${args.path} is outside the working directory"
        if (!file.isRegularFile()) return@withContext "Error: no such file ${args.path}"
        val ext = file.extension.lowercase()
        val server = LSP_SERVERS.firstOrNull { ext in it.languageIds }
            ?: return@withContext "Error: SoPhi knows no language server for .$ext files (it knows ${LSP_SERVERS.flatMap { it.languageIds.keys }.joinToString { ".$it" }})."
        val program = find(server.program) ?: return@withContext "Error: no language server for .$ext files is installed on this computer. " +
            "Install ${server.install} and make sure it is on PATH."
        if (args.action != "diagnostics" && (args.line == null || args.column == null))
            return@withContext "Error: ${args.action} needs the line and column of the symbol (1-based)."
        if (sandbox?.mode == SandboxMode.DOCKER) return@withContext "Error: language servers don't run in the Docker sandbox: " +
            "${server.program} is on this computer, not in the container. Switch /settings sandbox to seatbelt or off."
        try {
            val lsp = synchronized(running) {
                running[server.program]?.takeIf { it.client.alive } ?: Running(
                    // a server that fails to start up is stopped here: nothing else holds it
                    connect(server, listOf(program.toString()) + server.args).let { c ->
                        try { c.initialize(root); c } catch (e: Exception) { runCatching { c.close() }; throw e }
                    }
                ).also { running[server.program] = it }
            }
            synchronized(lsp) { ask(lsp, server, args, file, ext) }
        } catch (e: Exception) {
            "Error: ${server.program} failed: ${e.message ?: e::class.simpleName}"
        }
    }

    private fun ask(lsp: Running, server: LspServer, args: LspArgs, file: Path, ext: String): String {
        val uri = file.toUri().toString()
        val since = lsp.client.publishCount(uri)
        val text = file.readText()
        val doc = buildJsonObject { put("uri", uri) }
        val known = lsp.versions[uri]
        val changed = known == null || known.second != text
        when {
            known == null -> lsp.client.notify("textDocument/didOpen", buildJsonObject {
                putJsonObject("textDocument") { put("uri", uri); put("languageId", server.languageIds.getValue(ext)); put("version", 1); put("text", text) }
            }).also { lsp.versions[uri] = 1 to text }
            changed -> lsp.client.notify("textDocument/didChange", buildJsonObject {
                putJsonObject("textDocument") { put("uri", uri); put("version", known.first + 1) }
                put("contentChanges", JsonArray(listOf(buildJsonObject { put("text", text) })))
            }).also { lsp.versions[uri] = known.first + 1 to text }
        }
        if (args.action == "diagnostics") {
            // a file just opened or changed waits for fresh diagnostics; an unchanged one has its last set already
            val diags = lsp.client.awaitDiagnostics(uri, if (changed || since == 0) since else since - 1, DIAGNOSTICS_WAIT_MS)
                ?: return "${server.program} reported nothing for ${args.path} within ${DIAGNOSTICS_WAIT_MS / 1000}s (it may still be indexing; try again)."
            if (diags.isEmpty()) return "No problems reported in ${args.path}."
            return diags.joinToString("\n") { d ->
                val o = d.jsonObject
                val start = o["range"]!!.jsonObject["start"]!!.jsonObject
                val severity = when (o["severity"]?.jsonPrimitive?.content) { "1" -> "error"; "2" -> "warning"; "3" -> "info"; "4" -> "hint"; else -> "problem" }
                val source = o["source"]?.jsonPrimitive?.content?.let { " ($it)" } ?: ""
                "${args.path}:${start["line"]!!.jsonPrimitive.int + 1}:${start["character"]!!.jsonPrimitive.int + 1} $severity: ${o["message"]!!.jsonPrimitive.content}$source"
            }
        }
        val params = buildJsonObject {
            put("textDocument", doc)
            putJsonObject("position") { put("line", args.line!! - 1); put("character", args.column!! - 1) }
            if (args.action == "references") putJsonObject("context") { put("includeDeclaration", true) }
        }
        return when (args.action) {
            "definition" -> locations(lsp.client.request("textDocument/definition", params)).ifEmpty { "No definition found." }
            "references" -> locations(lsp.client.request("textDocument/references", params)).ifEmpty { "No references found." }
            "hover" -> hoverText(lsp.client.request("textDocument/hover", params)).ifBlank { "Nothing to show there." }
            else -> "Error: unknown action ${args.action}; use diagnostics, definition, references or hover"
        }
    }

    /** Location | Location[] | LocationLink[] as `path:line:col  source line`, one per line. */
    private fun locations(result: JsonElement): String {
        val items = when (result) { is JsonArray -> result; is JsonObject -> listOf(result); else -> emptyList() }
        return items.joinToString("\n") { item ->
            val o = item.jsonObject
            val uri = (o["uri"] ?: o["targetUri"])!!.jsonPrimitive.content
            val start = (o["range"] ?: o["targetSelectionRange"])!!.jsonObject["start"]!!.jsonObject
            val line = start["line"]!!.jsonPrimitive.int
            val path = runCatching { Path.of(URI(uri)) }.getOrNull()
            val shown = path?.let { if (it.startsWith(root)) root.relativize(it).toString().replace('\\', '/') else it.toString() } ?: uri
            val source = path?.let { p -> runCatching { p.toFile().useLines { it.drop(line).firstOrNull()?.trim() } }.getOrNull() }
            "$shown:${line + 1}:${start["character"]!!.jsonPrimitive.int + 1}" + (source?.let { "  $it" } ?: "")
        }
    }

    private fun hoverText(result: JsonElement): String {
        fun flat(c: JsonElement?): String = when (c) {
            is JsonPrimitive -> c.content
            is JsonArray -> c.joinToString("\n\n") { flat(it) }
            is JsonObject -> c["value"]?.let { v -> c["language"]?.let { "```${it.jsonPrimitive.content}\n${v.jsonPrimitive.content}\n```" } ?: v.jsonPrimitive.content } ?: ""
            else -> ""
        }
        return if (result is JsonObject) flat(result["contents"]).trim() else ""
    }

    override fun close() {
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        val all = synchronized(running) { running.values.toList().also { running.clear() } }
        all.forEach { runCatching { it.client.close() } }
    }

    private companion object {
        fun launch(root: Path, sandbox: BashSandbox?, command: List<String>): LspClient {
            val lease = sandbox?.lease(command)
            val process = ProcessBuilder(lease?.command ?: command).directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.onExit().thenRun { lease?.release() }
            return LspClient(process.inputStream, process.outputStream) {
                if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.descendants().forEach { it.destroyForcibly() }
                    process.destroyForcibly()
                }
            }
        }
    }
}
