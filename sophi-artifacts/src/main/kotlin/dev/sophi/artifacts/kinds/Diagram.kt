package dev.sophi.artifacts.kinds

import kotlinx.serialization.Serializable

@Serializable
data class Diagram(
    val type: String,
    val direction: String? = null,
    val nodes: List<Node>,
    val edges: List<Edge> = emptyList(),
    val groups: List<Group> = emptyList(),
)

@Serializable
data class Node(val id: String, val label: String, val group: String? = null, val shape: String? = null)

@Serializable
data class Edge(val from: String, val to: String, val label: String? = null)

@Serializable
data class Group(val id: String, val label: String, val parent: String? = null, val nodes: List<String>? = null)

val DIAGRAM_TYPES = listOf("flowchart", "architecture", "mindmap")
val DIAGRAM_DIRECTIONS = listOf("TB", "LR")
val NODE_SHAPES = listOf("box", "round", "diamond", "cylinder")
private val ITEM_ID = Regex("^[A-Za-z0-9_-]{1,40}$")

private val NO_PARENT = setOf("", "none", "root", "null")

/**
 * Lenient reading of what small models write: `"parent": ""`, `"none"` or `"root"` means a top-level group (unless a
 * group has that id), and a group may list its node ids in `nodes` instead of each node naming its `group`. A node
 * listed in an outer and an inner group sits in the inner one; any other clash is left for [problems] to report.
 */
internal fun Diagram.lenient(): Diagram {
    val ids = groups.map { it.id }.toSet()
    val gs = groups.map { g ->
        val p = g.parent?.trim() ?: return@map g
        if (p !in ids && p.lowercase() in NO_PARENT) g.copy(parent = null) else g
    }
    val cleared = copy(groups = gs)
    return cleared.copy(nodes = nodes.map { n -> cleared.homeOf(n)?.let { n.copy(group = it) } ?: n })
}

/** The groups a node is put in, by its own `group` or a group's `nodes`. */
private fun Diagram.candidates(n: Node): List<String> =
    (listOfNotNull(n.group) + groups.filter { n.id in it.nodes.orEmpty() }.map { it.id }).distinct()

/** The one group a node sits in: its only candidate, or the innermost when the candidates nest. */
private fun Diagram.homeOf(n: Node): String? {
    val c = candidates(n)
    if (c.size <= 1) return c.firstOrNull()
    val parents = groups.associate { it.id to it.parent }
    fun ancestors(id: String) = generateSequence(parents[id]) { parents[it] }.take(groups.size).toSet()
    return c.firstOrNull { inner -> (c - inner).all { it in ancestors(inner) } }
}

/** Every rule a diagram breaks, in order; the caller caps the list. */
internal fun Diagram.problems(): List<String> = buildList {
    if (type !in DIAGRAM_TYPES) add("type \"$type\" must be one of ${DIAGRAM_TYPES.joinToString()}")
    if (direction != null && direction !in DIAGRAM_DIRECTIONS) add("direction \"$direction\" must be TB or LR")
    if (nodes.size !in 1..200) add("a diagram needs 1 to 200 nodes (got ${nodes.size})")

    val seen = HashSet<String>()
    fun checkItem(what: String, id: String, label: String) {
        if (!ITEM_ID.matches(id)) add("$what \"$id\": id must be 1-40 letters, digits, _ or -")
        if (!seen.add(id)) add("$what \"$id\": id is used twice")
        if (label.length !in 1..200) add("$what \"$id\": label must be 1-200 characters")
    }
    groups.forEach { checkItem("group", it.id, it.label) }
    nodes.forEach { checkItem("node", it.id, it.label) }

    val groupIds = groups.associateBy { it.id }
    val nodeIds = nodes.map { it.id }.toSet()
    for (n in nodes) {
        if (n.shape != null && n.shape !in NODE_SHAPES) add("node \"${n.id}\": shape \"${n.shape}\" must be one of ${NODE_SHAPES.joinToString()}")
        if (n.group != null && n.group !in groupIds) add("node \"${n.id}\": group \"${n.group}\" does not exist")
    }
    for (g in groups) {
        val parent = g.parent ?: continue
        if (parent !in groupIds) { add("group \"${g.id}\": parent \"$parent\" does not exist"); continue }
        var at: String? = parent
        var steps = 0
        while (at != null && at != g.id && steps++ <= groups.size) at = groupIds[at]?.parent
        if (at == g.id) add("group \"${g.id}\": parents form a cycle")
    }
    for (g in groups) g.nodes.orEmpty().filter { it !in nodeIds }.forEach { add("group \"${g.id}\": node \"$it\" does not exist") }
    for (n in nodes) {
        val c = candidates(n)
        if (c.size > 1 && homeOf(n) == null) add("node \"${n.id}\" is listed in two groups: ${c.joinToString()}; a node sits in one group")
    }
    // An empty box is what a model draws when it forgets `group` on the nodes; say how to fill it.
    val used = nodes.mapNotNull { it.group }.toSet() + groups.mapNotNull { it.parent }
    groups.filter { it.id !in used }.forEach {
        add("group \"${it.id}\" is empty: list its node ids in \"nodes\", or drop the group")
    }
    if (nodes.size > 1 && edges.isEmpty()) add("no edges: connect the nodes with edges (from, to)")
    for (e in edges) {
        for (end in listOf(e.from, e.to)) {
            if (end !in nodeIds) add("edge ${e.from} -> ${e.to}: node \"$end\" does not exist")
        }
    }

    if (type == "mindmap") {
        if (groups.isNotEmpty()) add("a mindmap has no groups")
        val incoming = edges.groupingBy { it.to }.eachCount()
        val roots = nodes.filter { (incoming[it.id] ?: 0) == 0 }
        if (roots.size != 1) {
            add("a mindmap needs exactly one root (a node nothing points to), found ${roots.size}: " +
                roots.take(5).joinToString { "\"${it.id}\"" })
        }
        nodes.filter { (incoming[it.id] ?: 0) > 1 }.forEach {
            add("node \"${it.id}\": a mindmap node has one parent, found ${incoming[it.id]}")
        }
        val root = roots.singleOrNull()
        if (root != null) {
            val children = edges.groupBy({ it.from }, { it.to })
            val reached = mutableSetOf(root.id)
            val todo = ArrayDeque(listOf(root.id))
            while (todo.isNotEmpty()) children[todo.removeFirst()].orEmpty().forEach { if (reached.add(it)) todo += it }
            nodes.filter { it.id !in reached }.forEach { add("node \"${it.id}\": not reachable from the root \"${root.id}\"") }
        }
    }
}

internal fun Diagram.withDefaults(): Diagram =
    copy(direction = direction ?: if (type == "mindmap") "LR" else "TB", groups = groups.map { it.copy(nodes = null) })
