package dev.sophi.core.tools

import dev.sophi.core.audit.ActorContext
import dev.sophi.core.audit.LOCAL_ACTOR
import dev.sophi.core.credentials.SecretMask
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.session.ReportHit
import dev.sophi.core.session.SessionHit
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.session.SessionManager
import dev.sophi.core.session.searchReports
import dev.sophi.core.session.searchSessions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import kotlin.math.min

@Serializable
private data class SessionSearchArgs(val query: String = "", val limit: Int = 8)

private val searchJson = Json { ignoreUnknownKeys = true }

/** One line per hit, then its snippet: what the tool returns and `/search` prints. */
fun formatSessionHits(hits: List<SessionHit>): String = hits.joinToString("\n") { h ->
    val date = Instant.ofEpochMilli(h.timestamp).atZone(ZoneId.systemDefault()).toLocalDate()
    "$date  ${h.sessionId}  ${h.title ?: "(untitled)"}  (${h.matches} match${if (h.matches == 1) "" else "es"})\n  ${h.snippet}"
}

/** Two lines per report: date, id, title, source count; then the snippet and where to read it (home shown as `~`). */
fun formatReportHits(hits: List<ReportHit>, home: Path = Path.of(System.getProperty("user.home"))): String = hits.joinToString("\n") { h ->
    val r = h.report
    val date = Instant.ofEpochMilli(r.createdAtMs).atZone(ZoneId.systemDefault()).toLocalDate()
    val path = r.path.toAbsolutePath().normalize().let { if (it.startsWith(home)) "~/" + home.relativize(it) else it.toString() }
    "$date  report ${r.id}  ${r.title}  (${r.sources.size} source${if (r.sources.size == 1) "" else "s"})${if (r.verified) "" else " unverified"}\n  ${h.snippet}  read it: read_file $path"
}

/** Full-text search over past sessions (not the one running), newest first. Results are redacted (see [searchSessions]). */
class SessionSearchTool(private val sessions: SessionManager, private val mask: SecretMask? = null, private val reports: ReportStore? = null) : Tool {
    override val name = "session_search"
    override val description = "Search past chat sessions${if (reports != null) " and saved reports" else ""} for what was said or done, e.g. an earlier decision. " +
        "Every word of the query must appear in one message (any case). Returns the newest matching sessions${if (reports != null) " and reports" else ""} with id, title, date and a snippet. " +
        "Notes or conventions the user wrote down for you are skills: check the `skill` tool first."
    override val parametersJson = """
        {"type":"object","properties":{"query":{"type":"string","description":"words that must all appear"},"limit":{"type":"integer","description":"most ${if (reports != null) "hits (sessions and reports)" else "sessions"} to return, 1-20 (default 8)"}},"required":["query"]}
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): String {
        // Sessions don't record whose they are, so only the local user may search them.
        val actor = currentCoroutineContext()[ActorContext]?.actorId
        if (actor != null && actor != LOCAL_ACTOR) return "Error: session search is only available to the local user"
        val args = runCatching { searchJson.decodeFromString<SessionSearchArgs>(argumentsJson) }
            .getOrElse { return "Error: arguments must be {\"query\": \"words\", \"limit\": 8}" }
        if (args.query.isBlank()) return "Error: query is empty"
        val skip = currentCoroutineContext()[SessionIdContext]?.sessionId
        val limit = args.limit.coerceIn(1, 20)
        val reportHits = reports?.let { searchReports(it, args.query, limit, mask) }.orEmpty()
        // Reports are guaranteed up to two slots; they take whatever the sessions leave over.
        val hits = searchSessions(sessions, args.query, limit - min(2, reportHits.size), skip, mask)
        val shownReports = reportHits.take(limit - hits.size)
        if (hits.isEmpty() && shownReports.isEmpty()) return "No past sessions mention: ${args.query.trim()}. Notes the user wrote down for you may be a skill (`skill` tool)."
        return listOfNotNull(
            formatSessionHits(hits).ifEmpty { null },
            if (shownReports.isEmpty()) null else fenceAsData("reports", formatReportHits(shownReports)),
        ).joinToString("\n")
    }
}
