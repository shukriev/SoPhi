package dev.sophi.artifacts.tools

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.SaveResult
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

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
    return when (val c = Kinds.check(kind, raw) { store.get(it)?.kind == Kind.DIAGRAM }) {
        is Checked.Ok -> c.canonical to null
        is Checked.Invalid -> null to INVALID_SOURCE + ":\n- " + c.problems.joinToString("\n- ")
    }
}

private suspend fun ArtifactListener.tell(meta: ArtifactMeta, created: Boolean) {
    // The artifact is saved either way; a surface that can't show it must not turn the call into an error.
    try { shown(meta, created) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
}

private const val KINDS_HELP =
    "Kinds: \"diagram\" for boxes and arrows (flowchart for steps and decisions, architecture for systems in nested " +
        "groups, mindmap for ideas around one root); \"deck\" for slides to present; \"page\" for free HTML/CSS/JS " +
        "when neither fits (no network). Prefer diagram or deck."

private const val DIAGRAM_SCHEMA = """{"type":"object","description":"For kind diagram. Layout is automatic.","properties":{
  "type":{"type":"string","enum":["flowchart","architecture","mindmap"]},
  "direction":{"type":"string","enum":["TB","LR"],"description":"TB top-down (default), LR left-right (mindmap default)"},
  "nodes":{"type":"array","minItems":1,"maxItems":200,"items":{"type":"object","properties":{
    "id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,40}$"},
    "label":{"type":"string","minLength":1,"maxLength":200},
    "group":{"type":"string","description":"id of a group (architecture)"},
    "shape":{"type":"string","enum":["box","round","diamond","cylinder"],"description":"diamond for decisions, cylinder for stores"}},
    "required":["id","label"]}},
  "edges":{"type":"array","items":{"type":"object","properties":{
    "from":{"type":"string"},"to":{"type":"string"},"label":{"type":"string"}},"required":["from","to"]}},
  "groups":{"type":"array","description":"Not for mindmap","items":{"type":"object","properties":{
    "id":{"type":"string","pattern":"^[A-Za-z0-9_-]{1,40}$"},"label":{"type":"string"},"parent":{"type":"string","description":"id of the enclosing group"}},
    "required":["id","label"]}}},
  "required":["type","nodes"]}"""

private const val DECK_SCHEMA = """{"type":"object","description":"For kind deck.","properties":{
  "theme":{"type":"string","enum":["light","dark"]},
  "slides":{"type":"array","minItems":1,"maxItems":60,"items":{"type":"object","properties":{
    "id":{"type":"string"},
    "layout":{"type":"string","enum":["title","bullets","two-column","diagram","quote"],"description":"title: title (+subtitle); bullets: title + 1-12 bullets; two-column: title, left, right; diagram: diagram (an artifact id); quote: quote"},
    "title":{"type":"string"},"subtitle":{"type":"string"},
    "bullets":{"type":"array","items":{"type":"string"}},
    "left":{"type":"array","items":{"type":"string"}},
    "right":{"type":"array","items":{"type":"string"}},
    "diagram":{"type":"string","description":"id of a diagram artifact, art-xxxxxxxx"},
    "quote":{"type":"string"},
    "notes":{"type":"string","description":"speaker notes"}},
    "required":["id","layout"]}}},
  "required":["slides"]}"""

private const val HTML_SCHEMA = """{"type":"string","description":"For kind page: a whole HTML document, at most 512 KiB, no network"}"""

class CreateArtifactTool(private val store: ArtifactStore, private val listener: ArtifactListener) : Tool {
    override val name = "artifact_create"
    override val description =
        "Make an artifact the user sees right away, when a picture, slides or a small page says more than text. " +
            "$KINDS_HELP Fill only the property named after the kind (page: html)."
    override val parametersJson = """{"type":"object","properties":{
      "kind":{"type":"string","enum":["diagram","deck","page"]},
      "title":{"type":"string"},
      "diagram":$DIAGRAM_SCHEMA,
      "deck":$DECK_SCHEMA,
      "html":$HTML_SCHEMA},
      "required":["kind","title"]}"""

    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)

    override suspend fun execute(argumentsJson: String): String {
        val a = args(argumentsJson)
        val kind = Kind.parse(a.str("kind")) ?: return "Error: kind must be diagram, deck or page"
        val title = a.str("title")?.trim()?.takeIf { it.isNotEmpty() } ?: return "Error: title is required"
        val (canonical, error) = source(store, kind, a)
        if (canonical == null) return error!!
        val session = currentCoroutineContext()[SessionIdContext]?.sessionId
        val meta = store.create(kind, title, session, canonical, Author.SOPHI)
        listener.tell(meta, created = true)
        return "Created ${kind.wire} ${meta.id} (version 1). The user can see it."
    }
}

class UpdateArtifactTool(private val store: ArtifactStore, private val listener: ArtifactListener) : Tool {
    override val name = "artifact_update"
    override val description =
        "Replace an artifact's whole source with a new version. base is the version you read or made; " +
            "if it changed meanwhile, read it again and re-apply your change. Fill the property for its kind (page: html)."
    override val parametersJson = """{"type":"object","properties":{
      "id":{"type":"string"},
      "base":{"type":"integer","description":"the version your change is based on"},
      "title":{"type":"string"},
      "diagram":$DIAGRAM_SCHEMA,
      "deck":$DECK_SCHEMA,
      "html":$HTML_SCHEMA},
      "required":["id","base"]}"""

    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)

    override suspend fun execute(argumentsJson: String): String {
        val a = args(argumentsJson)
        val id = a.str("id") ?: return "Error: id is required"
        val meta = store.get(id) ?: return "Error: no artifact $id"
        val base = (a["base"] as? JsonPrimitive)?.let { it.intOrNull ?: it.content.toIntOrNull() }
            ?: return "Error: base is required (the version your change is based on, now ${meta.latest})"
        val (canonical, error) = source(store, meta.kind, a)
        if (canonical == null) return error!!
        val title = a.str("title")?.trim()?.takeIf { it.isNotEmpty() }
        return when (val r = store.save(id, base, canonical, Author.SOPHI, title)) {
            is SaveResult.Conflict ->
                "Error: $id changed meanwhile (now version ${r.latest}). Read it again and re-apply your change."
            is SaveResult.Saved -> {
                store.get(id)?.let { listener.tell(it, created = false) }
                "Saved $id version ${r.n}."
            }
        }
    }
}

class ReadArtifactTool(private val store: ArtifactStore) : Tool {
    override val name = "artifact_read"
    override val description =
        "Read an artifact's current source and version (with id), or list the artifacts of this chat and recent ones (no id)."
    override val parametersJson = """{"type":"object","properties":{"id":{"type":"string"}}}"""

    override fun effects(argumentsJson: String) = emptySet<EffectKind>()

    override suspend fun execute(argumentsJson: String): String {
        val id = args(argumentsJson).str("id")
        if (id != null) {
            val meta = store.get(id) ?: return "Error: no artifact $id"
            val v = store.latest(id) ?: return "Error: no artifact $id"
            val source: JsonElement =
                if (meta.kind == Kind.PAGE) JsonPrimitive(v.source)
                else runCatching { Json.parseToJsonElement(v.source) }.getOrDefault(JsonPrimitive(v.source))
            return buildJsonObject {
                put("id", meta.id); put("kind", meta.kind.wire); put("title", meta.title); put("version", v.n)
                put("source", source)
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
