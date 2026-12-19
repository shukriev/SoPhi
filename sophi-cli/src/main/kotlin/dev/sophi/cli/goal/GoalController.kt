package dev.sophi.cli.goal

import dev.sophi.cli.InputSource
import dev.sophi.cli.LiveRegion
import dev.sophi.cli.Option
import dev.sophi.cli.Role
import dev.sophi.cli.asking
import dev.sophi.cli.needsYou
import dev.sophi.cli.paint
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.plan.PlanLog
import dev.sophi.core.session.AgentSession
import dev.sophi.sdk.GoalResult
import dev.sophi.sdk.GoalStatus
import dev.sophi.sdk.SophiRuntime
import dev.sophi.sdk.runGoal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select

/** /goal in the REPL: shows the plan, asks, renders the run and lets ESC stop it. The run itself is [runGoal]. */
class GoalController(
    private val runtime: SophiRuntime,
    private val planLog: PlanLog,
    private val input: InputSource,
    private val liveRegion: LiveRegion,
    private val interactive: Boolean,
    private val tokenViewKey: Char,
    private val autoExitTokenView: Boolean,
    /** Stronger model a low-confidence step escalates to; null = none. */
    private val escalationModel: String? = null,
    /** Mirrored out to a connected companion, exactly as TurnController does for a chat turn. */
    private val onEvent: suspend (TurnEvent) -> Unit = {},
    /** Reviews the goal's recorded outside changes when it ends; null = plan-first off. */
    private val planFirst: dev.sophi.cli.PlanFirstHost? = null,
    private val statusBar: dev.sophi.cli.StatusBar? = null,
    private val output: (String) -> Unit
) {
    suspend fun run(session: AgentSession, rawInput: String?): GoalRunResult {
        val args = GoalArgs.parse(rawInput).getOrElse {
            output(it.message ?: GoalArgs.USAGE)
            return GoalRunResult.Declined(session)
        }

        val idsBefore = session.branch().map { it.id }.toSet()
        output("Planning…")
        lateinit var renderer: GoalRenderer
        val approved = CompletableDeferred<Unit>()
        suspend fun approve(plan: dev.sophi.core.agent.plan.Plan): Boolean {
            val steps = plan.steps.mapIndexed { i, step ->
                val dep = if (step.dependsOn.isEmpty()) "" else "  " + paint(Role.F, "(after ${step.dependsOn.joinToString(", ")})")
                "${i + 1}  ${step.instruction}$dep"
            }
            val stop = paint(Role.F, args.check?.let { "Stop condition: shell check `$it` (expect exit 0)" } ?: "Stop condition: LLM-judged")
            // Non-interactive runs auto-approve: show the plan, ask nothing.
            output(needsYou("Plan ${plan.id} · ${plan.steps.size} steps", steps + stop,
                if (interactive) listOf(Option('A', "Run"), Option('B', "Cancel")) else emptyList(),
                if (interactive) "Type A to run · anything else cancels" else ""))
            val yes = !interactive || statusBar.asking("plan", restore = true) { input.readLine() }?.trim()?.lowercase() in setOf("a", "y", "yes")
            if (!yes) { output("Cancelled."); return false }
            renderer = GoalRenderer(session, plan, liveRegion, output, autoExitTokenView,
                model = runtime.config.model, height = { liveRegion.rows() }, statusBar = statusBar,
                interactive = interactive, mask = runtime::maskSecrets)
            approved.complete(Unit)
            return true
        }

        // Two seams, one renderer: onProgress carries the plan-shaped boundaries, onEvent the raw
        // token stream of whichever step is in flight. PlanRunner fires the boundary first, so the
        // renderer has already reset its presenter before the first token of a step arrives.
        // ESC listens only once the plan is approved, so it never competes with the y/N prompt.
        val result: GoalResult? = try { coroutineScope {
            val runDeferred = async {
                runtime.runGoal(
                    session, args.task, args.check, planLog, escalationModel, ::approve,
                    onProgress = { renderer.handle(it) },
                    onEvent = { onEvent(it); renderer.handleTurnEvent(it) },
                )
            }
            val escDeferred = async {
                approved.await()
                input.awaitControlKeys(tokenViewKey, onToggle = { renderer.toggleTokenView() })
            }
            // Redraws the checklist so its spinner and clocks move between events.
            val ticker = async {
                approved.await()
                while (true) { delay(100); renderer.tick() }
            }
            select {
                runDeferred.onAwait { r -> escDeferred.cancel(); ticker.cancel(); r }
                // runGoal records the interruption before its cancellation finishes; coroutineScope waits for it.
                escDeferred.onAwait { renderer.interrupt(); runDeferred.cancel(); ticker.cancel(); null }
            }
        } } finally {
            // The live region goes even when the run throws; the final checklist stays in scrollback once, piped runs too (it is their only outcome summary).
            if (approved.isCompleted) { liveRegion.clear(); output(renderer.checklist(null, final = true)); dev.sophi.cli.changedBlock(runtime.checkpointStore, session, idsBefore, liveRegion.columns())?.let(output) }
        }

        when {
            result == null -> Unit
            result.status == GoalStatus.Declined -> return GoalRunResult.Declined(session)
            result.status == GoalStatus.Failed && !approved.isCompleted -> {
                output("goal: planning failed — ${result.error?.message}")
                return GoalRunResult.Declined(session)
            }
            result.error is dev.sophi.ai.api.BudgetExceededException -> output(dev.sophi.cli.BUDGET_HINT)
            result.status == GoalStatus.Failed -> output("goal: failed — ${result.error?.message ?: "see the checklist above"}")
        }
        // After the goal's own summary, so the replay note is the session's newest entry.
        result?.changePlan?.let { planFirst?.review(it, session) }
        return GoalRunResult.Ran(session)
    }
}
