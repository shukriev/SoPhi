package dev.sophi.core.agent

import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.context.CompactionMode
import dev.sophi.core.context.Elider
import dev.sophi.core.context.Summariser
import dev.sophi.core.context.WorkingSet
import dev.sophi.core.context.loopTranscript
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.tools.currentTodos
import dev.sophi.core.tools.renderTodos

/** Enough recent rounds for the model to stay coherent about what it was just doing. */
private const val COMPACTION_KEEP_RECENT_ROUNDS = 2
private const val SUMMARY_MARKER = "\n\n[Earlier steps this turn, summarised]\n"

/** In-turn compaction for [AgentLoop]: elides old tool results and summarises older rounds of the current turn. */
internal class TurnCompaction(
    private val compaction: CompactionMode,
    private val summariser: Summariser,
    private val onUsage: (TokenUsage, String) -> Unit,
) {
    /**
     * Relieves context pressure from this turn's own rounds, leaving the prior-session prefix and the
     * most recent [keepRecentRounds] rounds untouched. First elides old tool results (no LLM call,
     * when the mode allows); only if nothing was left to elide does it summarise, folding the older
     * rounds into the turn's user message (never a mid-list SYSTEM message, which strict chat
     * templates reject). Returns false when there is nothing left to compact (already at the floor) —
     * the caller treats that as context exhaustion.
     *
     * Only ever called between rounds, never mid-round, and rounds are only ever appended whole
     * (ASSISTANT+toolCalls, then its TOOL results), so a cut can never split a tool call from its
     * results.
     */
    suspend fun compactInPlace(
        messages: MutableList<Message>,
        turnStartIndex: Int,
        config: AgentConfig,
        /** This turn's user message as sent before any summary was folded in. */
        turnUserContent: String,
        /** Raw, unelided rounds of the whole turn: the source of the summary's exact facts. */
        rounds: List<PendingEntry>,
        projectedInputTokens: Int,
        triggerTokens: Int,
        keepRecentRounds: Int = COMPACTION_KEEP_RECENT_ROUNDS
    ): Boolean {
        val roundBoundaries = messages.indices
            .filter { i ->
                i >= turnStartIndex &&
                    messages[i].role == MessageRole.ASSISTANT &&
                    messages[i].toolCalls != null
            }
        if (roundBoundaries.size <= keepRecentRounds) return elideLargestRelief(messages, turnStartIndex, projectedInputTokens, triggerTokens)

        var projected = projectedInputTokens
        if (compaction.elides) {
            val before = toolChars(messages, turnStartIndex)
            if (Elider.elide(messages, turnStartIndex, keepRecentRounds) > 0) {
                runCatching { onUsage(TokenUsage(0, 0), "elide") }
                // Summarise only if still over: a stub can free little, and elision alone must not thrash.
                val saved = before - toolChars(messages, turnStartIndex)
                projected -= saved / CHARS_PER_TOKEN_ESTIMATE
                if (projected < triggerTokens) {
                    // Landing just under the trigger means the next round trips it again: top up toward 3/4.
                    Elider.elideLargest(messages, turnStartIndex, (projected - triggerTokens * 3 / 4) * CHARS_PER_TOKEN_ESTIMATE)
                    return true
                }
            }
        }

        val cutIndex = roundBoundaries[roundBoundaries.size - keepRecentRounds]
        val toCompact = messages.subList(turnStartIndex, cutIndex).toList()

        // The user message may already carry an earlier summary after the turn's own text: feed it
        // back in and replace it, so repeated compactions merge instead of stacking.
        val userMessage = messages[turnStartIndex - 1]
        val previous = userMessage.content.removePrefix(turnUserContent + SUMMARY_MARKER)
            .takeIf { userMessage.content.startsWith(turnUserContent + SUMMARY_MARKER) }

        val transcript = loopTranscript(previous, toCompact)
        val workingSet = WorkingSet.fromEntries(rounds.mapIndexed { i, r ->
            SessionEntry("r$i", null, r.role, r.content, 0L, r.metadata)
        })
        val summary = summariser.summarise(transcript, workingSet, config.model) {
            runCatching { onUsage(it, "summarise") }
        }
        messages.subList(turnStartIndex, cutIndex).clear()
        // The todo results just cut away carried the model's checklist: keep its latest state in the summary.
        val todos = currentTodos(rounds.mapIndexed { i, r -> SessionEntry("r$i", null, r.role, r.content, 0L, r.metadata) })
            ?.takeIf { it.isNotEmpty() }?.let { "\n\nCurrent todo list:\n" + renderTodos(it) }.orEmpty()
        messages[turnStartIndex - 1] = userMessage.copy(content = turnUserContent + SUMMARY_MARKER + summary + todos)
        // Still over after the summary: stub the largest remaining results too (the summarise already counts).
        val afterSummary = projected - (toCompact.sumOf { it.content.length } - summary.length) / CHARS_PER_TOKEN_ESTIMATE
        if (afterSummary >= triggerTokens) elideLargestRelief(messages, turnStartIndex, afterSummary, triggerTokens)
        return true
    }

    /** Elide modes: when whole rounds can't be cut, stub the largest results (newest round too) instead of giving up. */
    private fun elideLargestRelief(messages: MutableList<Message>, from: Int, projected: Int, triggerTokens: Int): Boolean {
        if (!compaction.elides) return false
        // Aim well under the trigger, or the next round pushes it over again and the turn thrashes.
        val needed = (projected - triggerTokens * 3 / 4) * CHARS_PER_TOKEN_ESTIMATE
        val saved = Elider.elideLargest(messages, from, needed)
        if (projected - saved / CHARS_PER_TOKEN_ESTIMATE >= triggerTokens) return false
        runCatching { onUsage(TokenUsage(0, 0), "elide") }
        return true
    }

    private fun toolChars(messages: List<Message>, from: Int): Int =
        (from until messages.size).sumOf { if (messages[it].role == MessageRole.TOOL) messages[it].content.length else 0 }
}
