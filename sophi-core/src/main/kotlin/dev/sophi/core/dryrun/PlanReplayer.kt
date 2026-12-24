package dev.sophi.core.dryrun

import dev.sophi.core.audit.AuditSink
import dev.sophi.core.audit.auditEntry
import dev.sophi.core.audit.recordQuietly
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.runbook.fillStepRefs
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.core.tools.callEffects
import dev.sophi.core.tools.isToolError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class PlanNotRunnableException(message: String) : Exception(message)

/**
 * Runs an approved plan's steps exactly — same tools, same arguments, in order — with no model in the loop.
 * Stops at the first failed step. The plan file is saved after every step, so a crash or a stop leaves a record.
 */
class PlanReplayer(
    private val registry: ToolRegistry,
    private val store: ChangePlanStore,
    private val audit: AuditSink? = null,
    /**
     * Called once before the first step whose tool has reach LOCAL (EVERY mode), so /undo covers replayed local edits.
     * Returns the checkpoint id (or null when none was taken), kept on the plan as [ChangePlan.checkpoint].
     */
    private val checkpoint: (suspend () -> String?)? = null,
    /** Judges a runbook step's args once {{sN}} values are filled in. Null = no rules configured: the re-check is skipped (fails open). */
    private val rules: PermissionRules? = null,
) {
    suspend fun run(plan: ChangePlan, onStep: suspend (StepResult) -> Unit = {}): ChangePlan {
        val steps = plan.approvedSteps()
        val results = mutableListOf<StepResult>()
        // Check and mark RUNNING under the plan's lock: two processes can't both start it.
        var state = (store.startLock(plan.id) ?: throw PlanNotRunnableException("This plan is starting elsewhere right now")).use {
            val current = store.get(plan.id) ?: plan
            if (current.status != PlanStatus.APPROVED || plan.status != PlanStatus.APPROVED) throw PlanNotRunnableException("This plan wasn't approved")
            if (plan.approvedHash != plan.stepsHash() || current.approvedHash != plan.approvedHash) {
                throw PlanNotRunnableException("This plan changed after it was approved")
            }
            // Checked before anything runs, so a plan opened where its servers aren't connected stays approved for later.
            steps.map { it.tool }.distinct().filter { registry.getOrNull(it) == null }.takeIf { it.isNotEmpty() }?.let {
                throw PlanNotRunnableException("This plan needs tools that aren't connected here: ${it.joinToString(", ")}")
            }
            plan.copy(status = PlanStatus.RUNNING, results = emptyList(), checkpoint = null).also(store::save)
        }
        fun finish(status: PlanStatus): ChangePlan {
            val rest = steps.drop(results.size).map { StepResult(it.n, "not-run", "") }
            return state.copy(status = status, results = results + rest).also(store::save)
        }
        var checkpointed = false
        val okResults = HashMap<Int, String>()
        try {
            for (planned in steps) {
                val tool = registry.getOrNull(planned.tool)
                // A runbook plan's {{sN.path}} placeholders are filled from earlier results; the hash stays over the approved text.
                val (step, failure, outcome) = if (plan.runbook != null && "{{" in planned.args) fillAndJudge(planned, tool, okResults)
                    else Triple(planned, null, "error")
                if (!checkpointed && failure == null && tool?.reach(step.args) == Reach.LOCAL && checkpoint != null) {
                    checkpointed = true
                    checkpoint.invoke()?.let { state = state.copy(checkpoint = it).also(store::save) }
                }
                val start = System.currentTimeMillis()
                val result = if (failure != null) failure else if (tool == null) "Error: Tool '${step.tool}' not found" else try {
                    tool.execute(step.args)
                } catch (e: CancellationException) {
                    // Stopped mid-call: the request may already have reached the other system.
                    results += StepResult(step.n, "cancelled", "Stopped while running; it may have run")
                    audit?.recordQuietly {
                        auditEntry(plan.actor, plan.tenant, plan.sessionId, step.tool, step.risk, step.args, "plan",
                            "cancelled", "", start, plan = "${plan.id}#${step.n}")
                    }
                    throw e
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
                val ok = failure == null && !isToolError(result)
                if (ok) okResults[step.n] = result
                audit?.recordQuietly {
                    auditEntry(plan.actor, plan.tenant, plan.sessionId, step.tool, step.risk, step.args, "plan",
                        if (ok) "ok" else if (failure != null) outcome else "error", result, start, plan = "${plan.id}#${step.n}")
                }
                val r = StepResult(step.n, if (ok) "ok" else "error", result)
                results += r
                state = state.copy(results = results.toList()).also(store::save)
                onStep(r)
                if (!ok) return finish(PlanStatus.FAILED)
            }
            return finish(PlanStatus.DONE)
        } catch (e: CancellationException) {
            withContext(NonCancellable) { finish(PlanStatus.CANCELLED) }
            throw e
        }
    }

    /** The step with its args filled, or an error line and the audit outcome ("unfilled", "denied") when it can't run. */
    private fun fillAndJudge(step: PlanStep, tool: Tool?, okResults: Map<Int, String>): Triple<PlanStep, String?, String> {
        val filled = try { fillStepRefs(step.args, okResults) } catch (e: Exception) { return Triple(step, "Error: ${e.message}", "unfilled") }
        val denied = tool != null && rules?.decide(tool.name, runCatching { tool.permissionSubjects(filled) }.getOrNull(),
            tool.callEffects(filled), unattended = false) == Effect.DENY
        return Triple(step.copy(args = filled), "Error: step ${step.n} is denied by a permission rule".takeIf { denied }, "denied")
    }
}
