package dev.sophi.schedule.model

import dev.sophi.core.agent.plan.StopCondition
import kotlinx.serialization.Serializable

@Serializable
sealed class TaskMode {
    @Serializable
    object Recurring : TaskMode()

    @Serializable
    data class Goal(val stopCondition: StopCondition, val maxIterations: Int) : TaskMode()

    /** Fetch [url] each run and speak up only when its text changed; no model call. */
    @Serializable
    data class Watch(val url: String) : TaskMode()

    /** Run [probe] each time; alert when [alertWhen] holds for [confirmRuns] runs in a row, and once when it clears. */
    @Serializable
    data class Check(
        val probe: Probe,
        val alertWhen: Threshold? = null,
        val confirmRuns: Int = 1,
        val explain: Boolean = true,
        val runbook: String? = null,
    ) : TaskMode()
    /** Starts a run of flow artifact [flowId]'s approved version; with [watchUrl], only when that page changed. */
    @Serializable
    data class Flow(val flowId: String, val watchUrl: String? = null) : TaskMode()
}
