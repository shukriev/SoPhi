package dev.sophi.schedule.notify

import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask

/** Sends to each channel the task names; a failure is logged, and if nothing got through the [fallback] (desktop) fires. */
class AlertRouter(
    private val channels: Map<String, Notifier>,
    private val fallback: Notifier,
    private val onError: (String) -> Unit = { System.err.println(it) }
) : Notifier {
    override fun notify(task: ScheduledTask, run: RunRecord) {
        var sent = 0
        for (name in task.alertVia) {
            val channel = channels[name]
            if (channel == null) { onError("alert via $name failed for ${task.id}: no such channel"); continue }
            try { channel.notify(task, run); sent++ }
            catch (e: Exception) { onError("alert via $name failed for ${task.id}: ${e.message}") }
        }
        if (sent == 0) fallback.notify(task, run)
    }
}
