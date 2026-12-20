package dev.sophi.schedule.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed class Probe {
    /** GET [url]; bad when it can't connect, the status isn't 2xx, it's slower than [maxLatencyMs], or [contains] is missing. */
    @Serializable @SerialName("http")
    data class Http(val url: String, val maxLatencyMs: Long? = 2_000, val contains: String? = null) : Probe()

    /** Runs [command] through `bash` in the task's cwd. A non-zero exit or a timeout is always BAD; on exit 0 the reading is the first number in the output. */
    @Serializable @SerialName("command")
    data class Command(val command: String) : Probe()

    /** Counts lines matching [pattern] (a regex) in the last [lastLines] lines of [file]. */
    @Serializable @SerialName("log")
    data class LogScan(val file: String, val pattern: String, val lastLines: Int = 1_000) : Probe()
}

/** "> 90", ">= 5", "!= 0". Applied to the reading's value. An unknown [op] (hand-edited file) is never breached. */
@Serializable
data class Threshold(val op: String, val value: Double) {
    fun breached(x: Double): Boolean = when (op) {
        ">" -> x > value
        ">=" -> x >= value
        "<" -> x < value
        "<=" -> x <= value
        "==" -> x == value
        "!=" -> x != value
        else -> false
    }

    /** "> 90", as an alert prints it. */
    fun text(): String = "$op ${showNumber(value)}"

    companion object {
        private val SHAPE = Regex("""^\s*(>=|<=|==|!=|>|<)\s*(-?\d+(\.\d+)?)\s*$""")
        fun parse(s: String): Threshold? =
            SHAPE.matchEntire(s)?.let { m -> m.groupValues[2].toDouble().takeIf { it.isFinite() }?.let { Threshold(m.groupValues[1], it) } }
    }
}

/** A whole number without ".0" (90, not 90.0); anything else as is. */
internal fun showNumber(d: Double) = if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString()

enum class CheckState { OK, BAD }
enum class AlertEvent { FIRING, RESOLVED }

/** What one check run saw. [detail] is plain text for the alert; [evidence] is capped at 2 KB, for the explanation only. */
@Serializable
data class CheckReading(
    val state: CheckState, val value: Double?, val detail: String,
    val event: AlertEvent? = null, val evidence: String? = null, val explanation: String? = null,
)
