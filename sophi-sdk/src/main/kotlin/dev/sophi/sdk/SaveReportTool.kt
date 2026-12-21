package dev.sophi.sdk

import dev.sophi.core.reports.ReportRun
import dev.sophi.core.reports.ReportSource
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.reports.TurnEvidence
import dev.sophi.core.reports.checkCitations
import dev.sophi.core.reports.withoutSourcesSection
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.Tool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path

/** Saves a finished answer as a report, but only when every cited source was read in this turn (see [checkCitations]). */
internal class SaveReportTool(
    private val store: ReportStore,
    private val model: String?,
    private val home: Path = Path.of(System.getProperty("user.home")),
) : Tool {
    override val name = "save_report"
    override val description = "Save a finished research answer as a report the user can open later. " +
        "Cite sources as [1], [2] in the body; list each in sources. Only cite what you read in this session."
    override val parametersJson = """{"type":"object","properties":{"title":{"type":"string"},"body":{"type":"string","description":"markdown; cite as [1], [2]"},"sources":{"type":"array","items":{"type":"object","properties":{"n":{"type":"integer"},"ref":{"type":"string","description":"URL, file path, session:<id> or memory:<text>"},"title":{"type":"string"}},"required":["n","ref"]}}},"required":["title","body","sources"]}"""

    private val shape = """Error: arguments must be {"title": "...", "body": "...", "sources": [{"n": 1, "ref": "https://..."}]}"""

    override suspend fun execute(argumentsJson: String): String {
        val parsed = runCatching {
            val o = Json.parseToJsonElement(argumentsJson).jsonObject
            Triple(o.getValue("title").jsonPrimitive.content, o.getValue("body").jsonPrimitive.content, sources(o.getValue("sources")))
        }.getOrNull() ?: return shape
        val (title, rawBody, sources) = parsed
        if (title.isBlank()) return "Error: title is empty: give the report a short title"
        val body = withoutSourcesSection(rawBody)
        if (body.isBlank()) return "Error: body is empty: write the answer in markdown, citing sources as [1], [2]"

        val ctx = currentCoroutineContext()
        val problems = checkCitations(body, sources, ctx[TurnEvidence]?.entries?.invoke().orEmpty())
        if (problems.isNotEmpty()) return "Error: not saved. Fix and call save_report again:\n" + problems.joinToString("\n") { "- $it" }

        val run = ctx[ReportRun]
        val r = store.save(
            title, if (run != null) "schedule" else "research", body, sources, ctx[SessionIdContext]?.sessionId, model,
            taskId = run?.taskId, verified = sources.none { it.ref.startsWith("memory:") },
        )
        val shown = if (r.path.startsWith(home)) "~/" + home.relativize(r.path) else r.path.toString()
        return "Saved report ${r.id} (${sources.size} source${if (sources.size == 1) "" else "s"}): $shown"
    }

    /** An array of objects, an array of bare strings (numbered 1, 2, ...), or either of those as a JSON-encoded string. */
    private fun sources(e: JsonElement): List<ReportSource> {
        val arr = if (e is JsonPrimitive && e.isString) Json.parseToJsonElement(e.content) else e
        return (arr as JsonArray).mapIndexed { i, it ->
            if (it is JsonObject) ReportSource(it.getValue("n").jsonPrimitive.int, it.getValue("ref").jsonPrimitive.content, it["title"]?.jsonPrimitive?.contentOrNull)
            else ReportSource(i + 1, it.jsonPrimitive.content)
        }
    }
}
