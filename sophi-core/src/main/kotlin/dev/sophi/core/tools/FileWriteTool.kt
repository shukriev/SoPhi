package dev.sophi.core.tools

import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.permissions.pathSubject
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import kotlin.io.path.createDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText

private const val MAX_CONTENT_BYTES = 1_000_000L

@Serializable
private data class FileWriteArgs(val path: String, val content: String, val append: Boolean = false)

class FileWriteTool(private val root: Path = Paths.get("").toAbsolutePath()) : Tool {

    override val name = "write_file"
    override val description = "Write UTF-8 text content to a file within the working directory, creating it (and parent directories) if needed. Replaces the whole file unless append is true."
    override fun riskLevel(argumentsJson: String): RiskLevel = RiskLevel.DESTRUCTIVE
    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)
    override fun ruleVerdict(argumentsJson: String): RuleVerdict {
        // Unparseable: execute() decodes the same type and throws before doing anything, so don't prompt —
        // let it fail with the parse error the model can act on. (riskLevel still fails closed; ADR-027.)
        val args = runCatching { json.decodeFromString<FileWriteArgs>(argumentsJson) }.getOrNull()
            ?: return RuleVerdict.LOW_RISK
        return classifyPathRisk(root, args.path)
    }
    override val parametersJson = """
        {"type":"object","properties":{"path":{"type":"string","description":"Path to the file, relative to the working directory"},"content":{"type":"string","description":"UTF-8 text content to write"},"append":{"type":"boolean","description":"Add content to the end instead of replacing the file"}},"required":["path","content"]}
    """.trimIndent()

    private val json = Json { ignoreUnknownKeys = true }

    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        runCatching { json.decodeFromString<FileWriteArgs>(argumentsJson) }.getOrNull()
            ?.let { pathSubject(root, root.resolve(it.path).normalize()) }?.let { listOf(it) }
    override suspend fun execute(argumentsJson: String): String {
        val args = json.decodeFromString<FileWriteArgs>(argumentsJson)
        val resolved = root.resolve(args.path).normalize()

        require(resolved.startsWith(root)) { "Path escapes working directory: ${args.path}" }

        val contentBytes = args.content.toByteArray(Charsets.UTF_8)
        require(contentBytes.size <= MAX_CONTENT_BYTES) {
            "Content too large (max $MAX_CONTENT_BYTES bytes): ${args.path}"
        }

        require(!resolved.isDirectory()) { "Path is a directory: ${args.path}" }

        resolved.parent?.createDirectories()
        val replaced = if (!args.append && resolved.exists()) Files.size(resolved) else null
        if (args.append) Files.writeString(resolved, args.content, StandardOpenOption.CREATE, StandardOpenOption.APPEND) else resolved.writeText(args.content)

        val result = when {
            args.append -> "Appended ${contentBytes.size} bytes to ${args.path}"
            replaced != null -> "Wrote ${contentBytes.size} bytes to ${args.path} (replaced $replaced bytes)"
            else -> "Wrote ${contentBytes.size} bytes to ${args.path}"
        }
        return withTestHint(result, args.path)
    }
}
