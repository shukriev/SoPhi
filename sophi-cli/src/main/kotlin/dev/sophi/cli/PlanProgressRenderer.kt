package dev.sophi.cli

import dev.sophi.cli.streaming.AnimationTimer
import dev.sophi.cli.streaming.StreamingIndicator
import dev.sophi.cli.streaming.StreamingPhase
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.plan.PlanProgressEvent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.time.Instant

/**
 * Console feedback for /plan: a whole run chains many agentLoop.turn calls (planning, per-step
 * tool rounds, critique, replanning, decomposition) with no single "turn" to hang a spinner off,
 * so this mirrors TurnController's rendering but reset at each step boundary instead of once per
 * turn, plus echoes PlanRunner's step/replan/decomposition boundaries so a long run isn't silent
 * between steps.
 */
class PlanProgressRenderer(
    private val liveRegion: LiveRegion,
    private val output: (String) -> Unit
) {
    private var firstReasoning: Instant? = null
    private var lastReasoning: Instant? = null
    private var tokenCount = 0
    private var reasoningTokenCount = 0
    private var currentPhase: StreamingPhase = StreamingPhase.Generating()
    private var confirmationPending = false
    private var askHeld: MutableList<String>? = null
    private val pendingArgs = mutableMapOf<String, String>()
    private val animationTimer = AnimationTimer()

    suspend fun animate() {
        while (currentCoroutineContext().isActive) {
            delay(100)
            if (!confirmationPending) renderNow()
        }
    }

    fun renderNow() {
        liveRegion.update(StreamingIndicator.renderSpinner(currentPhase, animationTimer.nextFrame(), width = liveRegion.columns()))
    }

    suspend fun onTurnEvent(event: TurnEvent) {
        when (event) {
            is TurnEvent.Token -> {
                tokenCount++
                bumpGeneratingPhase()
            }
            is TurnEvent.ReasoningToken -> {
                val t = Instant.now(); if (firstReasoning == null) firstReasoning = t; lastReasoning = t
                reasoningTokenCount++
                bumpGeneratingPhase()
            }
            is TurnEvent.ConfirmationStarted -> {
                confirmationPending = true
                liveRegion.clear()
            }
            is TurnEvent.ConfirmationFinished -> {
                confirmationPending = false
                renderNow()
            }
            is TurnEvent.ToolCallStarted -> {
                pendingArgs[event.name] = event.argsJson
                currentPhase = StreamingPhase.ExecutingTool(event.name, event.argsJson)
                // ask_user prints its question and reads a typed line: keep the spinner off it
                if (event.name == "ask_user") { confirmationPending = true; askHeld = mutableListOf(); liveRegion.clear() }
            }
            is TurnEvent.ToolCallFinished -> {
                val args = pendingArgs.remove(event.name) ?: ""
                val line = toolRow(event.name, event.argsJson.ifEmpty { args }, event.result, event.isError, event.durationMillis, width = liveRegion.columns())
                // a parallel tool's line waits until the question is answered, so it doesn't print into the typed reply
                if (confirmationPending && askHeld != null && event.name != "ask_user") { askHeld!! += line; return }
                if (event.name == "ask_user") { confirmationPending = false }
                liveRegion.clear()
                (askHeld.orEmpty() + line).forEach { output(it) }
                askHeld = null
                currentPhase = StreamingPhase.Generating(tokenCount, reasoningTokenCount)
            }
            is TurnEvent.SteerApplied, is TurnEvent.FollowUpStarted, is TurnEvent.RoundUsage, is TurnEvent.PlanReady, is TurnEvent.HintedReads, is TurnEvent.ModelFallback, is TurnEvent.PromptLeak -> Unit
        }
    }

    suspend fun onProgress(event: PlanProgressEvent) {
        liveRegion.clear()
        when (event) {
            // /plan echoes the plan in its closing summary instead; announcing it here as well
            // would print the same step list twice for every run.
            is PlanProgressEvent.PlanReady -> Unit
            is PlanProgressEvent.StepStarted -> {
                resetTurnState()
                output(paint(Role.P, "▶ [${event.step.id}] ${event.step.instruction}"))
            }
            // Attempt 1 is already covered by StepStarted; only a re-run is news here.
            is PlanProgressEvent.StepAttempt -> if (event.attempt > 1) {
                resetTurnState()
                output(paint(Role.M, "  ↑ [${event.step.id}] retrying with ${event.model}"))
            }
            is PlanProgressEvent.Escalating ->
                output(paint(Role.M, "  ~ [${event.stepId}] confidence %.2f below threshold — escalating to %s"
                    .format(event.confidence, event.toModel)))
            is PlanProgressEvent.StepFinished -> {
                firstReasoning?.let { output(thoughtLine(java.time.Duration.between(it, lastReasoning ?: it).toMillis() / 1000.0, hint = false)) }
                val confidence = event.step.confidence?.let { " ($it)" } ?: ""
                output(paint(Role.F, "  [${event.step.id}] ${event.step.status}$confidence"))
            }
            is PlanProgressEvent.Replanned ->
                output(paint(Role.M, "↻ replanning [${event.stepId}]: ${event.reason}"))
            is PlanProgressEvent.Decomposed ->
                output(paint(Role.M, "⤷ [${event.stepId}] expanded into sub-plan ${event.childPlanId}"))
        }
    }

    private fun resetTurnState() {
        firstReasoning = null
        lastReasoning = null
        tokenCount = 0
        reasoningTokenCount = 0
        currentPhase = StreamingPhase.Generating()
    }

    private fun bumpGeneratingPhase() {
        val startTime = (currentPhase as? StreamingPhase.Generating)?.startTime ?: Instant.now()
        currentPhase = StreamingPhase.Generating(tokenCount, reasoningTokenCount, startTime)
    }
}
