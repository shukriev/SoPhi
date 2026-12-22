package dev.sophi.cli

import dev.sophi.core.session.SessionEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray

/** How much of the main chat a `/side` question sees. ponytail: fixed count; make it a setting if people ask. */
const val SIDE_CONTEXT_ENTRIES = 20

/** The last [keep] entries of [mainBranch] the model would see (replayable ones), to seed a `/side` session. */
fun sideSeed(mainBranch: List<SessionEntry>, keep: Int = SIDE_CONTEXT_ENTRIES): List<SessionEntry> =
    mainBranch.filter { it.metadata["replay"] != "false" }.takeLast(keep)

/**
 * The side-session rounds that may have changed files, merged into one undo record (null when none did), so one `/undo` in the
 * main chat reverts them all: the earliest checkpoint, and every round's moves and outside commands in order.
 */
fun sideUndoRecord(sideBranch: List<SessionEntry>): Map<String, String>? {
    if (sideBranch.none { "checkpoint" in it.metadata || "moves" in it.metadata }) return null
    fun joined(key: String) = sideBranch.mapNotNull { it.metadata[key] }.takeIf { it.isNotEmpty() }
        ?.let { all -> key to JsonArray(all.flatMap { Json.parseToJsonElement(it).jsonArray }).toString() }
    val first = sideBranch.firstOrNull { "checkpoint" in it.metadata }?.metadata.orEmpty().filterKeys { it == "checkpoint" || it == "checkpointMs" }
    return mapOf("replay" to "false") + first + listOfNotNull(joined("moves"), joined("outsideCommands"))
}
