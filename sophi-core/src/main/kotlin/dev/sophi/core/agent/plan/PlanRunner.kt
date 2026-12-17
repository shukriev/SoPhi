package dev.sophi.core.agent.plan

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.system1.Judgments
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.AgentLoop
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.agent.TurnStopReason
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.core.tools.shellProcess
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tree-wide cap on agent turns. Atomic because allowParallelSteps runs steps under
 * async/awaitAll — a per-plan counter would let a two-level tree execute
 * maxStepExecutions^2 turns.
 */
internal class RunBudget(private val max: Int) {
    private val consumed = AtomicInteger(0)
    fun tryConsume(): Boolean = consumed.getAndUpdate { if (it >= max) it else it + 1 } < max
    fun hasRoom(): Boolean = consumed.get() < max
    fun used(): Int = consumed.get()
}

data class PlanRunnerConfig(
    val model: String,
    val maxTokens: Int = 4096,
    val systemPrompt: String? = null,
    val escalationModel: String? = null,
    val escalationThreshold: Double = 0.5,
    val maxReplans: Int = 3,
    val maxStepExecutions: Int = 60,
    val allowParallelSteps: Boolean = false,
    /** 0 keeps plans flat; 2 allows a root plan plus two levels of sub-plans. */
    val maxPlanDepth: Int = 2,
    /** false skips the step critic's LLM call entirely (no escalation-confidence check ever
     *  fires) — a HarnessConfig knob for the tournament (Task 14+), not something any existing
     *  caller sets today. */
    val criticEnabled: Boolean = true
)

/**
 * Sits above AgentLoop exactly where sophi-schedule's GoalRunner used to sit — one
 * agentLoop.turn() call per step, each in its own isolated child session (same isolation
 * pattern as SubagentTool/ADR-007), so steps scheduled to run concurrently never mutate a
 * shared AgentSession.
 */
class PlanRunner(
    private val agentLoop: AgentLoop,
    private val sessionManager: SessionManager,
    private val provider: LLMProvider,
    private val planner: Planner,
    private val critic: StepCritic,
    private val config: PlanRunnerConfig,
    private val judgeModel: String = config.model,
    // stdin closed at once: this waits without a timeout, so a check that reads stdin hung the goal forever.
    private val shellRunner: (String) -> Int = { cmd ->
        shellProcess(cmd).start().also { it.outputStream.close() }.waitFor()
    },
    private val onPlanComplete: suspend (PlanOutcome) -> Unit = {},
    private val planLog: PlanLog? = null,
    private val onEvent: suspend (TurnEvent) -> Unit = {},
    private val onProgress: suspend (PlanProgressEvent) -> Unit = {}
) {
    /**
     * [initialPlan] lets a caller that has already generated (and, for /goal, shown and had the
     * user approve) a plan run *that* plan instead of paying for a second planner.plan() call
     * that could come back different from the one the user said yes to. Replanning still goes
     * through [planner] as usual.
     */
    suspend fun run(
        parentSessionId: String,
        goalPrompt: String,
        stopCondition: StopCondition,
        context: List<String> = emptyList(),
        initialPlan: Plan? = null
    ): PlanOutcome = runPlan(
        parentSessionId = parentSessionId,
        goalPrompt = goalPrompt,
        stopCondition = stopCondition,
        context = context,
        depth = 0,
        parentStepId = null,
        budget = RunBudget(config.maxStepExecutions),
        decompositions = mutableListOf(),
        initialPlan = initialPlan
    )

    private suspend fun runPlan(
        parentSessionId: String,
        goalPrompt: String,
        stopCondition: StopCondition,
        context: List<String>,
        depth: Int,
        parentStepId: String?,
        budget: RunBudget,
        decompositions: MutableList<DecompositionEvent>,
        initialPlan: Plan? = null
    ): PlanOutcome {
        var plan = (initialPlan ?: planner.plan(goalPrompt, context))
            .copy(parentStepId = parentStepId, depth = depth)
            .withUniqueStepIds()
        // Only announce a plan this runner generated: a caller supplying initialPlan has already
        // rendered it, and PlanReady would make it look like a second, different plan.
        if (initialPlan == null) onProgress(PlanProgressEvent.PlanReady(plan))
        planLog?.append(plan)
        val replans = mutableListOf<ReplanEvent>()
        val stepOutputs = mutableMapOf<String, String>()
        var lastOutput = ""

        while (true) {
            val wave = executeReadyWave(plan, parentSessionId, stepOutputs, depth, budget, decompositions)
            plan = wave.plan
            wave.plan.steps.forEach { step -> stepOutputs[step.id]?.let { lastOutput = it } }

            val failedStep = plan.steps.firstOrNull { it.status == StepStatus.Failed }
            val stuck = wave.executedCount == 0 && failedStep == null && plan.steps.any { it.status != StepStatus.Done }

            if (failedStep != null || stuck) {
                if (replans.size >= config.maxReplans || !budget.hasRoom()) {
                    return finish(PlanFinalStatus.Exhausted, lastOutput, plan, replans, decompositions, depth)
                }
                if (failedStep != null && failedStep.childPlanId == null && canDecompose(depth, budget)) {
                    val (stepId, updated) = decomposeStep(
                        failedStep, plan, parentSessionId, stepOutputs, depth, budget, decompositions,
                        DecompositionTrigger.Failure
                    )
                    plan = plan.copy(steps = plan.steps.map { if (it.id == stepId) updated else it })
                    stepOutputs[stepId]?.let { lastOutput = it }
                    continue
                }

                val anchor = failedStep ?: plan.steps.first { it.status != StepStatus.Done }
                val reason = failedStep?.let {
                    if (it.childPlanId == null) "step ${it.id} failed"
                    else "step ${it.id}'s sub-plan (${it.childPlanId}) was exhausted"
                } ?: "no step could make progress (unresolved dependency)"
                plan = planner.replan(plan, anchor.id, reason, context)
                    .copy(parentStepId = parentStepId, depth = depth, reason = reason).withUniqueStepIds()
                planLog?.append(plan)
                replans.add(ReplanEvent(anchor.id, reason, plan.version))
                onProgress(PlanProgressEvent.Replanned(plan, anchor.id, reason))
                continue
            }

            if (plan.steps.any { it.status != StepStatus.Done }) continue

            // Every step's result, not just the last: a final "append to CHANGELOG" step says nothing
            // about the earlier steps, and a judge shown only that could never confirm the whole goal.
            val evidence = plan.steps.mapNotNull { step ->
                stepOutputs[step.id]?.let { "Step ${step.id} (${step.instruction}):\n$it" }
            }.joinToString("\n\n")
            val verdict = checkStopCondition(stopCondition, goalPrompt, evidence)
            if (verdict.met) {
                return finish(PlanFinalStatus.Met, lastOutput, plan, replans, decompositions, depth)
            }
            if (replans.size >= config.maxReplans || !budget.hasRoom()) {
                return finish(PlanFinalStatus.Exhausted, lastOutput, plan, replans, decompositions, depth)
            }
            val anchorId = plan.steps.last().id
            val reason = "stop condition not met after all steps completed" +
                if (verdict.said.isBlank()) "" else "; judge said: \"${verdict.said}\""
            plan = planner.replan(plan, anchorId, reason, context)
                .copy(parentStepId = parentStepId, depth = depth, reason = reason).withUniqueStepIds()
            planLog?.append(plan)
            replans.add(ReplanEvent(anchorId, reason, plan.version))
            onProgress(PlanProgressEvent.Replanned(plan, anchorId, reason))
        }
    }

    /**
     * onPlanComplete is the sophi-learning feedback seam (ADR-018) and must fire exactly once
     * per user-visible run — so sub-plans return their outcome without invoking it.
     */
    private suspend fun finish(
        status: PlanFinalStatus,
        lastOutput: String,
        plan: Plan,
        replans: List<ReplanEvent>,
        decompositions: List<DecompositionEvent>,
        depth: Int
    ): PlanOutcome {
        val outcome = PlanOutcome(
            finalStatus = status, finalOutput = lastOutput, planVersionCount = plan.version,
            totalSteps = plan.steps.size, replans = replans,
            decompositions = decompositions.toList(), planId = plan.id, finalSteps = plan.steps
        )
        if (depth == 0) onPlanComplete(outcome)
        return outcome
    }

    private fun canDecompose(depth: Int, budget: RunBudget): Boolean =
        depth < config.maxPlanDepth && budget.hasRoom()

    /**
     * The single seam both decomposition triggers use. Runs step.instruction as its own plan one
     * level down, in a session parented to this plan's session so the session tree mirrors the
     * plan tree. Always LlmJudged: a root ShellCheck asks "is the whole goal done", which is not
     * the question being asked of one step.
     */
    private suspend fun decomposeStep(
        step: PlanStep, plan: Plan, parentSessionId: String, stepOutputs: MutableMap<String, String>,
        depth: Int, budget: RunBudget, decompositions: MutableList<DecompositionEvent>,
        trigger: DecompositionTrigger
    ): Pair<String, PlanStep> {
        val subSession = sessionManager.create(
            title = "plan:${plan.id}:step:${step.id}:subplan", parentSessionId = parentSessionId
        )
        val outcome = runPlan(
            parentSessionId = subSession.id,
            goalPrompt = step.instruction,
            stopCondition = StopCondition.LlmJudged,
            context = listOf("Parent goal: ${plan.goalPrompt}", "This sub-plan must satisfy: ${step.instruction}"),
            depth = depth + 1,
            parentStepId = step.id,
            budget = budget,
            decompositions = decompositions
        )
        val met = outcome.finalStatus == PlanFinalStatus.Met
        decompositions.add(
            DecompositionEvent(step.id, outcome.planId, outcome.totalSteps, outcome.finalStatus, trigger)
        )
        onProgress(PlanProgressEvent.Decomposed(plan.id, step.id, outcome.planId, trigger))
        stepOutputs[step.id] = outcome.finalOutput
        return step.id to step.copy(
            status = if (met) StepStatus.Done else StepStatus.Failed,
            confidence = if (met) 1.0 else 0.0,
            childPlanId = outcome.planId
        )
    }

    private data class WaveResult(val plan: Plan, val executedCount: Int)

    private suspend fun executeReadyWave(
        plan: Plan, parentSessionId: String, stepOutputs: MutableMap<String, String>,
        depth: Int, budget: RunBudget, decompositions: MutableList<DecompositionEvent>
    ): WaveResult {
        val ready = plan.steps.filter { step ->
            step.status == StepStatus.Pending && step.dependsOn.all { depId ->
                plan.steps.find { it.id == depId }?.status == StepStatus.Done
            }
        }
        if (ready.isEmpty()) return WaveResult(plan, 0)

        val results = if (config.allowParallelSteps) {
            coroutineScope {
                ready.map { step ->
                    async { runStep(step, plan, parentSessionId, stepOutputs, depth, budget, decompositions) }
                }.awaitAll()
            }
        } else {
            ready.map { step -> runStep(step, plan, parentSessionId, stepOutputs, depth, budget, decompositions) }
        }

        val byId = results.toMap()
        val updatedSteps = plan.steps.map { byId[it.id] ?: it }
        return WaveResult(plan.copy(steps = updatedSteps), results.size)
    }

    private suspend fun runStep(
        step: PlanStep, plan: Plan, parentSessionId: String, stepOutputs: MutableMap<String, String>,
        depth: Int, budget: RunBudget, decompositions: MutableList<DecompositionEvent>
    ): Pair<String, PlanStep> {
        onProgress(PlanProgressEvent.StepStarted(plan.id, step, plan.version))
        val result = runStepBody(step, plan, parentSessionId, stepOutputs, depth, budget, decompositions)
        onProgress(PlanProgressEvent.StepFinished(plan.id, result.second, plan.version, stepOutputs.getValue(result.first)))
        return result
    }

    private suspend fun runStepBody(
        step: PlanStep, plan: Plan, parentSessionId: String, stepOutputs: MutableMap<String, String>,
        depth: Int, budget: RunBudget, decompositions: MutableList<DecompositionEvent>
    ): Pair<String, PlanStep> {
        if (step.decompose && step.childPlanId == null && canDecompose(depth, budget)) {
            return decomposeStep(
                step, plan, parentSessionId, stepOutputs, depth, budget, decompositions,
                DecompositionTrigger.Declared
            )
        }

        val instruction = withDependencyContext(step, stepOutputs)
        val execution =
            executeOnce(plan, step, instruction, step.modelOverride ?: config.model, parentSessionId, budget, attempt = 1)
        if (!execution.ok) {
            stepOutputs[step.id] = execution.output
            return step.id to step.copy(status = StepStatus.Failed, confidence = 0.0)
        }
        // A turn cut short by compaction thrashing still returns ok=true (it didn't throw) but
        // its output is truncated mid-work — StepCritic fails OPEN on exactly this shape of
        // malformed output (see StepCritic's doc comment), which would otherwise silently mark
        // an incomplete step Done at full confidence. Decomposing gives the work a fresh
        // per-sub-plan context budget instead of asking an already-fooled critic to judge it.
        if (execution.stopReason == TurnStopReason.CompactionThrashing &&
            step.childPlanId == null && canDecompose(depth, budget)
        ) {
            return decomposeStep(
                step, plan, parentSessionId, stepOutputs, depth, budget, decompositions,
                DecompositionTrigger.Oversized
            )
        }

        var confidence = critic.judge(step, execution.output)
        var finalOutput = execution.output
        var usedModel = step.modelOverride

        if (confidence < config.escalationThreshold && step.modelOverride == null && config.escalationModel != null) {
            onProgress(PlanProgressEvent.Escalating(plan.id, step.id, confidence, config.escalationModel))
            val escalated =
                executeOnce(plan, step, instruction, config.escalationModel, parentSessionId, budget, attempt = 2)
            if (escalated.ok) {
                confidence = critic.judge(step, escalated.output)
                finalOutput = escalated.output
                usedModel = config.escalationModel
            }
        }

        stepOutputs[step.id] = finalOutput
        val status = if (confidence >= config.escalationThreshold) StepStatus.Done else StepStatus.Failed
        return step.id to step.copy(status = status, confidence = confidence, modelOverride = usedModel)
    }

    private fun withDependencyContext(step: PlanStep, stepOutputs: Map<String, String>): String {
        val depContext = step.dependsOn.mapNotNull { depId -> stepOutputs[depId]?.let { "Result of step $depId:\n$it" } }
        return if (depContext.isEmpty()) step.instruction
        else depContext.joinToString("\n\n") + "\n\nNow: ${step.instruction}"
    }

    /** [stopReason] is only ever non-null when [ok] is true — it means the turn returned
     *  normally (didn't throw) but ended early via AgentLoop.finishEarly rather than a genuine
     *  completion. See the doc comment where this is consulted in [runStepBody]. */
    private data class StepExecution(val output: String, val ok: Boolean, val stopReason: TurnStopReason? = null)

    private suspend fun executeOnce(
        plan: Plan, step: PlanStep, instruction: String, model: String, parentSessionId: String,
        budget: RunBudget, attempt: Int
    ): StepExecution {
        if (!budget.tryConsume()) return StepExecution("step execution budget exhausted", ok = false)
        val stepSession = sessionManager.create(title = "plan:${plan.id}:step:${step.id}", parentSessionId = parentSessionId)
        onProgress(PlanProgressEvent.StepAttempt(plan.id, step, plan.version, model, stepSession.id, attempt))
        val agentConfig = AgentConfig(model = model, maxTokens = config.maxTokens, systemPrompt = config.systemPrompt)
        return try {
            val result = agentLoop.turn(stepSession, instruction, agentConfig, onEvent = onEvent)
            val stopReasonName = result.tip?.metadata?.get("stopReason")
            val stopReason = stopReasonName?.let { name -> runCatching { TurnStopReason.valueOf(name) }.getOrNull() }
            StepExecution(result.tip?.content ?: "", ok = true, stopReason = stopReason)
        } catch (e: Exception) {
            StepExecution(e.message ?: "step execution failed", ok = false)
        }
    }

    private suspend fun checkStopCondition(stopCondition: StopCondition, goalPrompt: String, evidence: String): JudgeVerdict =
        when (stopCondition) {
            is StopCondition.LlmJudged -> judge(goalPrompt, evidence)
            is StopCondition.ShellCheck -> {
                val exit = shellRunner(stopCondition.command)
                JudgeVerdict(if (stopCondition.expectExitZero) exit == 0 else exit != 0, "")
            }
        }

    private suspend fun judge(goal: String, stepResults: String): JudgeVerdict {
        val prompt = "Goal: $goal\n\nResults of the plan steps, in order:\n$stepResults\n\n" +
            "Has the goal been fully achieved? Answer with exactly one word: YES or NO."
        val response = provider.complete(
            CompletionRequest(
                messages = listOf(Message(MessageRole.USER, prompt)),
                // Thinking models spend their budget reasoning before the one-word answer: cut off,
                // they return empty content, which reads as NO forever. 8 tokens always starved;
                // live, bonsai-27b used 805 on one short output, so leave generous headroom.
                model = judgeModel, maxTokens = 4096, temperature = 0.0,
                judgment = Judgments.GOAL_JUDGE
            )
        )
        // Local models may put their reasoning inline (`<think>…</think>`, or only the closing tag when the
        // template opened it) or bold the verdict; the answer is what follows the reasoning.
        val verdict = (response as? LLMResponse.Text)?.content?.substringAfterLast("</think>") ?: return JudgeVerdict(false, "")
        return JudgeVerdict(
            verdict.trim().trimStart('*', '`', '"', '\'').uppercase().startsWith("YES"),
            verdict.trim().replace(Regex("\\s+"), " ").take(160)
        )
    }
}

/** [said] is the judge's own words, so a replan can tell the planner what was missing. */
private data class JudgeVerdict(val met: Boolean, val said: String)

/**
 * The one construction path for a PlanRunner outside sophi-schedule. Both entry points
 * (DecomposeGoalTool and the CLI's /plan) call this so their wiring cannot drift apart.
 * ScheduleEngine deliberately keeps its own inline construction — it already builds a scoped
 * registry and a DENY_ALL policy for other reasons.
 */
fun buildPlanRunner(
    provider: LLMProvider,
    registry: ToolRegistry,
    sessionManager: SessionManager,
    config: PlanRunnerConfig,
    /** Total context window of `config.model`, in tokens — see AgentLoop.contextWindowTokens. */
    contextWindowTokens: Int,
    confirmationPolicy: ConfirmationPolicy = ConfirmationPolicy.ALLOW_ALL,
    grants: Set<String> = emptySet(),
    planLog: PlanLog? = null,
    contextProvider: suspend (String) -> List<String> = { emptyList() },
    onPlanComplete: suspend (PlanOutcome) -> Unit = {},
    onEvent: suspend (TurnEvent) -> Unit = {},
    onProgress: suspend (PlanProgressEvent) -> Unit = {},
    audit: dev.sophi.core.audit.AuditSink? = null,
    permissions: dev.sophi.core.permissions.PermissionRules? = null
): PlanRunner {
    val loop = AgentLoop(
        provider, registry, sessionManager,
        confirmationPolicy = confirmationPolicy, grants = grants,
        contextWindowTokens = contextWindowTokens, audit = audit, permissions = permissions
    )
    return PlanRunner(
        agentLoop = loop,
        sessionManager = sessionManager,
        provider = provider,
        planner = LlmPlanner(provider, config.model, contextProvider = contextProvider),
        critic = if (config.criticEnabled) LlmStepCritic(provider, config.model) else StepCritic.ALWAYS_FULL_CONFIDENCE,
        config = config,
        onPlanComplete = onPlanComplete,
        planLog = planLog,
        onEvent = onEvent,
        onProgress = onProgress
    )
}
