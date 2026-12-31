package dev.sophi.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyle
import com.github.ajalt.mordant.rendering.TextStyles
import com.github.ajalt.mordant.terminal.TerminalInfo
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class Role { T, M, F, P, OK, TOOL, CODE, RULE, NY, BAR, WARN, DEL, ADD, RM, HUNK, KEY, KEYON }

/** How a role is painted. One instance per run, picked from the terminal's colour level. */
class Palette(val level: Level) {
    enum class Level { TRUECOLOR, ANSI256, ANSI16, NONE, DSL }

    fun paint(role: Role, text: String): String = when (level) {
        Level.DSL -> "\uE000${role.name.lowercase()}\uE001$text\uE002"
        Level.NONE -> when (role) {
            Role.KEY, Role.KEYON, Role.WARN -> "[${text.trim()}]"
            Role.RULE -> text.replace('─', '-')
            else -> text
        }
        else -> if (role == Role.T) text else style(role)(text)
    }

    private fun style(role: Role): TextStyle {
        val lvl = if (level == Level.TRUECOLOR) AnsiLevel.TRUECOLOR else AnsiLevel.ANSI256
        fun fg(hex: String) = TextColors.rgb(hex, lvl)
        // tinted backgrounds only at truecolor
        fun on(fgHex: String, bgHex: String, bold: Boolean = false): TextStyle {
            // `fg on bg.bg` drops the background in this Mordant version; a TextStyle with both colours keeps it
            val s = if (level == Level.TRUECOLOR) TextStyle(color = fg(fgHex).color, bgColor = TextColors.rgb(bgHex, lvl).color) else fg(fgHex)
            return if (bold) s + TextStyles.bold else s
        }
        if (level == Level.ANSI16) {
            val s: TextStyle = when (role) {
                Role.M, Role.F, Role.RULE -> TextColors.gray
                Role.P -> TextColors.magenta + TextStyles.bold
                Role.OK, Role.ADD -> TextColors.green
                Role.TOOL -> TextStyle(bold = true)
                Role.CODE -> TextColors.cyan
                Role.NY -> TextColors.brightMagenta + TextStyles.bold
                Role.BAR -> TextColors.brightMagenta
                Role.WARN -> TextColors.yellow + TextStyles.bold
                Role.DEL, Role.RM -> TextColors.red
                Role.HUNK -> TextColors.blue
                Role.KEY -> TextStyle(inverse = true)
                Role.KEYON -> TextStyle(inverse = true, bold = true)
                Role.T -> TextStyle()
            }
            return s
        }
        return when (role) {
            Role.M -> fg("#a49fc3")
            Role.F -> fg("#8a85b0")
            Role.P -> fg("#c9a0e8") + TextStyles.bold
            Role.OK -> fg("#7ee0b5")
            Role.TOOL -> fg("#e8d4f8")
            Role.CODE -> on("#e8d4f8", "#2a234a")
            Role.RULE -> fg("#443864")
            Role.NY -> fg("#f7b8d0") + TextStyles.bold
            Role.BAR -> fg("#f0a0c0")
            Role.WARN -> on("#f5c26b", "#3a2f3a", bold = true)
            Role.DEL -> fg("#ff9d9d")
            Role.ADD -> on("#7ee0b5", "#1b243d")
            Role.RM -> on("#ff9d9d", "#281b39")
            Role.HUNK -> fg("#7c95ff")
            Role.KEY -> if (level == Level.TRUECOLOR) on("#e8d4f8", "#3b3b8f", bold = true) else TextStyle(inverse = true)
            Role.KEYON -> if (level == Level.TRUECOLOR) on("#14144a", "#c9a0e8", bold = true) else TextStyle(inverse = true, bold = true)
            Role.T -> TextStyle()
        }
    }

    companion object {
        fun detect(info: TerminalInfo, env: (String) -> String? = System::getenv): Palette {
            if (!env("NO_COLOR").isNullOrEmpty() || !info.outputInteractive) return Palette(Level.NONE)
            return Palette(
                when (info.ansiLevel) {
                    AnsiLevel.TRUECOLOR -> Level.TRUECOLOR
                    AnsiLevel.ANSI256 -> Level.ANSI256
                    AnsiLevel.ANSI16 -> Level.ANSI16
                    AnsiLevel.NONE -> Level.NONE
                },
            )
        }
    }
}

// ponytail: one process-wide palette, set once in SophiCli before the REPL starts; pass it through constructors if a second terminal ever exists
@Volatile var palette: Palette = Palette(Palette.Level.NONE)

fun paint(role: Role, text: String): String = palette.paint(role, text)

const val YOU_PROMPT = "you ›"
const val SOPHI_PROMPT = "sophi ›"

/** A reply as printed: `sophi ›` and the rendered text on its first line, like `you ›` before a message. */
fun replyLines(text: String): String = paint(Role.P, SOPHI_PROMPT) + " " + ResponseRenderer.renderText(text)

private const val MAX_WIDTH = 112
private val ANSI = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]")
private val DSL_MARK = Regex("[a-z]+|")
private val ARG_KEYS = listOf("command", "path", "file_path", "pattern", "url", "query")

/** Terminal columns as the console uses them: 0 or less means unknown (80), at most 112. */
internal fun consoleWidth(raw: Int): Int = (if (raw > 0) raw else 80).coerceAtMost(MAX_WIDTH)

/** Display length with ANSI codes and DSL markers removed. */
// ponytail: counts chars, so a wide (CJK) glyph is one column and `take` can split a surrogate pair; a width library if it matters
internal fun plainWidth(s: String): Int = s.replace(ANSI, "").replace(DSL_MARK, "").length

internal fun cut(s: String, n: Int): String = if (s.length <= n) s else if (n <= 1) s.take(n) else s.take(n - 1) + "…"

private fun sanitize(s: String): String = dev.sophi.core.tools.sanitizeTerminalText(s)

internal fun modelLine(s: String): String = dev.sophi.core.tools.modelLine(s)

private fun oneLine(s: String): String = dev.sophi.core.tools.oneLine(s)

internal fun argSummary(argsJson: String): String {
    val one = ::oneLine
    val obj = try { Json.parseToJsonElement(argsJson) as? JsonObject } catch (_: Exception) { null } ?: return one(argsJson)
    fun prim(k: String) = (obj[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content?.takeIf { it.isNotEmpty() }
    val v = ARG_KEYS.firstNotNullOfOrNull { prim(it) } ?: obj.keys.firstNotNullOfOrNull { prim(it) } ?: ""
    return one(v)
}

private const val APPROVAL_VALUE_CAP = 400

/**
 * Every argument of a call, for an approval body that has no preview: `command` first, one sanitised row per line (a
 * newline never collapses into a space), then each other non-empty argument as `key: value`. A value over
 * [APPROVAL_VALUE_CAP] chars is cut with `…` and its full length.
 */
internal fun approvalLines(argsJson: String): List<String> {
    val obj = try { Json.parseToJsonElement(argsJson) as? JsonObject } catch (_: Exception) { null }
    val args = obj?.entries?.map { (k, v) -> k to ((v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: v.takeIf { it !is JsonNull }.toString()) }
        ?.filter { it.second.isNotBlank() && it.second != "null" }?.sortedBy { it.first != "command" }
        ?: listOf("" to argsJson)
    return args.flatMap { (key, value) ->
        // never cut between the halves of a surrogate pair
        val cap = if (value.length > APPROVAL_VALUE_CAP && value[APPROVAL_VALUE_CAP - 1].isHighSurrogate()) APPROVAL_VALUE_CAP - 1 else APPROVAL_VALUE_CAP
        val shown = value.take(cap).lines().map(::oneLine).filter { it.isNotEmpty() }.toMutableList()
        if (shown.isEmpty()) return@flatMap emptyList()
        if (value.length > APPROVAL_VALUE_CAP) shown[shown.lastIndex] += "… (${value.length} chars)"
        val plain = key.isEmpty() || key == "command"
        shown.mapIndexed { i, l -> if (plain) l else if (i == 0) "$key: $l" else "  $l" }
    }
}

fun formatDuration(ms: Long): String = when {
    ms < 0 -> "0.0s"
    ms < 9_950 -> String.format(Locale.ROOT, "%.1fs", ms / 1000.0)
    ms < 59_500 -> "${(ms + 500) / 1000}s"
    else -> ((ms + 500) / 1000).let { "${it / 60}m ${it % 60}s" }
}

fun rule(width: Int): String = paint(Role.RULE, "─".repeat(minOf(width, MAX_WIDTH).coerceAtLeast(0)))

/**
 * The startup banner: title, session, what is on, a key hint and a rule. Empty [counts] drops that line.
 * With [octopus], the big octopus stands left of the text when the window fits both.
 */
fun header(version: String, model: String, session: String, counts: List<String>, width: Int, octopus: Boolean = false): String {
    val text = buildList {
        add(paint(Role.P, "SoPhi") + " " + paint(Role.F, version) + "   " + paint(Role.M, model))
        add(paint(Role.M, session))
        if (counts.isNotEmpty()) add(paint(Role.F, counts.joinToString("   ")))
        add(paint(Role.F, "/help for commands · Esc stops a turn · Ctrl+T token view"))
    }
    val fits = Octopus.BIG_WIDTH + 2 + text.maxOf { plainWidth(it) } <= consoleWidth(width)
    return (if (octopus && fits) beside(Octopus.big(), Octopus.BIG_WIDTH, text) else text).plus(rule(width)).joinToString("\n")
}

fun toolRow(name: String, argsJson: String, result: String, isError: Boolean, durationMillis: Long, note: String? = null, width: Int): String {
    val w = minOf(width, MAX_WIDTH).coerceAtLeast(0)
    val markRole = if (isError) Role.DEL else Role.OK
    val mark = if (isError) "✗" else "✓"
    val right = note ?: formatDuration(durationMillis)
    val arg = argSummary(argsJson)
    val namePad = name.padEnd(9)
    val argRoom = w - 2 - namePad.length - 2 - 2 - right.length
    val head = when {
        arg.isNotEmpty() && argRoom >= 1 -> {
            val a = cut(arg, argRoom)
            val gap = " ".repeat(w - 2 - namePad.length - 2 - a.length - right.length)
            paint(markRole, mark) + " " + paint(Role.TOOL, namePad) + "  " + paint(Role.M, a) + paint(Role.F, gap + right)
        }
        w - 2 - 2 - right.length >= 1 -> {
            val n = cut(name, w - 2 - 2 - right.length)
            paint(markRole, mark) + " " + paint(Role.TOOL, n + " ".repeat(w - 2 - n.length - right.length)) + paint(Role.F, right)
        }
        else -> paint(markRole, cut("$mark $name  $right", w))
    }
    val first = result.split('\n').map(::oneLine).firstOrNull { it.isNotEmpty() }
        ?: return head
    val line = cut("    → $first", w)
    val body = line.trimStart(' ')
    return head + "\n" + line.take(line.length - body.length) + if (body.isEmpty()) "" else paint(if (isError) Role.DEL else Role.F, body)
}

fun diffLines(preview: String): List<String> = preview.lines().map { raw ->
    val l = sanitize(raw)
    when {
        l.startsWith("@@") -> paint(Role.HUNK, l)
        l.startsWith("+") && !l.startsWith("+++") -> paint(Role.ADD, l)
        l.startsWith("-") && !l.startsWith("---") -> paint(Role.RM, l)
        l.startsWith(" ") -> paint(Role.F, l)
        else -> l
    }
}

fun thoughtLine(seconds: Double, hint: Boolean): String =
    paint(Role.F, String.format(Locale.ROOT, "◇ Thought for %.1fs", seconds) + if (hint) " · Ctrl+O to read it" else "")

fun todoLines(items: List<dev.sophi.core.tools.TodoItem>): String =
    if (items.isEmpty()) paint(Role.F, "(todo list cleared)")
    else items.joinToString("\n") {
        when (it.status) {
            "done" -> paint(Role.OK, "✓") + " " + it.text
            "in_progress" -> paint(Role.P, "◉") + " " + it.text
            else -> paint(Role.F, "○") + " " + it.text
        }
    }

/** 2 to 10 as words, else digits. */
internal fun countWord(n: Int): String =
    listOf("two", "three", "four", "five", "six", "seven", "eight", "nine", "ten").getOrNull(n - 2) ?: n.toString()

/** The command that undoes a turn's file changes: /undo for one round, /revert <first id> for several; [files] null = the count isn't known. */
internal fun undoHint(roundIds: List<String>, files: Int?): String =
    (if (roundIds.size == 1) "/undo" else "/revert ${roundIds.first()}") +
        when (files) { null -> " reverts this turn"; 1 -> " reverts it"; else -> " reverts all ${countWord(files)}" }

private const val CHANGED_ROWS = 10

/** The end-of-turn file list: a Changed line, up to [CHANGED_ROWS] rows (path cut on its left to fit), `… N more`, then the hint. */
internal fun changedFiles(all: List<dev.sophi.core.undo.FileStat>, hint: String, width: Int): String {
    if (all.isEmpty()) return ""
    val w = consoleWidth(width).coerceAtLeast(1)
    val stats = all.take(CHANGED_ROWS).map { it.copy(path = modelLine(it.path)) }
    // a mode-only change or a modified binary has no counts and no kind
    val counts = stats.map { st -> listOfNotNull(st.added.takeIf { it > 0 }?.let { "+$it" }, st.removed.takeIf { it > 0 }?.let { "-$it" }, st.kind?.name?.lowercase()).ifEmpty { listOf("changed") } }
    val statW = counts.maxOf { it.joinToString(" ").length }
    val pathW = minOf(stats.maxOf { it.path.length }, maxOf(1, w - 4 - statW))
    fun left(p: String) = if (p.length <= pathW) p else "…" + p.takeLast(pathW - 1)
    val rows = stats.indices.map { i ->
        val st = stats[i]; val path = left(st.path).padEnd(pathW)
        val plain = "  $path  " + counts[i].joinToString(" ")
        if (plain.length > w) paint(Role.F, cut(plain, w))
        else paint(Role.F, "  $path  ") + listOfNotNull(
            st.added.takeIf { it > 0 }?.let { paint(Role.ADD, "+$it") },
            st.removed.takeIf { it > 0 }?.let { paint(Role.RM, "-$it") },
            st.kind?.let { paint(Role.F, it.name.lowercase()) },
        ).ifEmpty { listOf(paint(Role.F, "changed")) }.joinToString(" ")
    }
    val more = if (all.size > CHANGED_ROWS) listOf(paint(Role.F, cut("  … ${all.size - CHANGED_ROWS} more", w))) else emptyList()
    val line = "  $hint"
    val code = Regex("^/(undo|revert \\S+)").find(hint)?.value
    val hintRow = when {
        code == null -> paint(Role.F, cut(line, w))
        line.length <= w -> paint(Role.F, "  ") + paint(Role.CODE, code) + paint(Role.F, hint.removePrefix(code))
        code.length + 2 <= w -> paint(Role.F, "  ") + paint(Role.CODE, code)
        else -> paint(Role.F, cut(line, w))
    }
    return (listOf(paint(Role.F, cut("Changed", w))) + rows + more + hintRow).joinToString("\n")
}

/**
 * The block for the undoable rounds [session] gained since [idsBefore] (null when none changed files): the first checkpoint against now.
 * A moves-only first round leaves the count unknown, as a later checkpoint could undercount.
 */
internal fun changedBlock(store: dev.sophi.core.undo.CheckpointStore?, session: dev.sophi.core.session.AgentSession, idsBefore: Set<String>, width: Int): String? {
    store ?: return null
    // "moves": a move/delete round may carry no checkpoint of its own; it still counts as undoable
    val undoable = session.branch().filter { it.id !in idsBefore && ("checkpoint" in it.metadata || "moves" in it.metadata) }
    val from = undoable.firstNotNullOfOrNull { it.metadata["checkpoint"] } ?: return null
    val stats = store.numstat(from).takeIf { it.isNotEmpty() } ?: return null
    return changedFiles(stats, undoHint(undoable.map { it.id }, stats.size.takeIf { "checkpoint" in undoable.first().metadata }), width)
}

data class Option(val key: Char, val label: String, val note: String? = null)

/** The shared "a person must decide" block: heading, bar-framed body, lettered options, a hint. */
/** [width]: an option's note is cut to fit one row of it, so a long rule list never wraps across the window. */
fun needsYou(title: String, body: List<String>, options: List<Option>, hint: String, selected: Int? = null, width: Int = Int.MAX_VALUE): String = buildList {
    val bar = paint(Role.BAR, "┃")
    add(paint(Role.BAR, "●") + " " + paint(Role.NY, oneLine(title)))
    add(bar)
    body.forEach { add("$bar $it") }
    if (body.isNotEmpty() && options.isNotEmpty()) add(bar)
    options.forEachIndexed { i, o ->
        val head = "$bar " + paint(if (i == selected) Role.KEYON else Role.KEY, " ${o.key} ") + " " + oneLine(o.label)
        val room = width - plainWidth(head) - 2
        add(head + (o.note?.takeIf { room > 0 }?.let { "  " + paint(Role.F, cut(modelLine(it), room)) } ?: ""))
    }
    if (hint.isNotEmpty()) { if (body.isNotEmpty() || options.isNotEmpty()) add(bar); add("  " + paint(Role.F, hint)) }
}.joinToString("\n")

/** A call that only reaches the network is named for that: DESTRUCTIVE would say it changes something here. */
internal fun riskTag(r: dev.sophi.core.tools.ConfirmationRequest): String? =
    if (r.riskLevel != dev.sophi.core.tools.RiskLevel.SAFE && r.effects == setOf(dev.sophi.core.tools.EffectKind.NETWORK)) paint(Role.WARN, " NETWORK ")
    else riskTag(r.riskLevel)

internal fun riskTag(level: dev.sophi.core.tools.RiskLevel): String? = when (level) {
    dev.sophi.core.tools.RiskLevel.SAFE -> null
    dev.sophi.core.tools.RiskLevel.CAUTION -> paint(Role.WARN, " CAUTION ")
    dev.sophi.core.tools.RiskLevel.DESTRUCTIVE -> paint(Role.WARN, " DESTRUCTIVE ")
}
