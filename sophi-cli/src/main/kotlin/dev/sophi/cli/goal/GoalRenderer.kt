package dev.sophi.cli.goal

import dev.sophi.cli.LiveRegion
import dev.sophi.cli.Role
import dev.sophi.cli.formatDuration
import dev.sophi.cli.modelLine
import dev.sophi.cli.paint
import dev.sophi.cli.plainWidth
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
    /** False for a piped run: no live checklist, so a replan is also printed once to scrollback. */
    private val interactive: Boolean = true,
    /** The runtime's secret mask, applied to a step's text before it reaches scrollback. */
    private val mask: (String) -> String = { it },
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
    private var stoppedId: String? = null
    private class Replan(val stepId: String, val index: Int, val reason: String)
    private val replans = mutableListOf<Replan>()

    private fun newPresenter() = StreamingTurnPresenter(autoExitTokenView, thoughtHint = false, width = liveRegion::columns)

    /** Redraws the live checklist so the spinner and clocks move; a pending question owns the screen, so it waits. */
    @Synchronized fun tick() { if (!presenter.confirmationPending) render() }

    private fun cut(s: String, n: Int) = if (s.length <= n) s else if (n <= 0) "" else s.take(n - 1) + "…"

    /** Cuts to [n] visible columns; colour codes and DSL role marks count as zero and a cut ANSI line is reset. */
    private fun cutVisible(line: String, n: Int): String {
        if (plainWidth(line) <= n) return line
        val sb = StringBuilder(); var seen = 0; var i = 0
        while (i < line.length) {
            val m = MARK.matchAt(line, i)
            if (m != null) { sb.append(m.value); i += m.value.length; continue }
            if (seen == n) { i++; continue }
            sb.append(line[i]); seen++; i++
        }
        return if (sb.contains('\u001b')) sb.append("\u001b[0m").toString() else sb.toString()
    }

    /** [final] is the scrollback copy: no hint, and a step still running was interrupted. */
    internal fun checklist(spinner: String?, final: Boolean = false): String {
        val cap = (height() - 2).coerceAtLeast(0)
        var rows = build(spinner, final, foldReplans = false)
        // Old replans fold into a count first; whatever still overflows is trimmed row by row, least important first.
        if (rows.size > cap && replans.size > 1) rows = build(spinner, final, foldReplans = true)
        val kept = rows.toMutableList()
        while (kept.size > cap) {
            val kind = DROP_ORDER.firstOrNull { k -> kept.any { it.k == k } } ?: break
            val victims = kept.indices.filter { kept[it].k == kind }
            // Step rows go farthest-from-the-running-step first; everything else from the bottom up.
            val run = kept.indexOfFirst { it.k == RUN }
            val at = if (kind == STEP && run >= 0) victims.maxBy { kotlin.math.abs(it - run) } else victims.last()
            kept.removeAt(at)
            // The replan rows go as a group: its "↻ N replans" count row sits right above the latest replan and means nothing alone.
            if (kind == REPLAN && at > 0 && kept[at - 1].k == COUNT) kept.removeAt(at - 1)
        }
        val w = minOf(liveRegion.columns(), 112).coerceAtLeast(1)
        return kept.joinToString("\n") { cutVisible(it.s, w) }
    }

    /** One checklist row and what it is, so a too-tall checklist can drop the least important rows first. */
    private class Ln(val s: String, val k: Int)

    private fun build(spinner: String?, final: Boolean, foldReplans: Boolean): List<Ln> {
        val w = minOf(liveRegion.columns(), 112).coerceAtLeast(1)
        val steps = currentPlan.steps
        fun isDone(s: dev.sophi.core.agent.plan.PlanStep) = s.id in finishedMs && s.id !in failed || s.status == StepStatus.Done
        val doneCount = steps.count(::isDone)
        val elapsed = formatDuration(now() - startedAt)
        val head0 = mutableListOf<Ln>()
        val hasRun = steps.any { it.id == runningId } && !final
        head0 += Ln(paint(Role.P, "Plan") + paint(Role.F, cut(" · $doneCount of ${steps.size}   $elapsed" + if (model.isBlank()) "" else " · $model", w - 4)), if (hasRun) HEADER else RUN)
        val cells = (w - 4).coerceAtLeast(0)
        val filled = if (steps.isEmpty()) 0 else cells * doneCount / steps.size
        head0 += Ln("  " + paint(Role.P, "▰".repeat(filled)) + paint(Role.F, "▱".repeat(cells - filled)), BAR)
        val hint = Ln("  " + paint(Role.F, cut("Esc stops the goal", w - 2)), HINT)

        // One block per step (its row, spinner, note and replan rows), so a window never splits a step from its notes.
        class Block(val lines: List<Ln>, val steps: Int, val running: Boolean)
        val fold = steps.size > height() - 8
        val digits = steps.size.toString().length
        val shownReplans = if (foldReplans) replans.takeLast(1) else replans
        val replansLeft = shownReplans.toMutableList()
        // The folded count sits right above the one replan still shown, so the window never separates them.
        val countRow = "  " + paint(Role.M, cut("↻  ${replans.size - 1} replan${if (replans.size == 2) "" else "s"}", w - 2))
        fun replanRow(r: Replan) = listOfNotNull(if (foldReplans) Ln(countRow, COUNT) else null,
            Ln("  " + paint(Role.M, cut("↻     Replanned after step ${r.index}: ${r.reason}", w - 2)), REPLAN))
        val blocks = mutableListOf<Block>()
        if (fold && doneCount > 0) blocks += Block(listOf(Ln("  " + paint(Role.OK, "✓") + "  " + "$doneCount step${if (doneCount == 1) "" else "s"} done", STEP)), 0, false)
        steps.forEachIndexed { i, step ->
            val running = step.id == runningId
            val lines = mutableListOf<Ln>()
            if (!(fold && isDone(step))) {
                val (mark, dur) = when {
                    step.id == stoppedId || (running && final) -> paint(Role.F, "○") to "stopped"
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
                lines += Ln(prefix.replace("X", mark) + text + pad, if (running && !final) RUN else STEP)
                if (running && !final) {
                    // A token-view frame has several lines; keep as many as leave room for the rest of the chrome.
                    val maxSpin = (height() - 2 - 3 - 1 - 2 - (if (retryNote != null) 1 else 0)).coerceAtLeast(1)
                    spinner?.takeIf { it.isNotBlank() }?.lines()?.take(maxSpin)?.forEachIndexed { n, l -> lines += Ln(" ".repeat(INDENT) + cutVisible(l, w - INDENT), if (n == 0) SPIN else SPINX) }
                    retryNote?.let { lines += Ln(" ".repeat(INDENT) + paint(Role.M, cut(it, w - INDENT)), NOTE) }
                }
            }
            replansLeft.filter { it.stepId == step.id && !(fold && isDone(step)) }.forEach { lines += replanRow(it); replansLeft.remove(it) }
            if (lines.isNotEmpty()) blocks += Block(lines, if (fold && isDone(step)) 0 else 1, running && !final)
        }
        if (replansLeft.isNotEmpty()) blocks += Block(replansLeft.flatMap { replanRow(it) }, 0, false)

        // Never taller than the terminal, or the live region's cursor-up clamps and redraws leak into scrollback.
        // The blank separators are the first thing to go when even the running step with its notes does not fit.
        var head: List<Ln> = head0; var tail = if (final) emptyList() else listOf(Ln("", BLANK), hint)
        head = head + Ln("", BLANK)
        var room = height() - 2 - head.size - tail.size
        fun more(n: Int) = Ln("  " + paint(Role.F, cut("…  $n more", w - 2)), MORE)
        var lo = blocks.indexOfFirst { it.running }.coerceAtLeast(0)
        var hi = lo
        fun minimal(): Int = if (blocks.isEmpty()) 0 else blocks[lo].lines.size +
            (if ((0 until lo).sumOf { blocks[it].steps } > 0) 1 else 0) + (if ((lo + 1 until blocks.size).sumOf { blocks[it].steps } > 0) 1 else 0)
        if (blocks.sumOf { it.lines.size } > room && minimal() > room) { head = head0; tail = tail.filter { it.k != BLANK }; room = height() - 2 - head.size - tail.size }
        if (blocks.isNotEmpty() && blocks.sumOf { it.lines.size } > room) {
            fun cost(l: Int, h: Int): Int =
                (l..h).sumOf { blocks[it].lines.size } +
                    (if ((0 until l).sumOf { blocks[it].steps } > 0) 1 else 0) +
                    (if ((h + 1 until blocks.size).sumOf { blocks[it].steps } > 0) 1 else 0)
            var grew = true
            while (grew) {
                grew = false
                if (hi + 1 < blocks.size && cost(lo, hi + 1) <= room) { hi++; grew = true }
                if (lo > 0 && cost(lo - 1, hi) <= room) { lo--; grew = true }
            }
        } else { lo = 0; hi = blocks.size - 1 }
        val out = head.toMutableList()
        val above = (0 until lo).sumOf { blocks[it].steps }
        val below = (hi + 1 until blocks.size).sumOf { blocks[it].steps }
        if (above > 0) out += more(above)
        if (blocks.isNotEmpty()) for (i in lo..hi) out += blocks[i].lines
        if (below > 0) out += more(below)
        out += tail
        return out
    }

    /** Esc is about to cancel the run: the step in flight is shown as stopped, not failed, and the cancellation's own events change nothing. */
    @Synchronized fun interrupt() { stoppedId = runningId }

    @Synchronized fun toggleTokenView() {
        presenter.toggleTokenView()
        render()
    }

    @Synchronized private fun render() = liveRegion.update(checklist(presenter.renderFrame()))

    /** PlanRunner's raw onEvent seam — the tokens and tool calls of whichever step is in flight. */
    @Synchronized fun handleTurnEvent(event: TurnEvent) {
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

    // No suspension point inside, so the lock never spans a suspend: the ticker and the event seams cannot interleave a clear/print/redraw.
    suspend fun handle(event: PlanProgressEvent) {
        synchronized(this) { handleLocked(event) }
    }

    private fun handleLocked(event: PlanProgressEvent) {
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
                retryNote = "↑ Retrying with ${modelLine(event.toModel)}: confidence %.2f was below the threshold".format(event.confidence)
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
                if (event.step.id == stoppedId) { runningId = null; retryNote = null }
                else if (event.step.id == runningId) {
                    finishedMs[event.step.id] = now() - runningSince
                    runningId = null; retryNote = null
                }
                if (!done && event.step.id != stoppedId) failed += event.step.id
                val index = currentPlan.steps.indexOfFirst { it.id == event.step.id } + 1
                // Piped runs have no live checklist: this line is where a step's outcome shows.
                val title = "step $index · ${modelLine(mask(event.step.instruction))}"
                output(when {
                    event.step.id == stoppedId -> paint(Role.F, title)
                    done -> paint(Role.OK, "✓") + " " + paint(Role.F, title)
                    else -> paint(Role.DEL, "✗") + " " + paint(Role.F, title + " failed")
                })
                if (text.isNotBlank()) output(ResponseRenderer.renderText(mask(text)))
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
                if (stoppedId == null) {
                    val r = Replan(event.stepId, currentPlan.steps.indexOfFirst { it.id == event.stepId } + 1, modelLine(event.reason))
                    replans += r
                    if (!interactive) { liveRegion.clear(); output(paint(Role.M, "↻ Replanned after step ${r.index}: ${r.reason}")) } // a log has no live checklist
                }
                currentPlan = event.plan
                render()
            }
        }
    }

    private companion object {
        const val INDENT = 8
        // Row kinds, and the order a too-tall checklist drops them in: the header and the running step go last.
        const val HEADER = 0; const val RUN = 1; const val STEP = 2; const val HINT = 3; const val SPIN = 4; const val BAR = 5
        const val BLANK = 6; const val MORE = 7; const val REPLAN = 8; const val SPINX = 9; const val NOTE = 10; const val COUNT = 11
        val DROP_ORDER = listOf(NOTE, SPINX, REPLAN, COUNT, MORE, BLANK, BAR, SPIN, HINT, STEP, HEADER, RUN)
        val MARK = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]|\uE000[a-z]*\uE001|\uE002")
    }
}
