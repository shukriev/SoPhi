package dev.sophi.cli

import org.jline.reader.Candidate
import org.jline.reader.Completer
import org.jline.reader.LineReader
import org.jline.reader.ParsedLine
import org.jline.utils.AttributedString

private val SLASH_WORD = Regex("^/\\S*$")

/** The `(usage, description)` pairs whose command word starts with [buffer]; empty unless [buffer] is a lone `/word`. */
fun slashMatches(buffer: String, help: List<Pair<String, String>> = SLASH_HELP): List<Pair<String, String>> =
    if (!SLASH_WORD.matches(buffer)) emptyList()
    else help.filter { it.first.substringBefore(' ').startsWith(buffer, ignoreCase = true) }

/** Offers the slash commands while the line so far is a lone `/word`; JLine's list shows them. */
class SlashCompleter(private val help: List<Pair<String, String>> = SLASH_HELP) : Completer {
    override fun complete(reader: LineReader?, line: ParsedLine, candidates: MutableList<Candidate>) {
        slashMatches(line.line().substring(0, line.cursor()), help).forEach { (usage, descr) ->
            candidates += Candidate(usage.substringBefore(' '), usage, null, descr, null, null, true)
        }
    }
}

/** The plain rows the prompt shows under a lone `/word`: at most [maxRows], each cut to [width], the last saying how many more match. */
fun hintRows(buffer: String, width: Int, maxRows: Int, help: List<Pair<String, String>> = SLASH_HELP): List<String> {
    val matches = slashMatches(buffer, help)
    val more = matches.size > maxRows
    val shown = if (more) matches.take(maxRows - 1) else matches
    val w = width.coerceAtLeast(2)
    val rows = shown.map { (usage, descr) ->
        val row = "$usage  $descr"
        AttributedString(row).run { if (columnLength() > w) columnSubSequence(0, w - 1).toString() + "\u2026" else row }
    }
    return if (more) rows + "\u2026 ${matches.size - shown.size} more \u2014 keep typing" else rows
}

/** [hintRows] painted as the prompt draws them under the line. */
fun paintedHints(buffer: String, width: Int, maxRows: Int): String =
    hintRows(buffer, width, maxRows).joinToString("\n") { paint(Role.F, it) }
