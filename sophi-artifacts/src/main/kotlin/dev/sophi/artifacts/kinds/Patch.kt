package dev.sophi.artifacts.kinds

import dev.sophi.artifacts.Kind
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@Serializable
data class ItemOps<T>(val upsert: List<T> = emptyList(), val remove: List<String> = emptyList())

/** Edges have no id: they are matched by from and to. */
@Serializable
data class EdgeOps(val add: List<Edge> = emptyList(), val remove: List<Edge> = emptyList())

@Serializable
data class DiagramPatch(
    val type: String? = null,
    val direction: String? = null,
    val nodes: ItemOps<Node>? = null,
    val edges: EdgeOps? = null,
    val groups: ItemOps<Group>? = null,
)

@Serializable
data class FlowPatch(val name: String? = null, val start: Start? = null, val steps: ItemOps<Step>? = null, val links: LinkOps? = null)

/** Links have no id: they are matched by from and to. */
@Serializable
data class LinkOps(val add: List<Link> = emptyList(), val remove: List<Link> = emptyList())

@Serializable
data class DeckPatch(val theme: String? = null, val slides: ItemOps<Slide>? = null, val order: List<String>? = null)

/** Item-level changes to a diagram or deck. The result is raw JSON: the caller still runs [Kinds.check]. */
object Patches {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun apply(kind: Kind, canonical: String, patch: JsonElement): Result<String> = runCatching {
        when (kind) {
            Kind.PAGE -> throw IllegalArgumentException("pages take a full \"html\" replacement")
            Kind.SHEET, Kind.CHART -> throw IllegalArgumentException("a ${kind.wire} takes a full \"${kind.wire}\" replacement")
            Kind.DIAGRAM -> json.encodeToString(Diagram.serializer(), diagram(Kinds.diagram(canonical), decode(DiagramPatch.serializer(), patch)))
            Kind.DECK -> json.encodeToString(Deck.serializer(), deck(Kinds.deck(canonical), decode(DeckPatch.serializer(), patch)))
            Kind.FLOW -> json.encodeToString(Flow.serializer(), flow(Kinds.flow(canonical), decode(FlowPatch.serializer(), patch)))
        }
    }

    private fun <T> decode(s: kotlinx.serialization.KSerializer<T>, patch: JsonElement): T =
        runCatching { json.decodeFromJsonElement(s, patch) }
            .getOrElse { throw IllegalArgumentException("not a valid patch: ${(it.message ?: "").lineSequence().first()}") }

    private fun <T> List<T>.upsert(items: List<T>, id: (T) -> String): List<T> {
        val byId = items.associateBy(id)
        val replaced = map { byId[id(it)] ?: it }
        val have = map(id).toSet()
        return replaced + items.filter { id(it) !in have }
    }

    private fun diagram(d: Diagram, p: DiagramPatch): Diagram {
        var nodes = d.nodes
        var edges = d.edges
        var groups = d.groups
        p.groups?.let { ops ->
            val removed = groups.filter { it.id in ops.remove }.associate { it.id to it.parent }
            // A removed group's parent, following removed parents up.
            fun home(g: String?): String? = if (g != null && g in removed) home(removed[g]) else g
            groups = groups.filter { it.id !in removed }.map { it.copy(parent = home(it.parent)) }.upsert(ops.upsert) { it.id }
            nodes = nodes.map { it.copy(group = home(it.group)) }
        }
        p.nodes?.let { ops ->
            nodes = nodes.filter { it.id !in ops.remove }.upsert(ops.upsert) { it.id }
            edges = edges.filter { it.from !in ops.remove && it.to !in ops.remove }
        }
        p.edges?.let { ops ->
            val gone = ops.remove.map { it.from to it.to }.toSet()
            val added = ops.add.map { it.from to it.to }.toSet()
            edges = edges.filter { (it.from to it.to) !in gone && (it.from to it.to) !in added } + ops.add
        }
        return d.copy(type = p.type ?: d.type, direction = p.direction ?: d.direction, nodes = nodes, edges = edges, groups = groups)
    }

    private fun flow(f: Flow, p: FlowPatch): Flow {
        var steps = f.steps
        var links = f.links
        p.steps?.let { ops ->
            steps = steps.filter { it.id !in ops.remove }.upsert(ops.upsert) { it.id }
            links = links.filter { it.from !in ops.remove && it.to !in ops.remove }
        }
        p.links?.let { ops ->
            val gone = (ops.remove + ops.add).map { it.from to it.to }.toSet()
            links = links.filter { (it.from to it.to) !in gone } + ops.add
        }
        return f.copy(name = p.name ?: f.name, start = p.start ?: f.start, steps = steps, links = links)
    }

    private fun deck(k: Deck, p: DeckPatch): Deck {
        var slides = k.slides
        p.slides?.let { ops -> slides = slides.filter { it.id !in ops.remove }.upsert(ops.upsert) { it.id } }
        p.order?.let { order ->
            order.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.let {
                throw IllegalArgumentException("order must list every slide id once: ${it.key} is listed twice")
            }
            val byId = slides.associateBy { it.id }
            (byId.keys - order.toSet()).firstOrNull()?.let { throw IllegalArgumentException("order must list every slide id once: missing $it") }
            (order - byId.keys).firstOrNull()?.let { throw IllegalArgumentException("order must list every slide id once: no slide $it") }
            slides = order.map { byId.getValue(it) }
        }
        return k.copy(theme = p.theme ?: k.theme, slides = slides)
    }
}
