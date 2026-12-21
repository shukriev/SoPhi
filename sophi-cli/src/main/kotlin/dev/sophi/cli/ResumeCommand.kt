package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.InterruptedTurn
import dev.sophi.core.session.TurnMarker
import dev.sophi.core.session.interruptedTurns
import java.nio.file.Path

/** The one line an interactive start prints when SoPhi stopped mid-turn before; null when it didn't. */
internal fun interruptedStartLine(count: Int): String? = when (count) {
    0 -> null
    1 -> "1 interrupted session (SoPhi stopped mid-turn) — sophi resume to see it"
    else -> "$count interrupted sessions (SoPhi stopped mid-turn) — sophi resume to see them"
}

internal fun interruptedListing(turns: List<InterruptedTurn>, title: (String) -> String?, nowMs: Long): String {
    if (turns.isEmpty()) return "No interrupted sessions."
    return buildString {
        turns.forEach { t ->
            val m = t.marker
            append(t.sessionId)
            title(t.sessionId)?.let { append(" · ").append(it) }
            append(" · ").append(ago(nowMs - m.startedAt))
            if (m.taskId != null) append(" · scheduled")
            append('\n')
            append("  ").append(m.request.lineSequence().first().let { if (it.length > 80) it.take(80) + "…" else it }).append('\n')
            if (m.inFlight.isNotEmpty()) append("  in the middle of: ").append(m.inFlight.joinToString { it.name }).append('\n')
            if (!m.resumable) append("  ${TurnMarker.NOT_RESUMABLE_NOTE}; sophi resume --forget ${t.sessionId} drops it\n")
            else if (m.crashLoop) append("  SoPhi stopped within a minute of starting, so this is never resumed by itself\n")
        }
        append("\nsophi resume <id> resumes one (SoPhi checks what it did before going on); sophi resume --forget <id> drops it.")
    }
}

private fun ago(ms: Long): String = when {
    ms < 60_000 -> "just now"
    ms < 3_600_000 -> "${ms / 60_000} min ago"
    ms < 86_400_000 -> "${ms / 3_600_000} h ago"
    else -> "${ms / 86_400_000} d ago"
}

class ResumeCommand : CliktCommand(name = "resume",
    help = "List sessions whose turn was cut off by a crash or restart, or resume one (sophi resume <id>)") {
    private val id by argument(help = "Session to resume").optional()
    private val forget by option("--forget", help = "Session id: drop its interrupted turn without resuming it")
    private val sessionsDirStr by option("--sessions-dir", help = "Directory for session JSONL files")
        .default("${System.getProperty("user.home")}/.sophi/sessions")

    override fun run() {
        val sessions = FileSessionManager(Path.of(sessionsDirStr))
        val turns = sessions.interruptedTurns()
        forget?.let { f ->
            if (turns.none { it.sessionId == f }) throw UsageError("No interrupted turn in session $f")
            sessions.markTurn(f, null)
            echo("Forgot the interrupted turn of $f.")
            return
        }
        val resume = id ?: return echo(interruptedListing(turns, { sid -> runCatching { sessions.load(sid).title }.getOrNull() }, System.currentTimeMillis()))
        val turn = turns.firstOrNull { it.sessionId == resume } ?: throw UsageError("No interrupted turn in session $resume — sophi resume lists them")
        if (!turn.marker.resumable) throw UsageError("Session $resume was ${TurnMarker.NOT_RESUMABLE_NOTE}. Check what it did; sophi resume --forget $resume drops it.")
        val parent = currentContext.parent?.command as? SophiCli ?: throw UsageError("run it as sophi resume $resume")
        parent.startInteractive(resume, sessionsDirStr)
    }
}
