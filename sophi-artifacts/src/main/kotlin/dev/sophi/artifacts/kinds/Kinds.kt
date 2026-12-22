package dev.sophi.artifacts.kinds

import dev.sophi.artifacts.Kind
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

sealed interface Checked {
    /** [canonical]: compact JSON with defaults filled in, or the HTML of a page. */
    data class Ok(val canonical: String) : Checked
    data class Invalid(val problems: List<String>) : Checked
}

const val MAX_PAGE_BYTES = 512 * 1024
private const val MAX_PROBLEMS = 10

object Kinds {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /**
     * [raw] is an object, or a string holding JSON (diagram, deck, sheet, chart, flow) or HTML (page). [find] gives another
     * artifact's kind and latest source, for a chart's sheet and a deck's charts. [toolNames]: the tools there are, given
     * only for what the model writes, so a flow's tool step must name one; a person editing a flow is not held to it.
     */
    fun check(
        kind: Kind,
        raw: JsonElement,
        find: (String) -> Pair<Kind, String>? = { null },
        byModel: Boolean = false,
        toolNames: (() -> Collection<String>)? = null,
        isDiagram: (String) -> Boolean,
    ): Checked = when (kind) {
        Kind.PAGE -> page(raw)
        Kind.DIAGRAM -> structured(raw, Diagram.serializer(), "diagram") { raw ->
            val d = raw.lenient()
            d.problems() to { json.encodeToString(Diagram.serializer(), d.withDefaults()) }
        }
        Kind.DECK -> structured(raw, Deck.serializer(), "deck") { d ->
            d.problems(isDiagram) { find(it)?.first == Kind.CHART } to { json.encodeToString(Deck.serializer(), d.withDefaults()) }
        }
        Kind.SHEET -> structured(raw, Sheet.serializer(), "sheet", ::cellsAsText) { s ->
            val canonical = json.encodeToString(Sheet.serializer(), s.withDefaults())
            val bytes = canonical.toByteArray().size
            val size = if (bytes > MAX_SHEET_BYTES) listOf("a sheet is at most 100 KB of source (this one is ${bytes / 1024} KB); drop rows or split it") else emptyList()
            (s.problems() + (if (byModel) s.typedTotals() else emptyList()) + size) to { canonical }
        }
        Kind.CHART -> structured(raw, Chart.serializer(), "chart") { c ->
            c.problems { id -> find(id)?.takeIf { it.first == Kind.SHEET }?.let { sheet(it.second) } } to
                { json.encodeToString(Chart.serializer(), c) }
        }
        Kind.FLOW -> structured(raw, Flow.serializer(), "flow") { given ->
            // toolNames is given only for what the model writes: its missing gateways are put in (Flow.withGates).
            val f = if (toolNames != null) given.withGates() else given
            f.problems(toolNames) to { json.encodeToString(Flow.serializer(), f) }
        }
    }

    /** Decodes stored canonical text, for renderers and tools that read it back. */
    fun diagram(canonical: String): Diagram = json.decodeFromString(Diagram.serializer(), canonical)
    fun deck(canonical: String): Deck = json.decodeFromString(Deck.serializer(), canonical)
    fun sheet(canonical: String): Sheet = json.decodeFromString(Sheet.serializer(), canonical)
    fun chart(canonical: String): Chart = json.decodeFromString(Chart.serializer(), canonical)

    /** Models write numbers, true/false and null in rows; a cell is text, so read them as text. */
    private fun cellsAsText(e: JsonElement): JsonElement {
        val rows = (e as? JsonObject)?.get("rows") as? JsonArray ?: return e
        val text = rows.map { row ->
            if (row !is JsonArray) row
            else JsonArray(row.map { c ->
                when {
                    c is JsonNull -> JsonPrimitive("")
                    c is JsonPrimitive && !c.isString -> JsonPrimitive(c.booleanOrNull?.let { if (it) "TRUE" else "FALSE" } ?: c.content)
                    else -> c
                }
            })
        }
        return JsonObject(e + ("rows" to JsonArray(text)))
    }
    fun flow(canonical: String): Flow = json.decodeFromString(Flow.serializer(), canonical)

    private fun page(raw: JsonElement): Checked {
        val html = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return Checked.Invalid(listOf("a page needs its HTML as a string"))
        return when {
            html.isBlank() -> Checked.Invalid(listOf("the page HTML is empty"))
            html.toByteArray().size > MAX_PAGE_BYTES -> Checked.Invalid(listOf("the page HTML is over 512 KiB"))
            else -> Checked.Ok(html)
        }
    }

    private fun <T> structured(
        raw: JsonElement,
        serializer: KSerializer<T>,
        what: String,
        prep: (JsonElement) -> JsonElement = { it },
        rules: (T) -> Pair<List<String>, () -> String>,
    ): Checked {
        // Models often send the object as a JSON string; accept both.
        val element = if (raw is JsonPrimitive && raw.isString) {
            runCatching { Json.parseToJsonElement(raw.content) }
                .getOrElse { return Checked.Invalid(listOf("the $what is not valid JSON: ${firstLine(it)}")) }
        } else raw
        val value = runCatching { json.decodeFromJsonElement(serializer, prep(element)) }
            .getOrElse { return Checked.Invalid(listOf("not a valid $what: ${firstLine(it)}")) }
        val (problems, canonical) = rules(value)
        return if (problems.isEmpty()) Checked.Ok(canonical()) else Checked.Invalid(problems.take(MAX_PROBLEMS))
    }

    private fun firstLine(t: Throwable) = (t.message ?: t.toString()).lineSequence().first()
}
