package dev.sophi.cli.streaming

import dev.sophi.cli.Octopus
import dev.sophi.cli.Role
import dev.sophi.cli.beside
import dev.sophi.cli.paint
import dev.sophi.cli.thoughtLine
import dev.sophi.cli.toolRow
import dev.sophi.core.agent.TurnEvent
import java.time.Duration
import java.time.Instant

/**
 * Extracted from TurnController.runTurn's inline render state so GoalController can drive the
 * identical spinner/token/tool-call rendering per plan step. Behavior-preserving: every branch
 * here matches what TurnController's own `render()`/`when(event)` block did inline before this
 * extraction.
 */
class StreamingTurnPresenter(
    private val autoExitTokenView: Boolean = true,
    private val thoughtHint: Boolean = true,
    private val now: () -> Instant = Instant::now,
    private val width: () -> Int = { 112 },
    private val height: () -> Int = { 40 },
    /** The small octopus left of the spinner, acting out the current phase. */
    private val octopus: Boolean = false,
) {
    // A reasoning stretch runs from its first to its last reasoning token; it closes at the next
    // content token or tool call and prints one collapsed "Thought for" line.
    private var firstReasoning: Instant? = null
    private var lastReasoning: Instant? = null
    private var firstStretch = true
    private val buffer = StringBuilder()
    private val reasoningBuffer = StringBuilder()
    private val pendingArgs = mutableMapOf<String, String>()
    // While ask_user waits for a typed answer, other tools' lines are held so they don't print into it.
    private var asking = false
    private val held = mutableListOf<String>()
    private var tokenCount = 0
    private var reasoningTokenCount = 0
    private var currentPhase: StreamingPhase? = StreamingPhase.Generating(startTime = now())
    private var tokenViewState = TokenViewToggleState()
    private val animationTimer = AnimationTimer()
    var confirmationPending: Boolean = false; private set

    sealed class Rendered {
        object Cleared : Rendered()
        object Redraw : Rendered()
        data class ToolLine(val text: String) : Rendered()
    }

    fun feed(event: TurnEvent): Rendered? = when (event) {
        is TurnEvent.Token -> {
            val thought = flushThought()
            buffer.append(event.text); tokenCount++; bumpGenerating()
            thought?.let { Rendered.ToolLine(it) }
        }
        is TurnEvent.ReasoningToken -> {
            val t = now()
            if (firstReasoning == null) { firstReasoning = t; if (reasoningBuffer.isNotEmpty()) reasoningBuffer.append("\n\n") }
            lastReasoning = t
            reasoningBuffer.append(event.text); reasoningTokenCount++; bumpGenerating(); null
        }
        is TurnEvent.ConfirmationStarted -> {
            confirmationPending = true
            Rendered.Cleared
        }
        is TurnEvent.ConfirmationFinished -> {
            confirmationPending = false
            Rendered.Redraw
        }
        is TurnEvent.ToolCallStarted -> {
            // ask_user prints its question and reads a typed line: keep the spinner off it, as for a confirmation
            if (event.name == "ask_user") { confirmationPending = true; asking = true }
            val thought = flushThought()
            pendingArgs[event.name] = event.argsJson
            currentPhase = StreamingPhase.ExecutingTool(event.name, event.argsJson, startTime = now())
            thought?.let { Rendered.ToolLine(it) } ?: Rendered.Cleared
        }
        is TurnEvent.ToolCallFinished -> {
            val args = pendingArgs.remove(event.name) ?: ""
            val line = toolRow(event.name, event.argsJson.ifEmpty { args }, event.result, event.isError, event.durationMillis, width = width())
            if (asking && event.name != "ask_user") { held += line; null } else {
                if (event.name == "ask_user") { confirmationPending = false; asking = false }
                if (autoExitTokenView) tokenViewState = TokenViewToggleState()
                currentPhase = StreamingPhase.Generating(tokenCount = tokenCount, reasoningTokenCount = reasoningTokenCount, startTime = now())
                Rendered.ToolLine((held + line).joinToString("\n")).also { held.clear() }
            }
        }
        is TurnEvent.ModelFallback -> Rendered.ToolLine(paint(Role.M, "↪ switched to ${event.to}: ${event.from} is unavailable (${event.reason})"))
        is TurnEvent.PromptLeak -> Rendered.ToolLine(paint(Role.M, "⚠ this reply repeats ${event.words} words of SoPhi's instructions word for word"))
        is TurnEvent.SteerApplied, is TurnEvent.FollowUpStarted, is TurnEvent.RoundUsage, is TurnEvent.PlanReady, is TurnEvent.HintedReads -> null
    }

    private fun bumpGenerating() {
        val startTime = (currentPhase as? StreamingPhase.Generating)?.startTime ?: now()
        currentPhase = StreamingPhase.Generating(
            tokenCount = tokenCount, reasoningTokenCount = reasoningTokenCount, startTime = startTime
        )
    }

    fun toggleTokenView() {
        tokenViewState = tokenViewState.toggle()
    }

    fun renderFrame(): String {
        val phase = currentPhase ?: return ""
        return if (tokenViewState.isViewingTokens && phase is StreamingPhase.Generating) {
            TokenStreamFormatter.renderTokenStream(phase, reasoningBuffer.toString(), buffer.toString())
        } else {
            val w = width()
            // one octopus step per 100 ms of the clock, however often the frame is redrawn
            val tick = (Duration.between(born, now()).toMillis() / 100).toInt()
            val art = if (octopus && Octopus.SMALL_WIDTH + 2 + 40 <= w && height() >= 12) Octopus.small(Octopus.moodFor(phase), tick) else emptyList()
            if (art.isEmpty()) StreamingIndicator.renderSpinner(phase, animationTimer.nextFrame(), now(), width = w)
            else beside(art, Octopus.SMALL_WIDTH, listOf(StreamingIndicator.renderSpinner(phase, animationTimer.nextFrame(), now(), width = w - Octopus.SMALL_WIDTH - 2)))
                .joinToString("\n")
        }
    }

    private val born = now()

    fun finalText(): String = buffer.toString()

    /** Closes an open reasoning stretch and returns its thought line, or null when none is open. */
    fun flushThought(): String? {
        val first = firstReasoning ?: return null
        val seconds = java.time.Duration.between(first, lastReasoning ?: first).toMillis() / 1000.0
        firstReasoning = null; lastReasoning = null
        return thoughtLine(seconds, thoughtHint && firstStretch).also { firstStretch = false }
    }

    fun reasoningText(): String? = reasoningBuffer.toString().takeIf { it.isNotEmpty() }
}
