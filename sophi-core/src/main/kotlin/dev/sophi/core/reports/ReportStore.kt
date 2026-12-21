package dev.sophi.core.reports

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

@Serializable
data class ReportSource(val n: Int, val ref: String, val title: String? = null)

data class Report(
    val id: String,
    val title: String,
    val kind: String,
    val createdAtMs: Long,
    val sessionId: String?,
    val model: String?,
    val taskId: String?,
    val verified: Boolean,
    val sources: List<ReportSource>,
    val body: String,
    val path: Path,
)

fun defaultReportsDir(): Path = Path.of(System.getProperty("user.home"), ".sophi", "reports")

/** The body cut at its first `## Sources` line, and everything after it (the store renders that section itself from the structured sources). */
fun withoutSourcesSection(body: String): String {
    val lines = body.lines()
    val at = lines.indexOfFirst { it.trim() == "## Sources" }
    return (if (at < 0) body else lines.take(at).joinToString("\n")).trim()
}

private fun q(s: String) = Json.encodeToString(String.serializer(), s)
private fun unq(s: String) = Json.decodeFromString(String.serializer(), s.trim())

/** One markdown file per report, `<dir>/<yyyy-MM-dd>-<slug>.md`, with a hand-written front matter (no YAML library). */
class ReportStore(val dir: Path, private val zone: ZoneId = ZoneId.systemDefault()) {

    fun save(
        title: String, kind: String, body: String, sources: List<ReportSource>, sessionId: String?, model: String?,
        taskId: String? = null, verified: Boolean = true, nowMs: Long = System.currentTimeMillis(),
    ): Report {
        require(kind.matches(Regex("[a-z]+"))) { "report kind must be lowercase letters only, got: $kind" }
        val clean = withoutSourcesSection(body)
        val text = buildString {
            appendLine("---")
            appendLine("title: ${q(title)}")
            appendLine("kind: $kind")
            appendLine("created: ${DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(nowMs).atZone(zone))}")
            sessionId?.let { appendLine("session: ${q(it)}") }
            model?.let { appendLine("model: ${q(it)}") }
            taskId?.let { appendLine("task: ${q(it)}") }
            appendLine("verified: $verified")
            if (sources.isEmpty()) appendLine("sources: []") else {
                appendLine("sources:")
                for (s in sources) {
                    appendLine("  - n: ${s.n}")
                    appendLine("    ref: ${q(s.ref)}")
                    s.title?.let { appendLine("    title: ${q(it)}") }
                }
            }
            appendLine("---")
            append(clean)
            if (sources.isNotEmpty()) {
                append("\n\n## Sources\n")
                for (s in sources) appendLine("${s.n}. ${render(s)}")
            } else append("\n")
        }
        Files.createDirectories(dir)
        val base = "${Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()}-${slug(title)}"
        var i = 1
        while (true) {
            val id = if (i == 1) base else "$base-$i"
            val path = dir.resolve("$id.md")
            try {
                Files.createFile(path) // atomic: parallel saves never share a name
            } catch (_: FileAlreadyExistsException) {
                i++
                continue
            }
            // Content goes in via a dot-prefixed temp file and an atomic move, so a reader never sees a half-written report.
            val tmp = Files.createTempFile(dir, ".$id", ".tmp")
            try {
                Files.writeString(tmp, text)
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                Files.deleteIfExists(tmp)
                Files.deleteIfExists(path)
                throw e
            }
            return Report(id, title, kind, nowMs, sessionId, model, taskId, verified, sources, clean, path)
        }
    }

    fun get(id: String): Report? {
        // An id is a file name, never a path.
        if (id.isBlank() || '/' in id || '\\' in id || id.startsWith(".")) return null
        val file = dir.resolve("$id.md")
        if (!file.exists()) return null
        return runCatching { parse(id, file) }.getOrNull()
    }

    fun list(): List<Report> {
        if (!dir.exists()) return emptyList()
        return dir.listDirectoryEntries("*.md")
            .mapNotNull { f -> runCatching { parse(f.name.removeSuffix(".md"), f) }.getOrNull() }
            .sortedWith(compareByDescending<Report> { it.createdAtMs }.thenByDescending { it.id })
    }

    fun search(query: String, limit: Int): List<Report> {
        val terms = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct()
        if (terms.isEmpty()) return emptyList()
        return list().filter { r ->
            val hay = (r.title + " " + r.body + " " + r.sources.joinToString(" ") { it.ref }).lowercase()
            terms.all { it in hay }
        }.take(limit)
    }

    private fun slug(title: String): String =
        title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(60).trim('-').ifEmpty { "report" }

    private fun render(s: ReportSource): String = when {
        s.ref.startsWith("memory:") -> "From memory: ${s.ref.removePrefix("memory:")}"
        s.ref.startsWith("session:") -> "Session ${s.ref.removePrefix("session:")}" + (s.title?.let { ": $it" } ?: "")
        s.title != null -> "${s.title} — ${s.ref}"
        else -> s.ref
    }

    private fun parse(id: String, path: Path): Report {
        val text = Files.readString(path).replace("\r\n", "\n")
        require(text.startsWith("---\n"))
        val end = text.indexOf("\n---\n", 3).also { require(it > 0) }
        val head = text.substring(4, end + 1).lines()
        val fields = mutableMapOf<String, String>()
        val sources = mutableListOf<ReportSource>()
        var n = 0
        var ref: String? = null
        var title: String? = null
        fun flush() { ref?.let { sources += ReportSource(n, it, title) }; ref = null; title = null }
        for (line in head) {
            when {
                line.startsWith("  - n: ") -> { flush(); n = line.removePrefix("  - n: ").trim().toInt() }
                line.startsWith("    ref: ") -> ref = unq(line.removePrefix("    ref: "))
                line.startsWith("    title: ") -> title = unq(line.removePrefix("    title: "))
                !line.startsWith(" ") && ": " in line -> fields[line.substringBefore(": ")] = line.substringAfter(": ")
            }
        }
        flush()
        return Report(
            id = id,
            title = unq(fields.getValue("title")),
            kind = fields.getValue("kind").trim(),
            createdAtMs = OffsetDateTime.parse(fields.getValue("created").trim()).toInstant().toEpochMilli(),
            sessionId = fields["session"]?.let(::unq),
            model = fields["model"]?.let(::unq),
            taskId = fields["task"]?.let(::unq),
            verified = fields.getValue("verified").trim().toBooleanStrict(),
            sources = sources,
            body = withoutSourcesSection(text.substring(end + 5)),
            path = path,
        )
    }
}
