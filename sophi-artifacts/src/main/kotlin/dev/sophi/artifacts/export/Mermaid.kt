package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Diagram
import dev.sophi.artifacts.kinds.Node

private val PLAIN_ID = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
private val RESERVED = setOf("end", "graph", "subgraph", "flowchart", "style", "class", "classdef", "click", "linkstyle", "default", "direction")

/** A label as one quoted Mermaid string: line breaks become spaces, `"` becomes `#quot;`. */
private fun q(label: String) = "\"" + label.replace(Regex("\\s+"), " ").replace("\"", "#quot;") + "\""

private fun shaped(id: String, n: Node, defaultShape: String) = id + when (n.shape ?: defaultShape) {
    "round" -> "(${q(n.label)})"
    "diamond" -> "{${q(n.label)}}"
    "cylinder" -> "[(${q(n.label)})]"
    else -> "[${q(n.label)}]"
}

/** A diagram as Mermaid: flowchart and architecture as `flowchart` with `subgraph`s, a mindmap as `mindmap`. */
fun toMermaid(d: Diagram): String {
    // An id Mermaid would misread (a keyword, a dash) becomes g<index> or n<index>.
    // ponytail: a renamed id can clash with a real id "n3"; rename on clash if that ever shows up.
    fun safe(id: String, alt: String) = if (PLAIN_ID.matches(id) && id.lowercase() !in RESERVED) id else alt
    val ids = d.groups.withIndex().associate { (i, g) -> g.id to safe(g.id, "g$i") } +
        d.nodes.withIndex().associate { (i, n) -> n.id to safe(n.id, "n$i") }
    val out = StringBuilder()
    fun line(depth: Int, text: String) = out.append("  ".repeat(depth)).append(text).append('\n')

    if (d.type == "mindmap") {
        out.append("mindmap\n")
        val children = d.edges.groupBy({ it.from }, { it.to })
        val byId = d.nodes.associateBy { it.id }
        val root = d.nodes.first { n -> d.edges.none { it.to == n.id } }
        fun walk(id: String, depth: Int, seen: MutableSet<String>) {
            if (!seen.add(id)) return
            line(depth, shaped(ids[id]!!, byId[id]!!, "round"))
            children[id].orEmpty().forEach { walk(it, depth + 1, seen) }
        }
        walk(root.id, 1, HashSet())
        return out.toString()
    }

    out.append("flowchart ${d.direction ?: "TB"}\n")
    fun group(id: String?, depth: Int) {
        for (g in d.groups.filter { it.parent == id }) {
            line(depth, "subgraph ${ids[g.id]}[${q(g.label)}]")
            group(g.id, depth + 1)
            line(depth, "end")
        }
        d.nodes.filter { it.group == id }.forEach { line(depth, shaped(ids[it.id]!!, it, "box")) }
    }
    group(null, 1)
    for (e in d.edges) line(1, "${ids[e.from]} -->${e.label?.let { "|${q(it)}|" } ?: ""} ${ids[e.to]}")
    return out.toString()
}
