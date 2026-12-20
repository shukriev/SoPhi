package dev.sophi.cli

import dev.sophi.core.session.SessionEntry

/** How much of the main chat a `/side` question sees. ponytail: fixed count; make it a setting if people ask. */
const val SIDE_CONTEXT_ENTRIES = 20

/** The last [keep] entries of [mainBranch] the model would see (replayable ones), to seed a `/side` session. */
fun sideSeed(mainBranch: List<SessionEntry>, keep: Int = SIDE_CONTEXT_ENTRIES): List<SessionEntry> =
    mainBranch.filter { it.metadata["replay"] != "false" }.takeLast(keep)

private val UNDO_KEYS = setOf("checkpoint", "checkpointMs", "moves", "outsideCommands")

/** The undo metadata of side-session rounds that may have changed files, so `/undo` in the main chat can still reach them. */
fun sideUndoRecords(sideBranch: List<SessionEntry>): List<Map<String, String>> = sideBranch
    .filter { e -> e.metadata.keys.any { it in UNDO_KEYS && it != "checkpointMs" } }
    .map { e -> mapOf("replay" to "false") + e.metadata.filterKeys { it in UNDO_KEYS } }
