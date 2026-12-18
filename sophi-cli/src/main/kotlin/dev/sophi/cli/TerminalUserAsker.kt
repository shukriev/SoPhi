package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.core.tools.Answer
import dev.sophi.core.tools.UserAsker
import dev.sophi.core.tools.UserQuestion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** ask_user in the terminal: lettered options and a typed reply, Esc to skip. */
class TerminalUserAsker(private val terminal: Terminal, private val input: InputSource, private val statusBar: StatusBar? = null) : UserAsker {
    // Calls of one round run in parallel; two prompts must not interleave.
    private val oneAtATime = Mutex()

    // The timeout covers waiting behind an earlier question too.
    // An unattended run (a background subagent) asks behind the conversation: a prompt would be answered for the wrong thing.
    override suspend fun ask(question: UserQuestion, timeoutMs: Long?): Answer =
        if (question.unattended) Answer.TimedOut
        else if (timeoutMs == null) oneAtATime.withLock { prompt(question) }
        else withTimeoutOrNull(timeoutMs) { oneAtATime.withLock { prompt(question) } } ?: Answer.TimedOut

    private suspend fun prompt(q: UserQuestion): Answer {
        val hint = when {
            q.choices.isEmpty() -> "Type a reply · Esc skips"
            q.allowFreeText -> "Type a letter, or a reply · Esc skips"
            else -> "Type a letter · Esc skips"
        }
        val options = q.choices.mapIndexed { i, c -> Option('A' + i, c.label, c.description) }
        terminal.println(needsYou(q.text, emptyList(), options, hint))
        statusBar?.update { it.copy(activity = Activity.NeedsYou("answer")) }
        try { return read(q, hint) } finally { statusBar?.update { it.copy(activity = Activity.Running(null)) } }
    }

    private suspend fun read(q: UserQuestion, hint: String): Answer {
        repeat(2) { attempt ->
            val line = input.awaitAnswer()?.trim() ?: return Answer.Dismissed
            val letter = line.singleOrNull()?.uppercaseChar()?.let { it - 'A' }
            val picked = letter?.takeIf { it in q.choices.indices } ?: line.toIntOrNull()?.minus(1)
            picked?.let { q.choices.getOrNull(it) }?.let { return Answer.Reply(it, null) }
            if (q.allowFreeText && line.isNotEmpty()) return Answer.Reply(null, line)
            if (attempt == 0) terminal.println(paint(Role.DEL, "  $hint"))
        }
        return Answer.Dismissed
    }
}
