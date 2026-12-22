package dev.sophi.artifacts

import dev.sophi.artifacts.kinds.Chart
import dev.sophi.artifacts.kinds.Deck
import dev.sophi.artifacts.kinds.Diagram
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.artifacts.kinds.Sheet
import dev.sophi.artifacts.kinds.Slide
import dev.sophi.artifacts.kinds.columnLetters

/** Plain-language lines for what changed between two versions. Items match by id; labels come from the newer one. */
object EditList {
    const val MAX_LINES = 30

    fun describe(kind: Kind, before: String, after: String): List<String> {
        val lines = runCatching {
            when (kind) {
                Kind.DIAGRAM -> diagram(Kinds.diagram(before), Kinds.diagram(after))
                Kind.DECK -> deck(Kinds.deck(before), Kinds.deck(after))
                Kind.PAGE -> listOf("changed the page")
                Kind.SHEET -> sheet(Kinds.sheet(before), Kinds.sheet(after))
                Kind.CHART -> chart(Kinds.chart(before), Kinds.chart(after))
                Kind.FLOW -> flow(Kinds.flow(before), Kinds.flow(after))
            }
        }.getOrElse { listOf("changed the ${kind.wire}") }
        return if (lines.size <= MAX_LINES) lines else lines.take(MAX_LINES) + "…and ${lines.size - MAX_LINES} more changes"
    }

    private fun q(s: String) = "\"$s\""

    private fun diagram(a: Diagram, b: Diagram): List<String> = buildList {
        val oldNodes = a.nodes.associateBy { it.id }
        val newNodes = b.nodes.associateBy { it.id }
        val oldGroups = a.groups.associateBy { it.id }
        val newGroups = b.groups.associateBy { it.id }
        fun node(id: String) = q(newNodes[id]?.label ?: oldNodes[id]?.label ?: id)
        fun group(id: String) = q(newGroups[id]?.label ?: oldGroups[id]?.label ?: id)

        if (a.type != b.type) add("changed the diagram type to ${b.type}")
        if (a.direction != b.direction && a.direction != null && b.direction != null) add("changed the direction to ${b.direction}")
        for (g in b.groups) {
            val old = oldGroups[g.id]
            if (old == null) add("added group ${q(g.label)}") else if (old.label != g.label) add("renamed ${q(old.label)} to ${q(g.label)}")
        }
        a.groups.filter { it.id !in newGroups }.forEach { add("removed group ${q(it.label)}") }
        for (n in b.nodes) {
            val old = oldNodes[n.id]
            if (old == null) { add("added box ${q(n.label)}"); continue }
            if (old.label != n.label) add("renamed ${q(old.label)} to ${q(n.label)}")
            when {
                old.group == n.group -> {}
                n.group != null -> add("moved ${q(n.label)} into ${group(n.group)}")
                else -> add("moved ${q(n.label)} out of ${group(old.group!!)}")
            }
            if (old.shape != n.shape && n.shape != null) add("changed ${q(n.label)} to a ${n.shape}")
        }
        a.nodes.filter { it.id !in newNodes }.forEach { add("removed box ${q(it.label)}") }
        val oldEdges = a.edges.associateBy { it.from to it.to }
        val newEdges = b.edges.associateBy { it.from to it.to }
        for ((k, e) in newEdges) {
            val old = oldEdges[k]
            if (old == null) add("connected ${node(e.from)} → ${node(e.to)}")
            else if (old.label != e.label) add("changed the arrow ${node(e.from)} → ${node(e.to)} label to ${q(e.label ?: "")}")
        }
        // An arrow that went with its box needs no line of its own.
        oldEdges.filterKeys { it !in newEdges && it.first in newNodes && it.second in newNodes }.values.forEach { add("removed the arrow ${node(it.from)} → ${node(it.to)}") }
    }

    private fun flow(a: Flow, b: Flow): List<String> = buildList {
        if (a.name != b.name) add("renamed the flow to ${q(b.name)}")
        if (a.start != b.start) add("changed how it starts to ${b.start.type}")
        val old = a.steps.associateBy { it.id }
        val new = b.steps.associateBy { it.id }
        fun step(id: String) = q(new[id]?.label ?: old[id]?.label ?: id)
        for (s in b.steps) {
            val o = old[s.id]
            when {
                o == null -> add("added step ${q(s.label)}")
                o.label != s.label -> add("renamed ${q(o.label)} to ${q(s.label)}")
                o != s -> add("changed step ${q(s.label)}")
            }
        }
        a.steps.filter { it.id !in new }.forEach { add("removed step ${q(it.label)}") }
        val oldLinks = a.links.associateBy { it.from to it.to }
        val newLinks = b.links.associateBy { it.from to it.to }
        for ((k, l) in newLinks) {
            val o = oldLinks[k]
            if (o == null) add("connected ${step(l.from)} → ${step(l.to)}") else if (o != l) add("changed the link ${step(l.from)} → ${step(l.to)}")
        }
        oldLinks.filterKeys { it !in newLinks && it.first in new && it.second in new }.values.forEach { add("removed the link ${step(it.from)} → ${step(it.to)}") }
    }

    private fun Slide.name() = title ?: quote?.take(40) ?: id

    private fun deck(a: Deck, b: Deck): List<String> = buildList {
        if (a.theme != b.theme && b.theme != null) add("changed the theme to ${b.theme}")
        val oldById = a.slides.associateBy { it.id }
        val newIds = b.slides.map { it.id }.toSet()
        a.slides.filter { it.id !in newIds }.forEach { add("removed slide ${q(it.name())}") }
        b.slides.forEachIndexed { i, s -> if (s.id !in oldById) add("added slide ${i + 1} ${q(s.name())}") }

        // A slide moved when it falls outside the longest run of kept slides still in the same order.
        val oldKept = a.slides.map { it.id }.filter { it in newIds }
        val newKept = b.slides.map { it.id }.filter { it in oldById }
        val stayed = lcs(oldKept, newKept)
        b.slides.forEachIndexed { i, s ->
            if (s.id in oldById && s.id !in stayed) {
                add("moved slide ${q(s.name())} from ${a.slides.indexOfFirst { it.id == s.id } + 1} to ${i + 1}")
            }
        }

        b.slides.forEachIndexed { i, s ->
            val old = oldById[s.id] ?: return@forEachIndexed
            val n = i + 1
            if (old.bullets != s.bullets) add("changed the bullets on slide $n ${q(s.name())}")
            if (old.notes != s.notes) add("changed the notes on slide $n")
            if (old.title != s.title) add("changed the title of slide $n to ${q(s.title ?: "")}")
            if (old.layout != s.layout) add("changed slide $n to the ${s.layout} layout")
            val other = old.copy(layout = s.layout, title = s.title, bullets = s.bullets, notes = s.notes) != s
            if (other) add("changed slide $n ${q(s.name())}")
        }
    }

    /**
     * Columns match by name; an unmatched new column where an unmatched old one stood is a rename. Rows have no ids:
     * unchanged rows match in order, and between them old and new rows pair up as edited, the rest added or removed.
     */
    private fun sheet(a: Sheet, b: Sheet): List<String> = buildList {
        val byName = a.columns.withIndex().associate { it.value.name to it.index }
        val oldOf = IntArray(b.columns.size) { byName[b.columns[it].name] ?: -1 }
        val matched = oldOf.filter { it >= 0 }.toMutableSet()
        b.columns.forEachIndexed { i, c ->
            if (oldOf[i] < 0 && i < a.columns.size && i !in matched) {
                oldOf[i] = i; matched += i
                add("renamed column ${q(a.columns[i].name)} to ${q(c.name)}")
            }
        }
        a.columns.forEachIndexed { i, c -> if (i !in matched) add("removed column ${q(c.name)}") }
        b.columns.forEachIndexed { i, c ->
            if (oldOf[i] < 0) add("added column ${q(c.name)}")
            else if (a.columns[oldOf[i]].type != c.type) add("changed column ${q(c.name)} to ${c.type}")
        }

        // Old rows seen through the new columns, so a removed column doesn't make every row look changed.
        fun old(r: Int) = oldOf.map { if (it < 0) "" else a.rows[r].getOrElse(it) { "" } }
        val pairs = rowPairs(a.rows.indices.map(::old), b.rows)
        val cells = ArrayList<String>()
        for ((i, j) in pairs) when {
            i == null -> add("added row ${j!! + 2}")
            j == null -> add("removed row ${i + 2}")
            else -> b.rows[j].forEachIndexed { c, now ->
                val was = if (oldOf[c] < 0) now else a.rows[i].getOrElse(oldOf[c]) { "" }
                if (was != now) cells += "changed ${columnLetters(c)}${j + 2} from ${q(was)} to ${q(now)}"
            }
        }
        addAll(cells)
    }

    private fun chart(a: Chart, b: Chart): List<String> = buildList {
        if (a.type != b.type) add("changed the chart to a ${b.type} chart")
        if (a.title != b.title) add("changed the chart title to ${q(b.title ?: "")}")
        if (a.stacked != b.stacked) add(if (b.stacked) "stacked the series" else "unstacked the series")
        if (a.x != b.x) add("changed the x column to ${q(b.x ?: "")}")
        b.series.filter { it !in a.series }.forEach { add("added series ${q(it)}") }
        a.series.filter { it !in b.series }.forEach { add("removed series ${q(it)}") }
        if (a.sheet != b.sheet || a.data != b.data) add("changed the chart's data")
        if (isEmpty()) add("changed the chart")
    }

    /** (old row, new row) pairs: a null side is a removed or added row. */
    private fun rowPairs(x: List<List<String>>, y: List<List<String>>): List<Pair<Int?, Int?>> {
        // ponytail: an O(n·m) table; past a million cells, rows pair by position instead.
        val same: List<Pair<Int, Int>> = if (x.size.toLong() * y.size > 1_000_000) emptyList() else {
            val t = Array(x.size + 1) { IntArray(y.size + 1) }
            for (i in x.indices.reversed()) for (j in y.indices.reversed()) {
                t[i][j] = if (x[i] == y[j]) t[i + 1][j + 1] + 1 else maxOf(t[i + 1][j], t[i][j + 1])
            }
            buildList {
                var i = 0
                var j = 0
                while (i < x.size && j < y.size) when {
                    x[i] == y[j] -> { add(i to j); i++; j++ }
                    t[i + 1][j] >= t[i][j + 1] -> i++
                    else -> j++
                }
            }
        }
        val out = ArrayList<Pair<Int?, Int?>>()
        var i = 0
        var j = 0
        for ((si, sj) in same + (x.size to y.size)) {
            while (i < si && j < sj) out += (i++ to j++)
            while (i < si) out += (i++ to null)
            while (j < sj) out += (null to j++)
            if (si < x.size) { i++; j++ }
        }
        return out
    }

    /** The ids in a longest common subsequence of [x] and [y]. */
    private fun lcs(x: List<String>, y: List<String>): Set<String> {
        val t = Array(x.size + 1) { IntArray(y.size + 1) }
        for (i in x.indices.reversed()) for (j in y.indices.reversed()) {
            t[i][j] = if (x[i] == y[j]) t[i + 1][j + 1] + 1 else maxOf(t[i + 1][j], t[i][j + 1])
        }
        val out = HashSet<String>()
        var i = 0
        var j = 0
        while (i < x.size && j < y.size) {
            when {
                x[i] == y[j] -> { out += x[i]; i++; j++ }
                t[i + 1][j] >= t[i][j + 1] -> i++
                else -> j++
            }
        }
        return out
    }
}
