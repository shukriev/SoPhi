package dev.sophi.schedule.store

import dev.sophi.schedule.model.RunRecord
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE

/**
 * Every task's runs, one JSON line each. Kept under [maxBytes] (the oldest half dropped when over), because each run
 * reads its task's history back. ponytail: a check still firing when its FIRING record is trimmed away fires once more;
 * keep the last event per task if that matters.
 */
class RunLog(val path: Path, private val maxBytes: Long = 10_000_000) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    fun append(record: RunRecord) {
        path.parent?.let { Files.createDirectories(it) }
        val line = json.encodeToString(record).replace("\n", " ")
        Files.write(path, (line + "\n").toByteArray(), CREATE, APPEND)
        trimToTail(path, maxBytes)
    }

    fun readAll(): List<RunRecord> =
        if (!Files.exists(path)) emptyList()
        else Files.readAllLines(path).filter { it.isNotBlank() }
            .mapNotNull { runCatching { json.decodeFromString<RunRecord>(it) }.getOrNull() }

    fun forTask(taskId: String): List<RunRecord> = readAll().filter { it.taskId == taskId }

    fun tail(n: Int): List<RunRecord> = readAll().takeLast(n)
}

/**
 * Once [path] is over [maxBytes], keeps its last half from a line start, so a file at the cap isn't rewritten on every
 * append. Rewritten in place, not replaced, so an open handle on it (a scheduler's own stderr) keeps pointing at it.
 * ponytail: a size trim, not rotation; an append from another process during the rewrite can be lost.
 */
fun trimToTail(path: Path, maxBytes: Long) {
    if (!Files.exists(path) || Files.size(path) <= maxBytes) return
    val bytes = Files.readAllBytes(path)
    var from = bytes.size - (maxBytes / 2).toInt()
    if (bytes[from - 1] != '\n'.code.toByte()) while (from < bytes.size && bytes[from++] != '\n'.code.toByte()) Unit
    Files.write(path, bytes.copyOfRange(from, bytes.size))
}
