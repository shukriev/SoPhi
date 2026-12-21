package dev.sophi.artifacts.tools

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.SaveResult
import dev.sophi.artifacts.kinds.CellValue
import dev.sophi.artifacts.kinds.ChartData
import dev.sophi.artifacts.kinds.Charts
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Formula
import dev.sophi.artifacts.kinds.Sheet
import dev.sophi.artifacts.kinds.columnLetters
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.artifacts.kinds.Patches
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.math.abs

/** Told when an artifact was created or changed, so the surface can show it. */
fun interface ArtifactListener { suspend fun shown(meta: ArtifactMeta, created: Boolean) }

const val INVALID_SOURCE = "Error: artifact source invalid"

fun artifactTools(store: ArtifactStore, listener: ArtifactListener): List<Tool> =
    listOf(CreateArtifactTool(store, listener), UpdateArtifactTool(store, listener), ReadArtifactTool(store))

private val Kind.property get() = if (this == Kind.PAGE) "html" else wire

private fun args(argumentsJson: String): JsonObject =
    runCatching { Json.parseToJsonElement(argumentsJson).jsonObject }.getOrDefault(JsonObject(emptyMap()))

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Validates the property that belongs to [kind]: (canonical, null) or (null, error text for the model). */
private fun source(store: ArtifactStore, kind: Kind, a: JsonObject): Pair<String?, String?> {
    val raw: JsonElement = a[kind.property] ?: return null to "Error: kind ${kind.wire} needs the \"${kind.property}\" property"
    return when (val c = Kinds.check(kind, raw, store::find, byModel = true) { store.get(it)?.kind == Kind.DIAGRAM }) {
        is Checked.Ok -> copiedSheet(store, kind, c.canonical)?.let { null to "$INVALID_SOURCE:\n- $it" } ?: (c.canonical to null)
        is Checked.Invalid -> null to INVALID_SOURCE + ":\n- " + c.problems.joinToString("\n- ")
    }
}

/**
 * A chart from the model with inline data that a saved sheet already holds (its labels in one column, every series a
 * column): the chart should read the sheet, so it follows later edits. Returns the problem, or null.
 */
// ponytail: scans every saved sheet; scope to the session if stores get large.
private fun copiedSheet(store: ArtifactStore, kind: Kind, canonical: String): String? {
    if (kind != Kind.CHART) return null
    val data = Kinds.chart(canonical).data ?: return null
    for (meta in store.list()) {
        if (meta.kind != Kind.SHEET) continue
        val sheet = store.latest(meta.id)?.let { Kinds.sheet(it.source) } ?: continue
        val names = sheet.columns.map { it.name }
        if (!data.series.all { it.name in names }) continue
        val x = names.indices.firstOrNull { c -> data.labels.all { l -> sheet.rows.any { it.getOrNull(c) == l } } } ?: continue
        val series = data.series.joinToString(",") { "\"${it.name}\"" }
        return "these numbers are already in sheet ${meta.id} (\"${meta.title}\"); draw the chart from it so it follows " +
            "the sheet's edits: {\"sheet\":\"${meta.id}\",\"x\":\"${names[x]}\",\"series\":[$series]} instead of data"
    }
    return null
}

private suspend fun ArtifactListener.tell(meta: ArtifactMeta, created: Boolean) {
    // The artifact is saved either way; a surface that can't show it must not turn the call into an error.
    try { shown(meta, created) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
}

private const val KINDS_HELP =
    "diagram: boxes and arrows; draw only the parts the user named. flowchart: steps; the question itself is the " +
        "diamond, its outcomes and other steps are boxes; label its edges yes/no, e.g. " +
        "nodes [{\"id\":\"paid\",\"label\":\"Paid?\",\"shape\":\"diamond\"},...], edges [{\"from\":\"paid\",\"to\":\"ship\",\"label\":\"yes\"}," +
        "{\"from\":\"paid\",\"to\":\"remind\",\"label\":\"no\"}]. architecture: systems in groups; omit parent for a top-level " +
        "group; every group must list its node ids in nodes, e.g. nodes [{\"id\":\"api\",\"label\":\"API\"},{\"id\":\"db\"," +
        "\"label\":\"DB\",\"shape\":\"cylinder\"}], edges [{\"from\":\"api\",\"to\":\"db\"}], groups [{\"id\":\"cloud\"," +
        "\"label\":\"Cloud\",\"nodes\":[\"api\",\"db\"]}]; a node sits in one group. " +
        "mindmap: ideas around one root. deck: slides; set theme (light or dark) as asked; a diagram slide uses the id " +
        "returned by an earlier artifact_create. sheet: rows of cell text, one per column; formulas like =SUM(B2:B9) " +
        "or =B2*C2 (row 1 is the column names; SUM AVERAGE MIN MAX COUNT COUNTA ROUND IF ABS); never type a computed number. chart: from a sheet " +
        "(sheet id; x and series are its column names) or inline data. page: free HTML when nothing else fits (no network)."

// Kept short: every request carries these schemas (ToolPrefixSizeTest). Kinds.check enforces the limits and its
// errors teach the rest.
private const val DIAGRAM_SCHEMA = """{"type":"object","properties":{
  "type":{"type":"string","enum":["flowchart","architecture","mindmap"]},
  "direction":{"type":"string","enum":["TB","LR"]},
  "nodes":{"type":"array","items":{"type":"object","properties":{
    "id":{"type":"string"},"label":{"type":"string"},"group":{"type":"string","description":"group id"},
    "shape":{"type":"string","enum":["box","round","diamond","cylinder"]}},"required":["id","label"]}},
  "edges":{"type":"array","items":{"type":"object","properties":{
    "from":{"type":"string"},"to":{"type":"string"},"label":{"type":"string"}},"required":["from","to"]}},
  "groups":{"type":"array","items":{"type":"object","properties":{
    "id":{"type":"string"},"label":{"type":"string"},"parent":{"type":"string","description":"group id"},
    "nodes":{"type":"array","items":{"type":"string"},"description":"ids of the nodes inside"}},"required":["id","label","nodes"]}}},
  "required":["type","nodes","edges"]}"""

private const val DECK_SCHEMA = """{"type":"object","properties":{
  "theme":{"type":"string","enum":["light","dark"]},
  "slides":{"type":"array","items":{"type":"object","properties":{
    "id":{"type":"string"},
    "layout":{"type":"string","enum":["title","bullets","two-column","diagram","chart","quote"],"description":"title: title, subtitle; bullets: title, bullets; two-column: title, left, right; diagram: diagram id; chart: chart id; quote: quote"},
    "title":{"type":"string"},"subtitle":{"type":"string"},
    "bullets":{"type":"array","items":{"type":"string"}},"left":{"type":"array","items":{"type":"string"}},
    "right":{"type":"array","items":{"type":"string"}},"diagram":{"type":"string"},"chart":{"type":"string"},"quote":{"type":"string"},
    "notes":{"type":"string"}},"required":["id","layout"]}}},
  "required":["theme","slides"]}"""

private const val SHEET_SCHEMA = """{"type":"object","properties":{
  "columns":{"type":"array","items":{"type":"object","properties":{
    "name":{"type":"string"},"type":{"type":"string","enum":["auto","number","text","date","currency"]}},"required":["name"]}},
  "rows":{"type":"array","items":{"type":"array","items":{"type":"string"}}}},
  "required":["columns","rows"]}"""

private const val CHART_SCHEMA = """{"type":"object","properties":{
  "type":{"type":"string","enum":["bar","line","area","pie","scatter"]},"title":{"type":"string"},
  "sheet":{"type":"string"},"x":{"type":"string"},"series":{"type":"array","items":{"type":"string"}},
  "data":{"type":"object","properties":{"labels":{"type":"array","items":{"type":"string"}},
    "series":{"type":"array","items":{"type":"object","properties":{"name":{"type":"string"},"values":{"type":"array","items":{"type":"number"}}}}}}},
  "stacked":{"type":"boolean"}},"required":["type"]}"""

class CreateArtifactTool(private val store: ArtifactStore, private val listener: ArtifactListener) : Tool {
    override val name = "artifact_create"
    override val description =
        "Make something the user sees right away when a picture or slides say more than text. $KINDS_HELP " +
            "Fill the property named after the kind (page: html)."
    override val parametersJson = """{"type":"object","properties":{
      "kind":{"type":"string","enum":["diagram","deck","sheet","chart","page"]},
      "title":{"type":"string"},
      "diagram":$DIAGRAM_SCHEMA,
      "deck":$DECK_SCHEMA,
      "sheet":$SHEET_SCHEMA,
      "chart":$CHART_SCHEMA,
      "html":{"type":"string"}},
      "required":["kind","title"]}"""

    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)

    override suspend fun execute(argumentsJson: String): String {
        val a = args(argumentsJson)
        val kind = Kind.parse(a.str("kind")) ?: return "Error: kind must be ${Kind.entries.joinToString { it.wire }}"
        val title = a.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return "Error: title is required"
        val (canonical, error) = source(store, kind, a)
        if (canonical == null) return error!!
        val session = currentCoroutineContext()[SessionIdContext]?.sessionId
        val meta = store.create(kind, title, session, canonical, Author.SOPHI)
        store.markSeen(meta.id, 1)
        listener.tell(meta, created = true)
        return "Created ${kind.wire} ${meta.id} (version 1). The user can see it."
    }
}

class UpdateArtifactTool(private val store: ArtifactStore, private val listener: ArtifactListener) : Tool {
    override val name = "artifact_update"
    override val description =
        "Change an artifact: either replace the whole source (same shape as artifact_create) or send a patch. " +
            "Diagram patch: {nodes:{upsert:[node],remove:[id]},edges:{add:[edge],remove:[{from,to}]},groups:{upsert,remove},type,direction}. " +
            "Deck patch: {slides:{upsert:[slide],remove:[id]},order:[every slide id],theme}. base: the version you read or made."
    override val parametersJson = """{"type":"object","properties":{
      "id":{"type":"string"},
      "base":{"type":"integer"},
      "title":{"type":"string"},
      "diagram":{"type":"object"},
      "deck":{"type":"object"},
      "sheet":{"type":"object"},
      "chart":{"type":"object"},
      "html":{"type":"string"},
      "patch":{"type":"object"}},
      "required":["id","base"]}"""

    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)

    override suspend fun execute(argumentsJson: String): String {
        val a = args(argumentsJson)
        val id = a.str("id") ?: return "Error: id is required"
        val meta = store.get(id) ?: return "Error: no artifact $id"
        val base = (a["base"] as? JsonPrimitive)?.let { it.intOrNull ?: it.content.toIntOrNull() }
            ?: return "Error: base is required (the version your change is based on, now ${meta.latest})"
        // Models often send objects as JSON strings; accept both.
        val patch = a["patch"]?.let { p ->
            if (p is JsonPrimitive && p.isString) runCatching { Json.parseToJsonElement(p.content) }.getOrDefault(p) else p
        }
        val (canonical, error) = when {
            patch == null -> source(store, meta.kind, a)
            a[meta.kind.property] != null ->
                return "Error: give either \"${meta.kind.property}\" (the whole source) or \"patch\", not both"
            else -> {
                val current = store.version(id, base) ?: return "Error: $id has no version $base (now ${meta.latest})"
                val patched = Patches.apply(meta.kind, current.source, patch).getOrElse { return "Error: ${it.message}" }
                source(store, meta.kind, JsonObject(mapOf(meta.kind.property to Json.parseToJsonElement(patched))))
            }
        }
        if (canonical == null) return error!!
        val title = a.str("title")?.trim()?.takeIf { it.isNotEmpty() }
        return when (val r = store.save(id, base, canonical, Author.SOPHI, title)) {
            is SaveResult.Conflict ->
                "Error: $id changed meanwhile (now version ${r.latest}). Read it again and re-apply your change."
            is SaveResult.Saved -> {
                store.markSeen(id, r.n)
                store.get(id)?.let { listener.tell(it, created = false) }
                "Saved $id version ${r.n}."
            }
        }
    }
}

private fun CellValue.json(): JsonElement = when (this) {
    is CellValue.Num -> if (v % 1.0 == 0.0 && abs(v) < 1e15) JsonPrimitive(v.toLong()) else JsonPrimitive(v)
    is CellValue.Text -> JsonPrimitive(v)
    is CellValue.Bool -> JsonPrimitive(v)
    is CellValue.Err -> JsonPrimitive(code)
    CellValue.Empty -> JsonNull
}

/** What the formulas came to, so SoPhi reads results, not only formulas; and the cells that show an error. */
private fun JsonObjectBuilder.sheetValues(sheet: Sheet) {
    val values = Formula.evaluate(sheet)
    put("values", JsonArray(values.map { row -> JsonArray(row.map { it.json() }) }))
    val errors = values.flatMapIndexed { r, row ->
        row.mapIndexedNotNull { c, v -> (v as? CellValue.Err)?.let { "${columnLetters(c)}${r + 2}" to it.code } }
    }
    if (errors.isEmpty()) return
    put("errors", JsonObject(errors.associate { (cell, code) -> cell to JsonPrimitive(code) }))
    val cycle = errors.filter { it.second == "#CYCLE" }.map { it.first }
    if (cycle.isNotEmpty()) put("note", "#CYCLE: ${cycle.joinToString()} refer back to themselves through their formulas; change one of them to break the loop.")
}

class ReadArtifactTool(private val store: ArtifactStore) : Tool {
    override val name = "artifact_read"
    override val description =
        "Read an artifact's source and version, or with no id list this chat's and recent artifacts."
    override val parametersJson = """{"type":"object","properties":{"id":{"type":"string"}}}"""

    override fun effects(argumentsJson: String) = emptySet<EffectKind>()

    override suspend fun execute(argumentsJson: String): String {
        val id = args(argumentsJson).str("id")
        if (id != null) {
            val meta = store.get(id) ?: return "Error: no artifact $id"
            val v = store.latest(id) ?: return "Error: no artifact $id"
            store.markSeen(id, v.n)
            val source: JsonElement =
                if (meta.kind == Kind.PAGE) JsonPrimitive(v.source)
                else runCatching { Json.parseToJsonElement(v.source) }.getOrDefault(JsonPrimitive(v.source))
            return buildJsonObject {
                put("id", meta.id); put("kind", meta.kind.wire); put("title", meta.title); put("version", v.n)
                put("source", source)
                if (meta.kind == Kind.SHEET) sheetValues(Kinds.sheet(v.source))
                if (meta.kind == Kind.CHART) {
                    val data = Charts.data(Kinds.chart(v.source)) { s -> store.find(s)?.takeIf { it.first == Kind.SHEET }?.let { Kinds.sheet(it.second) } }
                    if (data is ChartData.Moved) put("problem", data.message)
                }
            }.toString()
        }
        val session = currentCoroutineContext()[SessionIdContext]?.sessionId
        val all = store.list()
        val mine = all.filter { session != null && it.sessionId == session }
        val others = (all - mine.toSet()).take(10)
        if (mine.isEmpty() && others.isEmpty()) return "No artifacts yet."
        return (mine + others).joinToString("\n") { "${it.id}  ${it.kind.wire}  v${it.latest}  ${it.title}" }
    }
}
