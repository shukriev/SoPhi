package dev.sophi.core.agent

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val LOOP_GUARD_FAILURE_THRESHOLD = 3
internal const val LOOP_GUARD_BROADENING_THRESHOLD = 2
/** From this many identical calls (same tool, same arguments) in one turn, the result carries a note. */
internal const val REPEAT_NOTE_THRESHOLD = 3
/** ...and at this many the loop guard steps in. Seen live: a browser_navigate to one URL 29 times in a turn. */
internal const val LOOP_GUARD_REPEAT_THRESHOLD = 6
internal const val LOOP_GUARD_ROUND_BUDGET_MARGIN = 3
internal val SEARCH_TOOL_NAMES = setOf("glob", "grep")

/**
 * Tracks the state a LoopGuardPolicy check needs across rounds of a single turn: how many
 * fully-failed rounds happened in a row, the narrowest path a glob/grep call has scoped into so
 * far, and whether the round-budget warning already fired once. One instance per turn() /
 * streamTurn() call — never shared or reused across turns.
 */
internal class LoopGuardState(private val maxToolRounds: Int) {
    private var consecutiveFailedRounds = 0
    private var narrowestSearchPath: String? = null
    private var searchesBeyondScope = 0
    private var roundBudgetWarned = false
    private val repeatCounts = mutableMapOf<String, Int>()
    private val totalCounts = mutableMapOf<String, Int>() // never forgiven: a call elided again and again still adds up
    private var repeatedTooOften: Pair<String, Int>? = null

    private fun repeatKey(name: String, argumentsJson: String) = name + "\u0000" + argumentsJson.trim()

    /** An elided result invites one re-read: restart that call's count so only a real loop afterwards trips the guard. */
    fun forgive(name: String, argumentsJson: String) {
        repeatCounts.remove(repeatKey(name, argumentsJson))
    }

    /** Counts this call among identical ones (same tool, same arguments) this turn; returns the count. */
    fun countRepeat(name: String, argumentsJson: String): Int {
        val key = repeatKey(name, argumentsJson)
        val n = (repeatCounts[key] ?: 0) + 1
        repeatCounts[key] = n
        val total = (totalCounts[key] ?: 0) + 1
        totalCounts[key] = total
        if (n >= LOOP_GUARD_REPEAT_THRESHOLD) {
            repeatedTooOften = name to n
            repeatCounts[key] = 0 // a policy that says "continue" isn't asked again until 6 more
        } else if (total >= 2 * LOOP_GUARD_REPEAT_THRESHOLD) {
            repeatedTooOften = name to total
        }
        if (total >= 2 * LOOP_GUARD_REPEAT_THRESHOLD) totalCounts[key] = 0
        return n
    }

    // The directory a search is confined to: its `path` joined with a glob pattern's literal leading
    // directories (a pattern starting "ledger/" then wildcards is scoped to ledger; one starting with
    // a wildcard, to nothing). Null = the whole working directory. Reading `path` alone mistook a
    // re-scoped pattern for a broadened search. (Line comments: glob text would nest a block comment.)
    private fun searchScope(name: String, argumentsJson: String): String? = runCatching {
        val args = entryJson.parseToJsonElement(argumentsJson).jsonObject
        val path = args["path"]?.jsonPrimitive?.content.orEmpty().trim('/')
        val pattern = if (name == "glob") args["pattern"]?.jsonPrimitive?.content.orEmpty() else ""
        val literalDirs = pattern.split('/').dropLast(1).takeWhile { seg -> seg.none { it in "*?[{" } }
        (listOf(path) + literalDirs).filter { it.isNotEmpty() && it != "." }.joinToString("/").ifEmpty { null }
    }.getOrNull()

    /** Call once per round, after that round's tool calls have all completed. */
    fun afterRound(outcomes: List<ToolCallOutcome>, roundAfterIncrement: Int): String? {
        repeatedTooOften?.let { (name, n) ->
            repeatedTooOften = null
            return "the same call ($name, identical arguments) was made $n times this turn"
        }
        val roundFullyFailed = outcomes.isNotEmpty() && outcomes.all { it.failed }
        consecutiveFailedRounds = if (roundFullyFailed) consecutiveFailedRounds + 1 else 0
        if (consecutiveFailedRounds >= LOOP_GUARD_FAILURE_THRESHOLD) {
            val streak = consecutiveFailedRounds
            consecutiveFailedRounds = 0
            return "$streak consecutive tool-call rounds failed in a row"
        }

        for (outcome in outcomes) {
            // A failed call (e.g. arguments that didn't parse) searched nothing, so it scopes nothing.
            if (outcome.call.name !in SEARCH_TOOL_NAMES || outcome.failed) continue
            val path = searchScope(outcome.call.name, outcome.call.argumentsJson)
            val previous = narrowestSearchPath
            // One widening after a scoped search came up empty is recovery (a wrong path, say); the
            // flailing this guards against is searching everything again and again, so the scope is
            // kept and only the second search beyond it stops the turn.
            if (previous != null && path == null && ++searchesBeyondScope >= LOOP_GUARD_BROADENING_THRESHOLD) {
                searchesBeyondScope = 0
                return "search scope broadened from \"$previous\" to the whole working directory, again"
            }
            if (narrowestSearchPath == null) narrowestSearchPath = path
        }

        if (!roundBudgetWarned && roundAfterIncrement >= maxToolRounds - LOOP_GUARD_ROUND_BUDGET_MARGIN) {
            roundBudgetWarned = true
            return "approaching the tool-round limit ($roundAfterIncrement/$maxToolRounds rounds used)"
        }

        return null
    }
}
