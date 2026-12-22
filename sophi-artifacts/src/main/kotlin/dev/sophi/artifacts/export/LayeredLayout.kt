package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Step
import dev.sophi.artifacts.kinds.first

/** A box on the BPMN diagram: top-left corner and size, in px. */
data class Pos(val x: Double, val y: Double, val w: Double, val h: Double)

const val RANK_GAP = 180.0
const val ROW_GAP = 100.0
private const val ORIGIN = 100.0

/** The size BPMN tools draw each step type at. */
internal fun Step.size(): Pair<Double, Double> = when (type) {
    "exclusive", "parallel" -> 50.0 to 50.0
    "wait", "end" -> 36.0 to 36.0
    else -> 100.0 to 80.0
}

/** Centre of the start event, left of rank 1. */
internal val START_CENTRE = ORIGIN to ORIGIN

/**
 * Left to right by longest path from the first step (loops cut where a depth-first walk meets them), ranks [RANK_GAP]
 * apart; within a rank, steps in the order they appear, [ROW_GAP] apart. The start event sits at rank 0.
 */
fun layeredLayout(flow: Flow): Map<String, Pos> {
    val ids = flow.steps.map { it.id }
    val next = flow.steps.associate { s -> s.id to (flow.links.filter { it.from == s.id }.map { it.to } + listOfNotNull(s.onError)).filter { it in ids } }
    // Drop back edges found by a depth-first walk from the first step, then from anything not yet seen.
    val state = HashMap<String, Int>()
    val forward = ids.associateWith { mutableListOf<String>() }
    fun walk(id: String) {
        state[id] = 1
        for (n in next[id].orEmpty()) {
            when (state[n]) {
                1 -> {} // back edge: a loop
                else -> { forward.getValue(id) += n; if (state[n] == null) walk(n) }
            }
        }
        state[id] = 2
    }
    (listOfNotNull(flow.first()?.id) + ids).forEach { if (state[it] == null) walk(it) }
    // Longest path over what's left (a DAG), in topological order.
    val indegree = ids.associateWith { id -> forward.values.sumOf { l -> l.count { it == id } } }.toMutableMap()
    val rank = ids.associateWith { 1 }.toMutableMap()
    val ready = ArrayDeque(ids.filter { indegree[it] == 0 })
    while (ready.isNotEmpty()) {
        val id = ready.removeFirst()
        for (n in forward.getValue(id)) {
            rank[n] = maxOf(rank.getValue(n), rank.getValue(id) + 1)
            indegree[n] = indegree.getValue(n) - 1
            if (indegree[n] == 0) ready += n
        }
    }
    val rows = HashMap<Int, Int>()
    return flow.steps.associate { s ->
        val r = rank.getValue(s.id)
        val row = rows.merge(r, 1, Int::plus)!! - 1
        val (w, h) = s.size()
        s.id to Pos(START_CENTRE.first + RANK_GAP * r - w / 2, START_CENTRE.second + ROW_GAP * row - h / 2, w, h)
    }
}
