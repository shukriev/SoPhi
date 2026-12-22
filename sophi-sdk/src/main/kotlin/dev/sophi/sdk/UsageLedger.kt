package dev.sophi.sdk

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.IsoFields

/**
 * One model request: when, for which session, on what, how many tokens ([cached] = cache reads, part of [input]),
 * what it cost ([usd] null = not priced: a local server, or a model the catalog has no price for), how long it
 * took, and what it was for ([source]: `chat`, `schedule` or `subagent`).
 */
@ExperimentalSophiApi
@Serializable
public data class UsageRecord(
    val ts: Long,
    val session: String?,
    val model: String,
    val provider: String,
    val input: Int,
    val output: Int,
    val cached: Int,
    val usd: Double?,
    val ms: Long,
    val source: String,
)

/** How [UsageLedger.totals] groups records. Days, weeks (ISO, `2026-W51`) and months are in the zone passed. */
@ExperimentalSophiApi
public enum class UsageGroup { DAY, WEEK, MONTH, MODEL, SOURCE }

/** A group's sums; [usd] is the priced calls' cost, null when none of them was priced. */
@ExperimentalSophiApi
@Serializable
public data class UsageTotal(
    val key: String,
    val calls: Int,
    val input: Long,
    val output: Long,
    val cached: Long,
    val usd: Double?,
    val ms: Long,
)

private val LEDGER_JSON = Json { encodeDefaults = true; explicitNulls = true; ignoreUnknownKeys = true }

/**
 * The usage ledger: one JSON line per model request, appended. Concurrent processes (CLI, schedule daemon,
 * companion) write whole lines under a file lock, as the audit log does. A failed write warns once and never
 * fails the model call.
 * ponytail: never rotated (~200 bytes a call) and read whole; rotate by month when the file gets big.
 */
@ExperimentalSophiApi
public class UsageLedger internal constructor(
    public val path: Path,
    private val onWarning: (String) -> Unit,
    /** Tests stand in a reader that fails like a Windows lock does. */
    private val readLines: (Path) -> List<String>,
) {
    public constructor(
        path: Path = Path.of(System.getProperty("user.home"), ".sophi", "usage.jsonl"),
        onWarning: (String) -> Unit = { System.err.println(it) },
    ) : this(path, onWarning, { Files.readAllLines(it, Charsets.UTF_8) })

    private val warned = mutableSetOf<String>()

    public fun append(record: UsageRecord): Unit = synchronized(LOCK) {
        try {
            path.parent?.let { Files.createDirectories(it) }
            val bytes = (LEDGER_JSON.encodeToString(record) + "\n").toByteArray(Charsets.UTF_8)
            FileChannel.open(path, CREATE, WRITE, APPEND).use { ch ->
                ch.lock().use {
                    val buf = ByteBuffer.wrap(bytes)
                    while (buf.hasRemaining()) ch.write(buf)
                }
            }
        } catch (e: Exception) {
            val msg = "usage ledger write failed ($path): ${e.message ?: e::class.simpleName}"
            if (warned.add(msg)) runCatching { onWarning(msg) }
        }
    }

    /**
     * Every record at or after [sinceMs] (all when null); unreadable lines are skipped, a missing file is empty.
     * On Windows a writer's [append] lock blocks reads: wait it out briefly, then warn and read nothing rather than throw.
     */
    public fun read(sinceMs: Long? = null): List<UsageRecord> {
        if (!Files.exists(path)) return emptyList()
        var lines: List<String>? = null
        for (attempt in 1..READ_TRIES) {
            try {
                lines = readLines(path); break
            } catch (e: java.io.IOException) {
                if (attempt < READ_TRIES) Thread.sleep(READ_WAIT_MS)
                else runCatching { onWarning("usage ledger busy, skipped ($path): ${e.message ?: e::class.simpleName}") }
            }
        }
        return (lines ?: return emptyList()).mapNotNull { line ->
            if (line.isBlank()) null else runCatching { LEDGER_JSON.decodeFromString<UsageRecord>(line) }.getOrNull()
        }.filter { sinceMs == null || it.ts >= sinceMs }
    }

    public companion object {
        private val LOCK = Any()
        private const val READ_TRIES = 5
        private const val READ_WAIT_MS = 20L
        private val DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd")
        private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM")

        /** [records] grouped [by]: time groups oldest first, model and source groups by cost, then tokens, highest first. */
        public fun totals(records: List<UsageRecord>, by: UsageGroup, zone: ZoneId = ZoneId.systemDefault()): List<UsageTotal> {
            fun key(r: UsageRecord): String {
                val d = Instant.ofEpochMilli(r.ts).atZone(zone)
                return when (by) {
                    UsageGroup.DAY -> DAY.format(d)
                    UsageGroup.WEEK -> String.format(java.util.Locale.ROOT, "%d-W%02d", d.get(IsoFields.WEEK_BASED_YEAR), d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))
                    UsageGroup.MONTH -> MONTH.format(d)
                    UsageGroup.MODEL -> r.model
                    UsageGroup.SOURCE -> r.source
                }
            }
            val groups = records.groupBy(::key).map { (k, rs) -> sum(k, rs) }
            return when (by) {
                UsageGroup.DAY, UsageGroup.WEEK, UsageGroup.MONTH -> groups.sortedBy { it.key }
                else -> groups.sortedWith(compareByDescending<UsageTotal> { it.usd ?: 0.0 }.thenByDescending { it.input + it.output })
            }
        }

        /** All of [records] as one row keyed `total`. */
        public fun total(records: List<UsageRecord>): UsageTotal = sum("total", records)

        private fun sum(key: String, rs: List<UsageRecord>): UsageTotal = UsageTotal(
            key, rs.size, rs.sumOf { it.input.toLong() }, rs.sumOf { it.output.toLong() }, rs.sumOf { it.cached.toLong() },
            rs.mapNotNull { it.usd }.takeIf { it.isNotEmpty() }?.sum(), rs.sumOf { it.ms },
        )
    }
}
