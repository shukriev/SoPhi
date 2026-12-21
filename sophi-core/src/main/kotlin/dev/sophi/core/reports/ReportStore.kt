package dev.sophi.core.reports

import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.tools.isToolError
import dev.sophi.core.tools.resolveUserPath
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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

    /**
     * Reports created at or after [ms], newest first. Files last written before [ms] (less 2s, for coarse file-system
     * timestamps) are skipped unparsed, so asking for one run's reports stays cheap as the folder grows.
     */
    fun since(ms: Long): List<Report> {
        if (!Files.isDirectory(dir)) return emptyList()
        return dir.listDirectoryEntries("*.md")
            .filter { runCatching { Files.getLastModifiedTime(it).toMillis() >= ms - 2_000 }.getOrDefault(false) }
            .mapNotNull { f -> runCatching { parse(f.name.removeSuffix(".md"), f) }.getOrNull() }
            .filter { it.createdAtMs >= ms }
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

/** The tool results and calls of the current turn so far, for `save_report`'s citation check (installed per turn by AgentLoop). */
class TurnEvidence(val entries: () -> List<SessionEntry>) : AbstractCoroutineContextElement(TurnEvidence) {
    companion object Key : CoroutineContext.Key<TurnEvidence>
}

/** Marks a scheduled run that must save a report; [taskId] is the task. */
class ReportRun(val taskId: String) : AbstractCoroutineContextElement(ReportRun) {
    companion object Key : CoroutineContext.Key<ReportRun>
}

@Serializable
private class CallRecord(val id: String, val name: String, val argumentsJson: String)

private val CITE = Regex("""\[(\d+(?:\s*,\s*\d+)*)]""")
private val URL = Regex("""https?://[^\s"'<>)\]]+""")
private val FENCE_OPEN = Regex("""^<tool_data source="[^"]*">\n""")
private val PAGE_MARK = Regex("""^\[r\d+ page \d+/\d+]\n""")
private val HTTP_ERROR = Regex("""^HTTP [45]\d\d """)
private val lenient = Json { ignoreUnknownKeys = true }

private fun normUrl(u: String) = u.trimEnd('.', ',', ';', ':').substringBefore('#').removeSuffix("/")

/** A result that shows the model real content: not an error, a hold, a stop, or an HTTP 4xx/5xx page (fetch_url and web_inspect return those as plain text). */
private fun goodResult(name: String, content: String): Boolean {
    var t = PAGE_MARK.replaceFirst(content, "")
    if (FENCE_OPEN.containsMatchIn(t)) t = FENCE_OPEN.replaceFirst(t, "").removeSuffix("\n</tool_data>")
    t = PAGE_MARK.replaceFirst(t, "")
    if (isToolError(t) || t.startsWith("[Held:") || t.startsWith("Stopped by")) return false
    return !(name in setOf("fetch_url", "web_inspect") && HTTP_ERROR.containsMatchIn(t.lineSequence().first()))
}

private fun arg(argsJson: String, key: String): String? =
    runCatching { lenient.parseToJsonElement(argsJson).jsonObject[key]?.jsonPrimitive?.content }.getOrNull()

/**
 * What is wrong with the citations of [body]: a `[n]` with no source, a source never cited, and a source this session never
 * read, fetched or searched ([evidence] is the turn's entries). Empty means the report may be saved.
 * Problems come in this order: a source number used twice, `[n]` with no source, a source never cited (once per number), then one per source this session never read.
 */
fun checkCitations(body: String, sources: List<ReportSource>, evidence: List<SessionEntry>): List<String> {
    val tokens = CITE.findAll(withoutSourcesSection(body)).flatMap { m -> m.groupValues[1].split(',').map { it.trim() } }.toSet()
    val cited = tokens.mapNotNull { it.toIntOrNull() }.toSet()
    val have = sources.map { it.n }.toSet()
    val problems = mutableListOf<String>()
    sources.groupBy { it.n }.filterValues { it.size > 1 }.keys.forEach { problems += "source number $it is used twice: give each source its own number" }
    // a number too big for an Int cannot be a source number: it is a citation with no source, shown as written
    tokens.filter { it.toIntOrNull() == null }.forEach { problems += "[$it] has no source" }
    cited.filter { it !in have }.sorted().forEach { problems += "[$it] has no source" }
    sources.filter { it.n !in cited }.distinctBy { it.n }.forEach { problems += "source ${it.n} is never cited in the body: cite it as [${it.n}], or remove it" }

    val results = evidence.filter { it.role == EntryRole.TOOL_RESULT }.associateBy { it.metadata["toolCallId"] }
    // good (name, argumentsJson, result text) triples: a call with no result yet, or a bad one, is not evidence
    val good = evidence.filter { it.role == EntryRole.ASSISTANT }.flatMap { e ->
        e.metadata["toolCalls"]?.let { runCatching { lenient.decodeFromString<List<CallRecord>>(it) }.getOrNull() }.orEmpty()
    }.mapNotNull { c -> results[c.id]?.takeIf { goodResult(c.name, it.content) }?.let { Triple(c.name, c.argumentsJson, it.content) } }

    val urls = good.flatMap { (name, args, text) ->
        URL.findAll(text).map { it.value }.toList() + listOfNotNull(arg(args, "url").takeIf { name == "fetch_url" || name == "web_inspect" })
    }.map(::normUrl).toSet()
    val home = Path.of(System.getProperty("user.home"))
    fun abs(raw: String) = resolveUserPath(Path.of(""), home, raw)
    val reads = good.filter { it.first == "read_file" }.mapNotNull { arg(it.second, "path") }.map(::abs)
    val listings = good.filter { it.first == "grep" || it.first == "glob" }.map { it.third }
    val sessions = good.filter { it.first == "session_search" }.joinToString("\n") { it.third }

    fun token(t: String, before: String, after: String) = Regex("(?<!$before)${Regex.escape(t)}(?!$after)")
    for (s in sources) {
        val ref = s.ref.trim()
        when {
            ref.removePrefix("session:").removePrefix("memory:").isBlank() ->
                problems += "source ${s.n} has no ref: give a URL, a file path, session:<id> or memory:<text>"
            ref.startsWith("memory:") -> Unit
            ref.startsWith("session:") -> ref.removePrefix("session:").trim().let { id ->
                if (!token(id, "[\\p{L}\\p{N}_-]", "[\\p{L}\\p{N}_-]").containsMatchIn(sessions)) problems += "session $id was not found by session_search in this session: search for it, or remove it"
            }
            ref.startsWith("http://") || ref.startsWith("https://") ->
                if (normUrl(ref) !in urls) problems += "$ref was never fetched in this session: fetch it with fetch_url, or remove it"
            else -> {
                val p = abs(ref)
                // ponytail: suffix match, a same-named file elsewhere also passes; compare against the read call's resolved absolute path if that matters
                if (reads.none { it.endsWith(p) || p.endsWith(it) } && listings.none { token(ref, "[^\\s/]", "[^:\\s]").containsMatchIn(it) }) {
                    problems += "$ref was never read in this session: read it with read_file, or remove it"
                }
            }
        }
    }
    return problems
}

const val RESEARCH_INSTRUCTIONS = """Research the question below and save the answer as a report.
1. If it is about the user's own work, look first: session_search for past decisions, then grep and read_file in the project.
2. Otherwise web_search, then fetch_url the 2 most useful results.
3. Read at least 2 sources. Use only what you read in this session.
4. Write the answer in markdown. After each claim put its source number: [1], [2].
5. Call save_report once with title, body and sources: [{"n": 1, "ref": "<url or path>", "title": "<short name>"}].
6. If save_report says "not saved", fix exactly what it lists and call it again.
7. Then reply with the report title and a 3-line answer."""

/** `/research <question>` as the turn text that makes a small model research, cite and save; null for any other line. */
fun researchPrompt(line: String): String? {
    val t = line.trim()
    if (t != "/research" && !t.startsWith("/research ")) return null
    val q = t.removePrefix("/research").trim()
    return if (q.isEmpty()) null else "$RESEARCH_INSTRUCTIONS\n\nQuestion: $q"
}
