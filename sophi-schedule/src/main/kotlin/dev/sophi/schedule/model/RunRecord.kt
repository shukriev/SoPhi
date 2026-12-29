package dev.sophi.schedule.model

import kotlinx.serialization.Serializable

@Serializable
data class RunRecord(
    val taskId: String,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val outcome: RunOutcome,
    val summary: String,
    /**
     * How many times the run replanned, or null when the run had no plan at all (a Recurring
     * task, or a goal run that died before producing an outcome). Null and 0 mean different
     * things and must stay distinguishable: 0 says "a plan ran and never needed replanning",
     * which is the reading a probation review of TreePlanner's replan search depends on.
     */
    val replans: Int? = null,
    /**
     * How many steps were expanded into sub-plans (ADR-020), same null convention. Paired with
     * [replans] because a failed step decomposes BEFORE it replans, so the two counts together
     * are what separate "the search ran" from "decomposition intercepted the failure".
     */
    val decompositions: Int? = null,
    /**
     * The AgentSession this run produced, or null when no session was ever created — a run
     * skipped by a pre-execution guard (wall-clock budget, an unresolved subagentType) fails
     * before session creation. Needed to trace a run's outcome back to its tool-round trajectory
     * (ADR-009) and any lessons recalled during it.
     */
    val sessionId: String? = null,
    /**
     * The PlanOutcome.planId this run's PlanRunner produced, or null when the run had no plan at
     * all (Recurring mode, or a Goal run that died before a plan was ever generated). Needed to
     * look the run's plan history back up via PlanLog.
     */
    val planId: String? = null,
    /** The change plan this run left waiting for the user's approval (plan-first), or null when it left none. */
    val pendingPlanId: String? = null,
    /** What a check run saw; null for every other run. */
    val check: CheckReading? = null,
    val tokens: Long? = null,
    val costUsd: Double? = null,
    /** The queries of this run's tool_search calls that found no tool. */
    val toolSearchMisses: List<String> = emptyList(),
    /** True when the run's last tool call was a tool_search: it stopped right after looking for a tool. */
    val endedAfterSearch: Boolean = false,
)
