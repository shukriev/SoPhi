package dev.sophi.schedule.notify

import dev.sophi.core.tools.oneLine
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
        for (name in task.alertVia.distinct().map { oneLine(it) }.distinct()) {
            val channel = channels[name]
            if (channel == null) { onError("alert via $name failed for ${task.id}: no such channel"); continue }
            try { channel.notify(task, run); sent++ }
            catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw e }
            catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
            catch (e: Exception) { onError("alert via $name failed for ${task.id}: ${e.message}") }
        }
        if (sent == 0) try { fallback.notify(task, run) }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw e }
        catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
        catch (e: Exception) { onError("alert fallback failed for ${task.id}: ${oneLine(e.message ?: e::class.simpleName ?: "error")}") } // never reaches the engine
    }
}
