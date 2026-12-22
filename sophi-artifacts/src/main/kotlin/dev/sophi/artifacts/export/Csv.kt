package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.CellValue
import dev.sophi.artifacts.kinds.Formula
import dev.sophi.artifacts.kinds.Sheet
import dev.sophi.artifacts.kinds.numText

/** Characters that make a spreadsheet run a cell as a formula (CSV injection). */
private val RUNS = setOf('=', '+', '-', '@', '\t', '\r')

/** One CSV field: computed values, text that would run as a formula gets a leading `'`, quoted per RFC 4180. */
fun csvField(v: CellValue): String {
    val s = when (v) {
        is CellValue.Num -> numText(v.v)
        is CellValue.Bool -> if (v.v) "TRUE" else "FALSE"
        is CellValue.Err -> v.code
        CellValue.Empty -> ""
        is CellValue.Text -> if (v.v.isNotEmpty() && v.v[0] in RUNS) "'${v.v}" else v.v
    }
    return if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"${s.replace("\"", "\"\"")}\"" else s
}

/** [sheet] as CSV (RFC 4180, CRLF) in UTF-8 with a BOM, so Excel reads it as UTF-8: the names, then the values. */
fun toCsv(sheet: Sheet): ByteArray {
    val rows = listOf(sheet.columns.map { CellValue.Text(it.name) }) + Formula.evaluate(sheet)
    return ("\uFEFF" + rows.joinToString("") { r -> r.joinToString(",") { csvField(it) } + "\r\n" }).toByteArray()
}
