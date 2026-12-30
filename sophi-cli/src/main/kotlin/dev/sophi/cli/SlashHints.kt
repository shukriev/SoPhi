package dev.sophi.cli

import org.jline.reader.Candidate
import org.jline.reader.Completer
import org.jline.reader.LineReader
import org.jline.reader.ParsedLine

private val SLASH_WORD = Regex("^/\\S*$")

/** The `(usage, description)` pairs whose command word starts with [buffer]; empty unless [buffer] is a lone `/word`. */
fun slashMatches(buffer: String, help: List<Pair<String, String>> = SLASH_HELP): List<Pair<String, String>> =
    if (!SLASH_WORD.matches(buffer)) emptyList()
    else help.filter { it.first.substringBefore(' ').startsWith(buffer, ignoreCase = true) }

/** True when the prompt should show the command list for [buffer]. */
internal fun hintsFor(buffer: String): Boolean = slashMatches(buffer).isNotEmpty()

/** Offers the slash commands while the line so far is a lone `/word`; JLine's list shows them. */
class SlashCompleter(private val help: List<Pair<String, String>> = SLASH_HELP) : Completer {
    override fun complete(reader: LineReader?, line: ParsedLine, candidates: MutableList<Candidate>) {
        slashMatches(line.line().substring(0, line.cursor()), help).forEach { (usage, descr) ->
            candidates += Candidate(usage.substringBefore(' '), usage, null, descr, null, null, true)
        }
    }
}
