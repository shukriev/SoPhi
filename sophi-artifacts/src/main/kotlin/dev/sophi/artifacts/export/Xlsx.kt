package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.CellValue
import dev.sophi.artifacts.kinds.Formula
import dev.sophi.artifacts.kinds.Sheet
import org.apache.poi.ss.usermodel.FormulaError
import org.apache.poi.xssf.usermodel.XSSFCell
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate

/** Column type → Excel number format: auto and number stay General. */
private val FORMATS = mapOf("currency" to "#,##0.00", "date" to "yyyy-mm-dd", "text" to "@")

private val ERRORS = mapOf("#DIV0" to FormulaError.DIV0, "#REF" to FormulaError.REF, "#NAME" to FormulaError.NAME, "#NUM" to FormulaError.NUM)

private val NUMBER = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")

/**
 * Writes [sheet] as an Excel file: the names in a bold row 1, formulas as Excel formulas (ours are a subset) with
 * their computed values cached, and column types as number formats. Excel recalculates on open.
 */
fun toXlsx(sheet: Sheet, out: Path) {
    quietPoiLogging()
    XSSFWorkbook().use { wb ->
        val s = wb.createSheet("Sheet1")
        val bold = wb.createCellStyle().apply { setFont(wb.createFont().apply { bold = true }) }
        val styles = sheet.columns.map { c ->
            FORMATS[c.type]?.let { f -> wb.createCellStyle().apply { dataFormat = wb.createDataFormat().getFormat(f) } }
        }
        val head = s.createRow(0)
        sheet.columns.forEachIndexed { i, c -> head.createCell(i).apply { setCellValue(c.name); cellStyle = bold } }
        val values = Formula.evaluate(sheet)
        sheet.rows.forEachIndexed { r, row ->
            val xr = s.createRow(r + 1)
            row.forEachIndexed { c, text ->
                if (text.isEmpty()) return@forEachIndexed
                val cell = xr.createCell(c)
                styles[c]?.let { cell.setCellStyle(it) }
                val formula = text.startsWith("=") && runCatching { cell.cellFormula = text.drop(1) }.isSuccess
                put(cell, values[r][c], text, sheet.columns[c].type, formula)
            }
        }
        // Widths from text length: autoSizeColumn needs AWT fonts, which a headless Linux may not have.
        sheet.columns.forEachIndexed { i, c ->
            val longest = (sheet.rows.map { it.getOrElse(i) { "" }.length } + c.name.length).max()
            s.setColumnWidth(i, (minOf(60, maxOf(8, longest + 2))) * 256)
        }
        wb.setForceFormulaRecalculation(true)
        Files.newOutputStream(out).use { wb.write(it) }
    }
}

/** A plain cell gets its value; a formula cell gets it as the cached result. */
private fun put(cell: XSSFCell, v: CellValue, text: String, type: String, formula: Boolean) {
    if (!formula && type == "text") return cell.setCellValue(text)
    if (!formula && type == "date") {
        runCatching { LocalDate.parse(text) }.getOrNull()?.let { return cell.setCellValue(it) }
        return cell.setCellValue(text)
    }
    when (v) {
        is CellValue.Num -> cell.setCellValue(v.v)
        is CellValue.Bool -> cell.setCellValue(v.v)
        is CellValue.Text -> if (!formula && NUMBER.matches(v.v)) cell.setCellValue(v.v.toDouble()) else cell.setCellValue(v.v)
        is CellValue.Err -> cell.setCellErrorValue(ERRORS[v.code] ?: FormulaError.VALUE)
        CellValue.Empty -> {}
    }
}
