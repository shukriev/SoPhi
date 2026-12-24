package dev.sophi.core.tools

import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.permissions.pathSubject
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

private const val MAX_FILE_BYTES = 1_000_000L

@Serializable
private data class FileReadArgs(val path: String)

/**
 * [readRoots] are extra folders it may read (the reports dir), and what it reads there comes back fenced as data; one
 * that is `/`, [home] or above it is ignored. `~/` means [home]. Anything else outside [root] is refused.
 */
class FileReadTool(
    private val root: Path = Paths.get("").toAbsolutePath(),
    readRoots: List<Path> = emptyList(),
    private val home: Path = Paths.get(System.getProperty("user.home")),
) : Tool {
    private val readRoots = readRoots.map { it.toAbsolutePath().normalize() }
        .filterNot { home.toAbsolutePath().normalize().startsWith(it) }

    override val name = "read_file"
    override val description = "Read the contents of a UTF-8 text file within the working directory"
    override val parametersJson = """
        {"type":"object","properties":{"path":{"type":"string","description":"Path to the file, relative to the working directory"}},"required":["path"]}
    """.trimIndent()

    private val json = Json { ignoreUnknownKeys = true }

    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        runCatching { json.decodeFromString<FileReadArgs>(argumentsJson) }.getOrNull()
            ?.let { pathSubject(root, resolveUserPath(root, home, it.path)) }?.let { listOf(it) }
    override suspend fun execute(argumentsJson: String): String {
        val args = json.decodeFromString<FileReadArgs>(argumentsJson)
        val resolved = resolveUserPath(root, home, args.path).toAbsolutePath().normalize()

        val inReadRoot = readRoots.any { resolved.startsWith(it) }
        require(inReadRoot || resolved.startsWith(root.toAbsolutePath().normalize())) { "Path escapes working directory: ${args.path}" }

        if (!resolved.isRegularFile()) {
            throw FileNotFoundException("File not found: ${args.path}" + nearestListing(resolved, inReadRoot))
        }

        require(resolved.fileSize() <= MAX_FILE_BYTES) {
            "File too large (max $MAX_FILE_BYTES bytes): ${args.path}"
        }

        // a report was written by a model from pages it fetched: outside text, fenced like a fetched page, also when the
        // workspace holds the read root (sophi started in ~)
        return if (inReadRoot) fenceAsData("read_file", resolved.readText()) else resolved.readText()
    }

    /** ". docs/ holds: a/, b.md" for the closest existing folder above [missing], inside the root it was allowed in. */
    private fun nearestListing(missing: Path, inReadRoot: Boolean): String {
        val base = if (inReadRoot) readRoots.first { missing.startsWith(it) } else root.toAbsolutePath().normalize()
        val dir = generateSequence(missing.parent) { it.parent }.takeWhile { it.startsWith(base) }.firstOrNull { Files.isDirectory(it) } ?: return ""
        val names = Files.list(dir).use { s -> s.filter { !it.fileName.toString().startsWith(".") }
            .map { it.fileName.toString() + if (Files.isDirectory(it)) "/" else "" }.sorted().toList() }
        if (names.isEmpty()) return ""
        val where = if (inReadRoot) "$dir/" else base.relativize(dir).toString().let { if (it.isEmpty()) "The working directory" else "$it/" }
        // ponytail: first 30 names; a huge folder says so rather than listing everything
        return ". $where holds: " + names.take(30).joinToString(", ") + if (names.size > 30) ", … (${names.size} in all)" else ""
    }
}
