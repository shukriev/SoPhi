package dev.sophi.core.dryrun

import dev.sophi.core.audit.LOCAL_ACTOR
import dev.sophi.core.tools.RiskLevel
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Present in a turn's coroutine context = the turn is plan-first: the agent loop records the changes [mode] covers
 * instead of running them, and notes the lookups that ran. Nested loops (subagents, decompose_goal) inherit it.
 */
class PlanRecorder(val mode: PlanFirst, val trustReadOnlyHints: Boolean = true) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PlanRecorder>

    /** The id the plan will have, known up front so a held call's audit entry can name its step. */
    val planId: String = "plan_" + UUID.randomUUID()
    private val lock = Any()
    private val _steps = mutableListOf<PlanStep>()
    private val _reads = mutableListOf<PlanRead>()

    private var _runbook: String? = null
    /** The runbook this turn's plan is, set once by [recordRunbook]; a runbook plan holds only that runbook's steps. */
    val runbook: String? get() = synchronized(lock) { _runbook }
    private val _notes = mutableListOf<String>()

    val steps: List<PlanStep> get() = synchronized(lock) { _steps.toList() }
    val reads: List<PlanRead> get() = synchronized(lock) { _reads.toList() }

    /**
     * Records a change and returns its step number, from 1. The same call again (a /goal replan or escalation
     * re-running a step) returns the step it already has, so a plan never holds one change twice.
     */
    fun record(tool: String, args: String, risk: RiskLevel, allowedByRule: Boolean): Int = synchronized(lock) {
        check(_runbook == null) { "this plan is runbook $_runbook; changes can't be added to it" }
        _steps.firstOrNull { it.tool == tool && it.args == args }?.let { return it.n }
        val n = _steps.size + 1
        _steps += PlanStep(n, tool, args, risk, allowedByRule)
        n
    }

    /** Records a whole runbook run: its steps (keeping their numbers) and notes. Once per plan, and only on an empty one. */
    fun recordRunbook(runbook: String, steps: List<PlanStep>, notes: List<String>) = synchronized(lock) {
        check(_runbook == null) { "this plan is already runbook $_runbook" }
        check(_steps.isEmpty()) { "this plan already has changes; a runbook plan holds only the runbook" }
        _runbook = runbook
        _steps += steps
        _notes += notes
    }

    fun read(tool: String, args: String, result: String, viaHint: Boolean) = synchronized(lock) {
        _reads += PlanRead(tool, args, result, viaHint)
    }

    fun toPlan(task: String, sessionId: String, actor: String = LOCAL_ACTOR, tenant: String? = null): ChangePlan =
        synchronized(lock) {
        ChangePlan(planId, System.currentTimeMillis(), task, sessionId, actor, tenant, _reads.toList(), _steps.toList(), runbook = _runbook, notes = _notes.toList())
    }
}
