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
data class Group(val id: String, val label: String, val parent: String? = null)

val DIAGRAM_TYPES = listOf("flowchart", "architecture", "mindmap")
val DIAGRAM_DIRECTIONS = listOf("TB", "LR")
val NODE_SHAPES = listOf("box", "round", "diamond", "cylinder")
private val ITEM_ID = Regex("^[A-Za-z0-9_-]{1,40}$")

private val NO_PARENT = setOf("", "none", "root", "null")

/** Models write `"parent": ""`, `"none"` or `"root"` for a top-level group; read those as no parent (unless a group has that id). */
internal fun Diagram.topLevelGroupsCleared(): Diagram {
    val ids = groups.map { it.id }.toSet()
    return copy(groups = groups.map { g ->
        val p = g.parent?.trim() ?: return@map g
        if (p !in ids && p.lowercase() in NO_PARENT) g.copy(parent = null) else g
    })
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
    // An empty box is what a model draws when it forgets `group` on the nodes; say how to fill it.
    val used = nodes.mapNotNull { it.group }.toSet() + groups.mapNotNull { it.parent }
    groups.filter { it.id !in used }.forEach {
        add("group \"${it.id}\" is empty: set \"group\":\"${it.id}\" on the nodes inside it, or drop the group")
    }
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
    copy(direction = direction ?: if (type == "mindmap") "LR" else "TB")
