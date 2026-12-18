package dev.sophi.cli.goal

import dev.sophi.cli.LiveRegion
import dev.sophi.cli.Role
import dev.sophi.cli.formatDuration
import dev.sophi.cli.modelLine
import dev.sophi.cli.paint
import dev.sophi.cli.ResponseRenderer
import dev.sophi.cli.streaming.StreamingTurnPresenter
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.plan.Plan
import dev.sophi.core.agent.plan.PlanProgressEvent
import dev.sophi.core.agent.plan.StepStatus
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole

/**
 * Consumes one GoalController.run() invocation's output from PlanRunner's two seams: the
 * plan-shaped boundaries on [handle] (onProgress) and the raw per-token stream on
 * [handleTurnEvent] (onEvent). PlanRunner always fires the boundary before the turn events of
 * the step it opens, which is what lets a single presenter be reset per attempt.
 *
 * Owns terminal output and the anchor-session appends (Approach C from the design — steps stay
 * isolated in their own child sessions, but the anchor session gets a structured record so
 * /branch and follow-up turns see the episode). PlanLog is PlanRunner's job, not this class's.
 */
class GoalRenderer(
    private val session: AgentSession,
    approvedPlan: Plan,
    private val liveRegion: LiveRegion,
    private val output: (String) -> Unit,
    private val autoExitTokenView: Boolean,
    private val model: String = "",
    private val now: () -> Long = System::currentTimeMillis,
    private val height: () -> Int = { 40 },
    private val statusBar: dev.sophi.cli.StatusBar? = null,
) {
    var currentPlan: Plan = approvedPlan; private set
    var lastStepOutput: String = ""; private set
    private var presenter = newPresenter()

    // Checklist state: the clock starts with the renderer, which GoalController builds on approval.
    private val startedAt = now()
    private var runningId: String? = null
    private var runningSince = 0L
    private val finishedMs = mutableMapOf<String, Long>()
    private val failed = mutableSetOf<String>()
    private var retryNote: String? = null
    private class Replan(val stepId: String, val index: Int, val reason: String)
    private val replans = mutableListOf<Replan>()

    private fun newPresenter() = StreamingTurnPresenter(autoExitTokenView, thoughtHint = false, width = { liveRegion.columns() - INDENT })

    /** Redraws the live checklist so the spinner and clocks move; a pending question owns the screen, so it waits. */
    fun tick() { if (!presenter.confirmationPending) render() }

    private fun cut(s: String, n: Int) = if (s.length <= n) s else if (n <= 1) s.take(n.coerceAtLeast(0)) else s.take(n - 1) + "…"

    internal fun checklist(spinner: String?): String {
        val w = minOf(liveRegion.columns(), 112).coerceAtLeast(1)
        val steps = currentPlan.steps
        fun isDone(s: dev.sophi.core.agent.plan.PlanStep) = s.id in finishedMs && s.id !in failed || s.status == StepStatus.Done
        val doneCount = steps.count(::isDone)
        val elapsed = formatDuration(now() - startedAt)
        val out = mutableListOf<String>()
        out += paint(Role.P, "Plan") + paint(Role.F, cut(" · $doneCount of ${steps.size}   $elapsed" + if (model.isBlank()) "" else " · $model", w - 4))
        val cells = (w - 4).coerceAtLeast(0)
        val filled = if (steps.isEmpty()) 0 else cells * doneCount / steps.size
        out += "  " + paint(Role.P, "▰".repeat(filled)) + paint(Role.F, "▱".repeat(cells - filled))
        out += ""
        val fold = steps.size > height() - 8
        val digits = steps.size.toString().length
        val replansLeft = replans.toMutableList()
        fun replanRow(r: Replan) = "  " + paint(Role.M, cut("↻     Replanned after step ${r.index}: ${r.reason}", w - 2))
        if (fold && doneCount > 0) out += "  " + paint(Role.OK, "✓") + "  " + "$doneCount step${if (doneCount == 1) "" else "s"} done"
        steps.forEachIndexed { i, step ->
            val running = step.id == runningId
            if (!(fold && isDone(step))) {
                val (mark, dur) = when {
                    running -> paint(Role.P, "◉") to "running · ${formatDuration(now() - runningSince)}"
                    step.id in failed -> paint(Role.DEL, "✗") to finishedMs[step.id]?.let(::formatDuration)
                    isDone(step) -> paint(Role.OK, "✓") to finishedMs[step.id]?.let(::formatDuration)
                    else -> paint(Role.F, "○") to null
                }
                val prefix = "  X  ${(i + 1).toString().padStart(digits)}  "
                var room = w - prefix.length
                val withDur = dur != null && room - dur.length - 2 >= 8
                if (withDur) room -= dur!!.length + 2
                val text = cut(modelLine(step.instruction), room.coerceAtLeast(0))
                val pad = if (withDur) " ".repeat((room - text.length).coerceAtLeast(0) + 2) + paint(Role.F, dur!!) else ""
                out += prefix.replace("X", mark) + text + pad
            }
            if (running) {
                spinner?.takeIf { it.isNotBlank() }?.let { out += " ".repeat(INDENT) + it }
                retryNote?.let { out += " ".repeat(INDENT) + paint(Role.M, cut(it, w - INDENT)) }
            }
            replansLeft.filter { it.stepId == step.id && !(fold && isDone(step)) }.forEach { out += replanRow(it); replansLeft.remove(it) }
        }
        replansLeft.forEach { out += replanRow(it) }
        out += ""
        out += "  " + paint(Role.F, cut("Esc stops the goal", w - 2))
        return out.joinToString("\n")
    }

    fun toggleTokenView() {
        presenter.toggleTokenView()
        render()
    }

    private fun render() = liveRegion.update(checklist(presenter.renderFrame()))

    /** PlanRunner's raw onEvent seam — the tokens and tool calls of whichever step is in flight. */
    fun handleTurnEvent(event: TurnEvent) {
        when (val rendered = presenter.feed(event)) {
            is StreamingTurnPresenter.Rendered.Cleared -> liveRegion.clear()
            is StreamingTurnPresenter.Rendered.Redraw -> render()
            is StreamingTurnPresenter.Rendered.ToolLine -> {
                liveRegion.clear()
                output(rendered.text)
                if (!presenter.confirmationPending) render()
            }
            null -> Unit
        }
    }

    suspend fun handle(event: PlanProgressEvent) {
        when (event) {
            // Never arrives on the /goal path — GoalController supplies the approved initialPlan.
            is PlanProgressEvent.PlanReady -> Unit
            is PlanProgressEvent.StepStarted -> {
                presenter = newPresenter()
                val index = currentPlan.steps.indexOfFirst { it.id == event.step.id } + 1
                runningId = event.step.id; runningSince = now(); retryNote = null
                statusBar?.update { it.copy(activity = dev.sophi.cli.Activity.Running("plan $index of ${currentPlan.steps.size}")) }
                render()
            }
            // Attempt 1 is already shown by StepStarted; only an escalation re-run needs a fresh presenter.
            is PlanProgressEvent.StepAttempt -> if (event.attempt > 1) {
                presenter = newPresenter()
                render()
            }
            is PlanProgressEvent.Escalating -> {
                retryNote = "↑ Retrying with ${event.toModel}: confidence %.2f was below the threshold".format(event.confidence)
                render()
            }
            is PlanProgressEvent.Decomposed ->
                output(paint(Role.M, "  ⤷ [${event.stepId}] expanded into sub-plan ${event.childPlanId} (${event.trigger})"))
            is PlanProgressEvent.StepFinished -> {
                liveRegion.clear()
                presenter.flushThought()?.let(output)
                val text = presenter.finalText()
                lastStepOutput = text
                val done = event.step.status == StepStatus.Done
                if (event.step.id == runningId) {
                    finishedMs[event.step.id] = now() - runningSince
                    runningId = null; retryNote = null
                }
                if (!done) failed += event.step.id
                val index = currentPlan.steps.indexOfFirst { it.id == event.step.id } + 1
                output(paint(Role.F, "step $index · ${modelLine(event.step.instruction)}"))
                if (text.isNotBlank()) output(ResponseRenderer.renderText(text))
                session.append(
                    EntryRole.ASSISTANT,
                    "[step ${event.step.id}] ${event.step.instruction}\n\n$text",
                    mapOf(
                        "replay" to "false", "planId" to currentPlan.id, "stepId" to event.step.id,
                        "planVersion" to event.planVersion.toString(), "status" to event.step.status.name,
                        "confidence" to (event.step.confidence?.toString() ?: "")
                    )
                )
                render()
            }
            is PlanProgressEvent.Replanned -> {
                replans += Replan(event.stepId, currentPlan.steps.indexOfFirst { it.id == event.stepId } + 1, modelLine(event.reason))
                currentPlan = event.plan
                render()
            }
        }
    }

    private companion object { const val INDENT = 8 }
}
