package dev.sophi.cli

import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One `/timeline` row: the entry it stands for and its text, without the row number. */
data class TimelineRow(val entryId: String, val line: String)

private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
private val lenient = Json { ignoreUnknownKeys = true }

private fun firstLine(s: String) = s.trim().lineSequence().firstOrNull().orEmpty().take(70)

/** `name firstArg` of one recorded tool call; the first string-ish argument says most (a path, a command, a query). */
private fun callSummary(call: JsonObject): String {
    val name = call["name"]?.jsonPrimitive?.content ?: "?"
    val arg = runCatching { lenient.parseToJsonElement(call["argumentsJson"]?.jsonPrimitive?.content ?: "{}").jsonObject }
        .getOrNull()?.values?.firstOrNull { it is JsonPrimitive }?.jsonPrimitive?.content?.let { firstLine(it).take(40) }
    return if (arg.isNullOrEmpty()) name else "$name $arg"
}

/** The rows `/timeline` shows for [branch]: your messages, tool rounds, replies, file-change records and restores. */
fun timelineRows(branch: List<SessionEntry>, zone: ZoneId): List<TimelineRow> {
    val rows = mutableListOf<TimelineRow>()
    for (e in branch) {
        val m = e.metadata
        val files = if ("checkpoint" in m || "moves" in m || "outsideCommands" in m) "  [files]" else ""
        val text = when {
            e.role == EntryRole.USER -> "you: ${firstLine(e.content)}"
            e.role != EntryRole.ASSISTANT -> null
            "restoredTo" in m -> "files restored to before " +
                (rows.indexOfFirst { it.entryId == m["restoredTo"] }.takeIf { it >= 0 }?.let { "#${it + 1}" } ?: "entry ${m["restoredTo"]}")
            "toolCalls" in m -> "  tools: " + runCatching { lenient.decodeFromString<List<JsonObject>>(m.getValue("toolCalls")) }
                .getOrDefault(emptyList()).joinToString(", ", transform = ::callSummary) + files
            files.isNotEmpty() -> "  ${firstLine(e.content)}$files"
            m["replay"] == "false" || e.content.isBlank() -> null
            else -> "  sophi: ${firstLine(e.content)}"
        } ?: continue
        rows += TimelineRow(e.id, Instant.ofEpochMilli(e.timestamp).atZone(zone).format(HHMM) + "  " + text)
    }
    return rows
}
