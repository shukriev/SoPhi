package dev.sophi.cli

import dev.sophi.core.tools.currentTodos

import dev.sophi.cli.streaming.StreamingTurnPresenter
import dev.sophi.sdk.SophiRuntime
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.TurnInbox
import dev.sophi.core.agent.TurnStopReason
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionIdContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

class TurnController(
    // Per-turn plugin context injection and the BEFORE/AFTER_TURN hook dispatch both live inside
    // SophiRuntime.streamTurn now, including on the interrupt path — this class only renders.
    private val runtime: SophiRuntime,
    private val input: InputSource,
    private val liveRegion: LiveRegion,
    private val onEvent: suspend (TurnEvent) -> Unit = {},
    // Keyboard shortcut that toggles the live region between the spinner+stats view and the
    // raw token stream. Default view is the spinner; press again to switch back.
    private val tokenViewKey: Char = DEFAULT_TOKEN_VIEW_KEY,
    // When a tool call finishes and generation resumes, reset token view back to the spinner
    // rather than carrying the toggle across the tool-call boundary.
    private val autoExitTokenView: Boolean = true,
    /** After each reply, a gray line with its tokens and cost (or tok/s when local); [cloud] picks which. */
    private val usageLine: Boolean = false,
    private val cloud: () -> Boolean = { false },
    /** Reviews the plan a turn recorded, after its reply is shown; null = plan-first isn't shown here. */
    private val planFirst: PlanFirstHost? = null,
    private val statusBar: StatusBar? = null,
    private val octopus: Boolean = false,
    private val output: (String) -> Unit
) {
    private fun printUsage(rounds: List<TurnEvent.RoundUsage>, usdBefore: Double, settled: AgentSession) {
        if (!usageLine) return
        val meter = runtime.costMeter
        val line = turnUsageLine(
            runtime.config.model, rounds, cloud(),
            turnUsd = if (meter.priced(runtime.config.model)) meter.totalUsd - usdBefore else null,
            sessionUsd = meter.totalUsd, maxUsd = meter.maxUsd,
        )
        if (line.isNotEmpty()) output(paint(Role.F, line))
        if (settled.branch().lastOrNull()?.metadata?.get("stopReason") == TurnStopReason.BudgetExceeded.name) output(paint(Role.F, BUDGET_HINT))
    }

    private var draft = ""

    /** The reasoning of the last turn, for Ctrl+O; null when it had none. */
    var lastThinking: String? = null; private set

    /** Text the user typed during the last turn that never reached the model; "" once read. */
    fun takeDraft(): String = draft.also { draft = "" }

    /**
     * `/side`: answers [question] in a throwaway session seeded with [main]'s recent context, then deletes it.
     * [main] gets no turn; only one undo record of the files the side turn changed, as a replay=false entry.
     */
    suspend fun runSide(main: AgentSession, question: String): AgentSession {
        val sessions = runtime.sessionManager
        val side = sessions.create(parentSessionId = main.id)
        sideSeed(main.branch()).forEach { side.append(it.role, it.content, it.metadata) }
        output(paint(Role.F, "side question: SoPhi sees the recent chat, but this is not added to it"))
        try {
            // the side turn's own Changed block would name side-session ids, gone once it is deleted; main's block names the copy
            sideUndoRecord(runTurn(side, question, showChanged = false).branch())?.let { record ->
                val idsBefore = main.branch().map { it.id }.toSet()
                main.append(dev.sophi.core.session.EntryRole.ASSISTANT, "[side question file changes]", record)
                sessions.save(main)
                output(withContext(Dispatchers.IO) { changedBlock(runtime.checkpointStore, main, idsBefore, liveRegion.columns()) }
                    ?: paint(Role.F, "the side question changed files: /undo puts them back"))
            }
        } finally {
            runCatching { sessions.delete(side.id) }
        }
        return main
    }

    suspend fun runTurn(session: AgentSession, userInput: String, showChanged: Boolean = true, brief: Boolean = true): AgentSession {
        val inbox = TurnInbox()
        val editor = SteerEditor(inbox)
        // The draft is taken once coroutineScope returns, i.e. after a cancelled turn has settled:
        // a follow-up cancelled before its loop started is put back in the inbox only then.
        var recorded: dev.sophi.core.dryrun.ChangePlan? = null
        var hinted: List<dev.sophi.core.dryrun.PlanRead> = emptyList()
        val thinking = mutableListOf<String>()
        return coroutineScope {
            var presenter = StreamingTurnPresenter(autoExitTokenView, width = liveRegion::columns, height = liveRegion::rows, octopus = octopus)
            val rounds = mutableListOf<TurnEvent.RoundUsage>()
            val usdBefore = runtime.costMeter.totalUsd
            val todosBefore = currentTodos(session)
            val idsBefore = session.branch().map { it.id }.toSet()

            fun render() {
                val queue = editor.render()
                liveRegion.update(presenter.renderFrame() + if (queue.isEmpty()) "" else "\n" + queue)
            }
            render()

            fun outputReasoningIfAny() {
                presenter.flushThought()?.let(output)
                presenter.reasoningText()?.let { thinking += it }
            }

            // A steer or follow-up starts a new stretch of the reply: settle what streamed so far,
            // print the user's words where they landed in the conversation, then stream afresh.
            fun startSegment(texts: List<String>) {
                liveRegion.clear()
                outputReasoningIfAny()
                presenter.finalText().takeIf { it.isNotEmpty() }?.let { output(replyLines(it)) }
                texts.forEach { output(paint(Role.P, YOU_PROMPT) + " " + it) }
                presenter = StreamingTurnPresenter(autoExitTokenView, thoughtHint = false, width = liveRegion::columns, height = liveRegion::rows, octopus = octopus)
                render()
            }

            // Sole writer to liveRegion while a phase is active: ticks on a fixed cadence instead of
            // once per token, so a fast token stream doesn't repaint the terminal hundreds of times.
            val animationJob = launch {
                while (isActive) {
                    delay(100)
                    if (!presenter.confirmationPending) render()
                }
            }

            // SessionIdContext scopes only this async: it's the branch that calls streamTurn, which
            // is what tools/confirmation policy read the context from — controlKeysDeferred and
            // animationJob never touch it.
            val turnDeferred = async(SessionIdContext(session.id)) {
                try {
                    // What the user types while it runs is theirs, even when the first message (a resume) is not.
                    runtime.streamTurn(session, userInput, inbox, brief = brief, followUpBrief = true) { event ->
                        onEvent(event)
                        statusBar?.let { bar ->
                            when (event) {
                                is TurnEvent.ToolCallStarted -> bar.update { it.runningTool(event.name) }
                                is TurnEvent.ToolCallFinished -> bar.update { it.runningTool(null) }
                                is TurnEvent.RoundUsage -> runtime.contextWindowTokens.takeIf { it > 0 }?.let { window ->
                                    bar.update { it.copy(contextPct = (event.usage.inputTokens.toLong() * 100 / window).toInt(), windowTokens = window) }
                                }
                                else -> Unit
                            }
                        }
                        if (event is TurnEvent.RoundUsage) rounds += event
                        if (event is TurnEvent.PlanReady) recorded = event.plan
                        if (event is TurnEvent.HintedReads) hinted = event.reads
                        when (event) {
                            is TurnEvent.SteerApplied -> startSegment(event.texts)
                            is TurnEvent.FollowUpStarted -> startSegment(listOf(event.text))
                            else -> when (val rendered = presenter.feed(event)) {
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
                    } to null
                } catch (e: Exception) {
                    session to e
                }
            }
            val controlKeysDeferred = async {
                input.awaitControlKeys(tokenViewKey, onToggle = {
                    presenter.toggleTokenView()
                    render()
                }, onKey = {
                    editor.key(it)
                    if (!presenter.confirmationPending) render()
                })
            }

            select<AgentSession> {
                turnDeferred.onAwait { (result, error) ->
                    // Off the main thread, spinner still animating: a slow snapshot shouldn't freeze the terminal. On an error `session` already holds the rounds that ran.
                    val changed = if (!showChanged) null else withContext(Dispatchers.IO) { changedBlock(runtime.checkpointStore, result, idsBefore, liveRegion.columns()) }
                    animationJob.cancel()
                    controlKeysDeferred.cancel()
                    liveRegion.clear()
                    outputReasoningIfAny()
                    if (error != null) {
                        output(replyLines(presenter.finalText()).trimEnd() + " [error: ${error.message}]")
                        changed?.let(output)
                        session
                    } else {
                        output(presenter.finalText().let { if (it.isEmpty()) ResponseRenderer.renderText(it) else replyLines(it) })
                        changed?.let(output)
                        printUsage(rounds, usdBefore, result)
                        currentTodos(result)?.takeIf { it != todosBefore }?.let { output(todoLines(it)) }
                        result
                    }
                }
                controlKeysDeferred.onAwait {
                    animationJob.cancel()
                    turnDeferred.cancel()
                    liveRegion.clear()
                    outputReasoningIfAny()
                    // No hook dispatch here: cancelling turnDeferred makes SophiRuntime.streamTurn
                    // settle the turn itself, under NonCancellable, with the partial reply.
                    output(replyLines(presenter.finalText()).trimEnd() + " [interrupted]")
                    printUsage(rounds, usdBefore, session)
                    session
                }
            }
        }.also { settled ->
            draft = editor.takeDraft()
            lastThinking = thinking.joinToString("\n\n").ifEmpty { null }
            // Only now, with the key reader joined: it hands the terminal back as it stops.
            recorded?.let { planFirst?.review(it, settled) }
            if (hinted.isNotEmpty()) output(paint(Role.F, hintedReadsLine(hinted)))
            if (settled.branch().lastOrNull()?.metadata?.get("paused") == "true") output(paint(Role.F, PAUSED_HINT))
        }
    }
}
