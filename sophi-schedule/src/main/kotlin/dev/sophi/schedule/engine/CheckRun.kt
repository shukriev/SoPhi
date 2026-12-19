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
import dev.sophi.core.tools.fenceAsData
import dev.sophi.schedule.tools.CHECK_PROBE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** How a check run's summary starts when nothing changed (ok, or bad but not newly firing); never notified or briefed. */
const val CHECK_STEADY = "Check steady"
const val ALERT_FIRING = "Alert firing"
const val ALERT_RESOLVED = "Alert resolved"

private val NUMBER = Regex("""-?\d+(\.\d+)?""")
/** Printed after the command, so the exit code is the shell's own and "the shell ran" is provable. */
internal const val EXIT_MARKER = "__sophi_check_exit="
private val MARKER_LINE = Regex("""\n?${EXIT_MARKER}(\d+)\s*$""")

/** The command as sent to bash: one unit (optionally in [cwd]), then the exit marker, whatever the command does (`exit 3` included). */
internal fun checkCommand(command: String, cwd: String?): String =
    (cwd?.let { "cd -- ${shellQuote(it)} && (\n$command\n)" } ?: "(\n$command\n)") + "\nprintf '\\n$EXIT_MARKER%d\\n' $?"

/** POSIX single-quoting: safe for any text, including a single quote. */
fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

/** What a bash call came to: a reading, or the tool itself failing (the check failed, it says nothing about the target). */
internal sealed interface CommandResult {
    data class Read(val reading: CheckReading) : CommandResult
    data class ToolError(val message: String) : CommandResult
}

/**
 * A command's result: the exit code is the marker's. A timeout is BAD. No marker means the shell never ran the unit
 * (bash failed to start, bad arguments, a syntax error, an unterminated heredoc): the check failed, it says nothing about the target.
 */
internal fun commandReading(result: String, alertWhen: Threshold?): CommandResult {
    if (result.startsWith("Error: command timed out"))
        return CommandResult.Read(CheckReading(CheckState.BAD, null, "timeout", evidence = result.take(EVIDENCE_CAP).ifEmpty { null }))
    val marker = MARKER_LINE.find(result)
        ?: return CommandResult.ToolError(result.removePrefix("Error: ").lineSequence().firstOrNull { it.isNotBlank() } ?: "bash did not run the command")
    val output = result.substring(0, marker.range.first).trimEnd()
    val evidence = output.take(EVIDENCE_CAP).ifEmpty { null }
    val code = marker.groupValues[1]
    if (code != "0") return CommandResult.Read(CheckReading(CheckState.BAD, null, "exit $code", evidence = evidence))
    val value = NUMBER.find(output)?.value?.toDouble()
    return CommandResult.Read(when {
        alertWhen == null -> CheckReading(CheckState.OK, value, value?.let(::show) ?: "exit 0", evidence = evidence)
        value == null -> CheckReading(CheckState.BAD, null, "no number in output", evidence = evidence)
        alertWhen.breached(value) -> CheckReading(CheckState.BAD, value, "${show(value)} (breached ${alertWhen.op} ${show(alertWhen.value)})", evidence = evidence)
        else -> CheckReading(CheckState.OK, value, show(value), evidence = evidence)
    })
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

/** Where a check stands, for the briefing and the task list. [sinceMs] is the first bad run of the streak, the same start as the resolved alert's "bad for". */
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
        if (firing) (trailingBad(runs).firstOrNull() ?: runs.last { it.check!!.event == AlertEvent.FIRING }).startedAtMs else null, last.check!!.detail)
}

internal const val EXPLAIN_READINGS = 5
private const val EXPLAIN_ASK = "In at most 2 short sentences: the likely cause, and the first thing to check. Plain text."
private val ESCAPES = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]|\u001b\\][^\u0007\u001b]*(\u0007|\u001b\\\\)?|\u001b[()][0-9A-Za-z]")
private val CONTROL = Regex("[\u0000-\u001f\u007f]")

/** Model text as one printable line: terminal escapes and control characters gone, lines joined, spaces collapsed. */
// ponytail: a copy of the CLI's modelLine rules (sophi-schedule can't depend on sophi-cli); one shared helper if a third caller appears.
internal fun oneModelLine(s: String): String =
    s.replace(ESCAPES, "").replace(Regex("\\s+"), " ").replace(CONTROL, "").trim()

/** The explanation request's user message. Evidence and readings come from the probed service, so they stay inside the fence. */
internal fun explainPrompt(task: ScheduledTask, mode: TaskMode.Check, last: List<CheckReading>, evidence: String?): String {
    val readings = last.takeLast(EXPLAIN_READINGS).joinToString("\n") { "${it.state}: ${it.detail}" }
    val data = "Readings, oldest first:\n$readings" + (evidence?.let { "\n\nEvidence:\n$it" } ?: "")
    return "The check \"${task.name}\" is failing.\n\n${fenceAsData(CHECK_PROBE, data)}\n\n$EXPLAIN_ASK"
}
