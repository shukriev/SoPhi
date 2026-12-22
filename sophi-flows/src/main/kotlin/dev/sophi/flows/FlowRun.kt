package dev.sophi.flows

import dev.sophi.artifacts.kinds.Step
import kotlinx.serialization.Serializable

@Serializable
enum class RunStatus { RUNNING, WAITING_FOR_YOU, WAITING_FOR_TIME, DONE, FAILED, STOPPED;
    val finished get() = this == DONE || this == FAILED || this == STOPPED
}

/**
 * One step's state in a run. [status]: started (running now, or cut off by a restart), done, failed, asked (a user step
 * waiting for your answer; [result] holds the question), unsure (a tool step cut off by a restart: did it run?) or retry.
 */
@Serializable
data class StepOutcome(
    val status: String,
    val result: String = "",
    val answer: String? = null,
    val attempts: Int = 0,
    val restarts: Int = 0,
    val choices: List<String>? = null,
    /** What else is worth knowing, e.g. a gateway's yes/no reply the model gave that wasn't yes or no. */
    val note: String? = null,
)

/**
 * A run of one flow version ([version], approved as [versionHash]); it finishes on that version whatever happens to the
 * flow meanwhile. [tokens]: the steps it is at (a join holds one per branch that arrived). [triggered]: started by a
 * timer or a watch, so nobody is there to approve anything.
 */
@Serializable
data class FlowRun(
    val id: String,
    val flowId: String,
    val version: Int,
    val versionHash: String,
    val startedAtMs: Long,
    val status: RunStatus,
    val tokens: List<String>,
    val results: Map<String, StepOutcome>,
    val stepsTaken: Int,
    val waitingUntilMs: Map<String, Long> = emptyMap(),
    val error: String? = null,
    val triggered: Boolean = false,
    /** The process that last ran a step of it; while that process lives, another one's restart rules leave the run alone. */
    val owner: Long? = null,
)

val RESTART_CHOICES = listOf("Yes, it finished", "No, run it again", "Stop the flow")

fun restartQuestion(step: Step) = "SoPhi was stopped while running ${step.label}. Did it finish?"

/** The question a waiting step puts to you, and its choices (empty: any answer). */
fun FlowRun.pendingQuestion(stepId: String): Pair<String, List<String>>? =
    results[stepId]?.takeIf { it.status == "asked" || it.status == "unsure" }?.let { it.result to it.choices.orEmpty() }

/** True when this run needs a runtime at [now]: a wait whose time has come, or a step left mid-run by a stopped process
 * (a wait step is "started" for as long as it waits). */
fun FlowRun.needsRuntime(now: Long): Boolean =
    waitingUntilMs.values.any { it <= now } || results.any { (id, o) -> o.status == "started" && id !in waitingUntilMs }

/** Each step's value by `<id>.result` and `<id>.answer`, for conditions and a tool step's args. */
fun FlowRun.vars(): Map<String, String> = buildMap {
    for ((id, o) in results) { put("$id.result", o.result); o.answer?.let { put("$id.answer", it) } }
}
