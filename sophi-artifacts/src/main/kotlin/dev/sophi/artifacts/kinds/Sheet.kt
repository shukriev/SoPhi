package dev.sophi.artifacts.kinds

import kotlinx.serialization.Serializable

/** A table. Each cell is text: a number ("12.5"), words, or a formula ("=SUM(B2:B9)"). Row 1 is the column names. */
@Serializable
data class Sheet(val columns: List<Column>, val rows: List<List<String>>)

/** [type] only changes how numbers show and export; formulas work the same in every type. */
@Serializable
data class Column(val name: String, val type: String = "auto")

val COLUMN_TYPES = listOf("auto", "number", "text", "date", "currency")
const val MAX_SHEET_ROWS = 2000
const val MAX_SHEET_COLUMNS = 50
const val MAX_SHEET_BYTES = 100 * 1024

private val CANONICAL = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")
private val SEPARATED = Regex("^\\d[\\d.,]*\\d$")
private const val CURRENCY = "€$£¥"
private const val SPACES = " \u00a0\u202f"
private val SPACE_GROUPED = Regex("^\\d{1,3}([ \u00a0\u202f'])\\d{3}(\\1\\d{3})*([.,]\\d+)?$")

/**
 * The cell import rule: [text] as a canonical number ("1234.5"), or null when it isn't one. Spaces (also no-break and
 * narrow no-break) and `'` are digit grouping. With both `.` and `,`, the last one is the decimal mark. With only `,`:
 * one comma not followed by exactly three digits is a decimal comma ("1,5"), otherwise commas group ("1,234" is
 * 1234). Several dots group ("1.234.567"); one dot is a decimal point. Grouped digits come in threes, so a phone
 * number ("+44 20 7946 0958") stays text, as does anything starting with `'`. Spaces around the number and its sign
 * are dropped. With [currency], one €, $, £ or ¥ before or after the number is dropped. Percentages are not numbers.
 */
fun canonicalNumber(text: String, currency: Boolean): String? {
    var s = text.trim { it in SPACES }
    val sign = if (s.startsWith("-")) "-" else ""
    if (s.startsWith("-") || s.startsWith("+")) s = s.drop(1).trimStart { it in SPACES }
    if (currency && s.isNotEmpty()) {
        if (s.first() in CURRENCY) s = s.drop(1) else if (s.last() in CURRENCY) s = s.dropLast(1)
        s = s.trim { it in SPACES }
    }
    SPACE_GROUPED.matchEntire(s)?.let { m -> return sign + s.replace(m.groupValues[1], "").replace(',', '.') }
    if (CANONICAL.matches(s) && s[0] != '+' && s[0] != '-') return sign + s
    if (!SEPARATED.matches(s)) return null
    val dots = s.count { it == '.' }
    val commas = s.count { it == ',' }
    val (group, decimal) = when {
        dots > 0 && commas > 0 -> if (s.lastIndexOf('.') > s.lastIndexOf(',')) ',' to '.' else '.' to ','
        commas == 1 && !Regex(",\\d{3}$").containsMatchIn(s) -> null to ','
        commas > 0 -> ',' to null
        dots > 1 -> '.' to null
        else -> return null
    }
    if (decimal != null && s.count { it == decimal } != 1) return null
    val whole = if (decimal != null) s.substringBefore(decimal) else s
    val fraction = if (decimal != null) s.substringAfter(decimal) else null
    if (group != null) {
        val groups = whole.split(group)
        if (groups[0].length !in 1..3 || groups.drop(1).any { it.length != 3 }) return null
    }
    return sign + (if (group != null) whole.replace(group.toString(), "") else whole) + (fraction?.let { ".$it" } ?: "")
}

private val JSON_PUNCTUATION = Regex("""[\[\]{}",:\s]*[\[\]{}"][\[\]{}",:\s]*""")
private val ARRAY_SEAM = Regex("""\]\s*,\s*\[""")

/** A cell that is only JSON punctuation (`], [`, `{`, `"`), or holds the seam between two arrays: a broken row. */
internal fun isJsonPiece(text: String): Boolean = JSON_PUNCTUATION.matches(text) || ARRAY_SEAM.containsMatchIn(text)

// ponytail: by name only; a user who types a given total under "Total" gets one retry, add an opt-out if that bites.
private val WORKED_OUT = Regex("""\b(total|subtotal|sum|average|profit|difference|balance)\b""", RegexOption.IGNORE_CASE)
private val TOTAL_ROW = Regex("""^\s*(\w+\s+)?(total|subtotal|sum|average)\s*:?\s*$""", RegexOption.IGNORE_CASE)

/** A number typed where it is worked out from other cells: in a row labelled Total/Sum/Average or a Profit/Total column. */
private fun Sheet.typedWorkedOut(r: Int, c: Int, text: String): Boolean = !text.startsWith("=") &&
    c > 0 && text.isNotBlank() && canonicalNumber(text, currency = true) != null &&
        (WORKED_OUT.containsMatchIn(columns.getOrNull(c)?.name.orEmpty()) || TOTAL_ROW.matches(rows[r].getOrNull(0).orEmpty()))

internal fun Sheet.problems(): List<String> = buildList {
    if (columns.size !in 1..MAX_SHEET_COLUMNS) add("a sheet needs 1 to $MAX_SHEET_COLUMNS columns (got ${columns.size})")
    if (rows.size > MAX_SHEET_ROWS) add("a sheet has at most $MAX_SHEET_ROWS rows (got ${rows.size})")
    val seen = HashSet<String>()
    columns.forEachIndexed { i, c ->
        val at = "column ${columnLetters(i)}"
        if (c.name.isBlank()) add("$at needs a name")
        else if (!seen.add(c.name.trim().lowercase())) add("$at: the name \"${c.name}\" is used twice")
        if (c.type !in COLUMN_TYPES) add("$at: type \"${c.type}\" must be one of ${COLUMN_TYPES.joinToString()}")
    }
    rows.forEachIndexed { r, row ->
        if (row.size != columns.size) add("row ${r + 2} has ${row.size} cells; it needs ${columns.size}, one per column (use \"\" for an empty cell)")
        row.forEachIndexed { c, text ->
            if (text.startsWith("=")) Formula.problem(text)?.let { add("${columnLetters(c)}${r + 2}: $it") }
            else if (isJsonPiece(text)) add(
                "${columnLetters(c)}${r + 2}: \"$text\" looks like a piece of the JSON, not a value. Each row is one array " +
                    "of cell strings, e.g. [\"Mon\", \"3\"]; write the rows again with the value itself in this cell",
            )
        }
    }
}

/** Rows that are the column names again (every cell, case and spaces aside): row 1 already is. */
private fun Sheet.headerRepeats(): List<String> {
    val names = columns.map { it.name.trim().lowercase() }
    return rows.mapIndexedNotNull { r, row ->
        if (row.map { it.trim().lowercase() } != names) null
        else "row ${r + 2} repeats the column names; row 1 is already the names, so start rows with the values"
    }
}

/** Only for what the model writes: a person may type a total by hand in the browser. */
internal fun Sheet.typedTotals(): List<String> = headerRepeats() + rows.flatMapIndexed { r, row ->
    row.mapIndexedNotNull { c, text ->
        val at = "${columnLetters(c)}${r + 2}"
        if (typedWorkedOut(r, c, text)) return@mapIndexedNotNull "$at: \"$text\" is worked out from other cells, so write it " +
            "as a formula (e.g. =SUM(B2:B5) or =B2-C2), not a typed number"
        if (!text.startsWith("=")) return@mapIndexedNotNull null
        val past = Formula.reach(text).firstOrNull { (col, row) -> col >= columns.size || row > rows.size + 1 } ?: return@mapIndexedNotNull null
        "$at: $text points at ${columnLetters(past.first)}${past.second}, but the sheet has columns A to " +
            "${columnLetters(columns.size - 1)} and rows 2 to ${rows.size + 1}; point only at cells that hold the values"
    }
}

/** Names trimmed; in number, currency and auto columns, numbers written the local way become canonical. */
internal fun Sheet.withDefaults(): Sheet {
    val cols = columns.map { it.copy(name = it.name.trim()) }
    return Sheet(cols, rows.map { row ->
        row.mapIndexed { c, text ->
            val type = cols.getOrNull(c)?.type ?: "text"
            if (type == "text" || type == "date" || text.startsWith("=")) text
            else canonicalNumber(text, currency = type != "auto") ?: text
        }
    })
}
