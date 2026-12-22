package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import dev.sophi.sdk.UsageGroup
import dev.sophi.sdk.UsageLedger
import dev.sophi.sdk.UsageRecord
import dev.sophi.sdk.UsageTotal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale

/** 999 as is, then `12.3k`, then `2.5M`. */
internal fun count(n: Long): String = when {
    n < 1000 -> n.toString()
    n < 999_950 -> String.format(Locale.ROOT, "%.1fk", n / 1000.0) // 999,950 would round to "1000.0k"
    else -> String.format(Locale.ROOT, "%.1fM", n / 1_000_000.0)
}

/** `4.2s` under a minute, `3m 5s` under an hour, else `2h 3m`. */
internal fun duration(ms: Long): String {
    // Round to tenths first, so 59,950 ms is "1m 0s", not "60.0s".
    val tenths = (ms + 50) / 100
    val s = tenths / 10
    return when {
        s < 60 -> "$s.${tenths % 10}s"
        s < 3600 -> "${s / 60}m ${s % 60}s"
        else -> "${s / 3600}h ${s % 3600 / 60}m"
    }
}

/** The start of [date] (`2026-12-01`) in [zone], as epoch ms. */
internal fun sinceMs(date: String, zone: ZoneId): Long = try {
    LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli()
} catch (_: DateTimeParseException) {
    throw UsageError("--since must be a date like 2026-12-01")
}

private val HEADERS = listOf("CALLS" to 7, "INPUT" to 8, "OUTPUT" to 8, "CACHED" to 8, "COST" to 9, "TIME" to 9)

/** The `sophi usage` table: one row per group, then TOTAL. ASCII only, for every console. */
internal fun usageReport(records: List<UsageRecord>, by: UsageGroup, since: String?, path: Path, zone: ZoneId): String {
    if (records.isEmpty()) return "No model calls recorded since ${since ?: "the start"} ($path)."
    val rows = UsageLedger.totals(records, by, zone) + UsageLedger.total(records).copy(key = "TOTAL")
    val w = maxOf(10, rows.maxOf { it.key.length })
    fun line(key: String, cells: List<String>) =
        key.padEnd(w) + cells.zip(HEADERS).joinToString("") { (c, h) -> c.padStart(h.second) }
    return (listOf(line(by.name, HEADERS.map { it.first })) + rows.map { t ->
        line(t.key, listOf(t.calls.toString(), count(t.input), count(t.output), count(t.cached),
            t.usd?.let { String.format(Locale.ROOT, "$%.4f", it) } ?: "-", duration(t.ms)))
    }).joinToString("\n")
}

/** `sophi usage --json`: `{"by","since","rows":[...],"total":{...}}`, raw numbers, usd null when nothing was priced. */
internal fun usageJson(records: List<UsageRecord>, by: UsageGroup, since: String?, zone: ZoneId): String {
    fun row(t: UsageTotal) = Json.encodeToJsonElement(UsageTotal.serializer(), t)
    return buildJsonObject {
        put("by", by.name.lowercase())
        put("since", since?.let(::JsonPrimitive) ?: JsonNull)
        putJsonArray("rows") { UsageLedger.totals(records, by, zone).forEach { add(row(it)) } }
        put("total", row(UsageLedger.total(records)))
    }.toString()
}

class UsageCommand(
    private val ledger: UsageLedger = UsageLedger(),
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val out: (String) -> Unit = ::println,
) : CliktCommand(name = "usage", help = "Tokens, cost and time of your model calls, from the usage ledger") {
    private val by by option("--by", help = "Group by day (default), week, month, model or source")
        .choice("day", "week", "month", "model", "source").default("day")
    private val since by option("--since", help = "Only calls on or after this date (YYYY-MM-DD)")
    private val json by option("--json", help = "Print JSON instead of a table").flag()

    override fun run() {
        val group = UsageGroup.valueOf(by.uppercase())
        val records = ledger.read(since?.let { sinceMs(it, zone) })
        out(if (json) usageJson(records, group, since, zone) else usageReport(records, group, since, ledger.path, zone))
    }
}
