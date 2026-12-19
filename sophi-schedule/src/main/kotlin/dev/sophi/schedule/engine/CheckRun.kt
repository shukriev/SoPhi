package dev.sophi.schedule.engine

import dev.sophi.schedule.model.AlertEvent
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Threshold
import dev.sophi.schedule.tools.EVIDENCE_CAP
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** How a check run's summary starts when nothing changed (ok, or bad but not newly firing); never notified or briefed. */
const val CHECK_STEADY = "Check steady"
const val ALERT_FIRING = "Alert firing"
const val ALERT_RESOLVED = "Alert resolved"

private val NUMBER = Regex("""-?\d+(\.\d+)?""")
private val EXIT_CODE = Regex("""\nCommand exited with code (\d+)\s*$""")

/** POSIX single-quoting: safe for any text, including a single quote. */
fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/** A command's reading: a non-zero exit or a timeout is BAD whatever the output says; on exit 0 the first number is the value. */
internal fun commandReading(result: String, alertWhen: Threshold?): CheckReading {
    val evidence = result.take(EVIDENCE_CAP).ifEmpty { null }
    fun bad(value: Double?, detail: String) = CheckReading(CheckState.BAD, value, detail, evidence = evidence)
    if (result.startsWith("Error: command timed out")) return bad(null, "timeout")
    EXIT_CODE.find(result)?.let { return bad(null, "exit ${it.groupValues[1]}") }
    val value = NUMBER.find(result)?.value?.toDouble()
    return when {
        alertWhen == null -> CheckReading(CheckState.OK, value, value?.let(::show) ?: "exit 0", evidence = evidence)
        value == null -> bad(null, "no number in output")
        alertWhen.breached(value) -> bad(value, "${show(value)} (breached ${alertWhen.op} ${show(alertWhen.value)})")
        else -> CheckReading(CheckState.OK, value, show(value), evidence = evidence)
    }
}

private fun show(d: Double) = if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()

/** The records of [past] that hold a reading: skipped and failed runs have none, and neither breaks a streak. */
private fun readingRuns(past: List<RunRecord>) = past.filter { it.outcome !is RunOutcome.Skipped && it.check != null }

private fun isFiring(runs: List<RunRecord>) = runs.lastOrNull { it.check!!.event != null }?.check?.event == AlertEvent.FIRING

/** BAD readings in a row at the end of [runs]. */
private fun trailingBad(runs: List<RunRecord>) = runs.takeLastWhile { it.check!!.state == CheckState.BAD }

/** FIRING when [now] is BAD and the last `confirmRuns - 1` readings were too, while not already firing; RESOLVED when OK after firing. */
internal fun alertEvent(past: List<RunRecord>, now: CheckState, confirmRuns: Int): AlertEvent? {
    val runs = readingRuns(past)
    val firing = isFiring(runs)
    return when {
        now == CheckState.BAD && !firing && runs.size >= confirmRuns - 1 &&
            runs.takeLast(confirmRuns - 1).all { it.check!!.state == CheckState.BAD } -> AlertEvent.FIRING
        now == CheckState.OK && firing -> AlertEvent.RESOLVED
        else -> null
    }
}

/** "25 min" / "2 h 5 min". */
internal fun humanSpan(ms: Long): String {
    val m = (ms / 60_000).coerceAtLeast(0)
    return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
}

/** The summary of a run whose reading is [reading]; [past] is the task's log before it. */
internal fun checkSummary(name: String, reading: CheckReading, event: AlertEvent?, past: List<RunRecord>, confirmRuns: Int, nowMs: Long): String =
    when {
        event == AlertEvent.FIRING -> "$ALERT_FIRING: $name · ${reading.detail}"
        event == AlertEvent.RESOLVED -> {
            val since = trailingBad(readingRuns(past)).firstOrNull()?.startedAtMs ?: nowMs
            "$ALERT_RESOLVED: $name · ${reading.detail} · bad for ${humanSpan(nowMs - since)}"
        }
        reading.state == CheckState.OK -> "$CHECK_STEADY: ok · ${reading.detail}"
        // Streak is uncapped while an alert is already firing: "bad 2/1".
        else -> "$CHECK_STEADY: bad ${trailingBad(readingRuns(past)).size + 1}/$confirmRuns · ${reading.detail}"
    }

/** Where a check stands, for the briefing and the task list. */
data class CheckStatus(val firing: Boolean, val badRuns: Int, val confirmRuns: Int, val sinceMs: Long?, val detail: String) {
    fun label(zone: ZoneId = ZoneId.systemDefault()): String = when {
        firing -> "firing since " + DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochMilli(sinceMs ?: 0))
        badRuns > 0 -> "bad $badRuns/$confirmRuns"
        else -> "ok"
    }
}

/** Null for a non-check task, or one with no reading yet. */
fun checkStatus(task: ScheduledTask, past: List<RunRecord>): CheckStatus? {
    val mode = task.mode as? TaskMode.Check ?: return null
    val runs = readingRuns(past)
    val last = runs.lastOrNull() ?: return null
    val firing = isFiring(runs)
    return CheckStatus(firing, trailingBad(runs).size, mode.confirmRuns,
        if (firing) runs.last { it.check!!.event == AlertEvent.FIRING }.startedAtMs else null, last.check!!.detail)
}
