package dev.sophi.office

import org.apache.poi.ss.usermodel.Cell
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.Sheet
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.ss.util.CellReference
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFRun
import org.apache.poi.xwpf.usermodel.XWPFStyle
import org.apache.poi.xwpf.usermodel.XWPFTable
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType
import java.io.InputStream
import java.math.BigInteger

// ---------- docx ----------

/** Paragraphs as text (headings as `#`), tables as Markdown pipe tables, in document order. */
fun readDocx(input: InputStream): String = XWPFDocument(input).use { doc ->
    doc.bodyElements.mapNotNull { el ->
        when (el) {
            is XWPFParagraph -> {
                val level = el.style?.removePrefix("Heading")?.toIntOrNull()
                if (level != null) "#".repeat(level) + " " + el.text else el.text
            }
            is XWPFTable -> el.rows.mapIndexed { i, row ->
                val line = row.tableCells.joinToString(" | ", "| ", " |") { it.text }
                if (i == 0) line + "\n" + row.tableCells.joinToString("|", "|", "|") { "---" } else line
            }.joinToString("\n")
            else -> null
        }
    }.joinToString("\n")
}

private fun XWPFDocument.ensureHeadingStyles() {
    val styles = styles ?: createStyles()
    for (n in 1..3) {
        if (styles.styleExist("Heading$n")) continue
        val ct = CTStyle.Factory.newInstance().apply {
            styleId = "Heading$n"
            type = STStyleType.PARAGRAPH
            addNewName().`val` = "heading $n"
            addNewQFormat()
            addNewPPr().addNewOutlineLvl().`val` = BigInteger.valueOf(n - 1L)
            addNewRPr().apply { addNewB(); addNewSz().`val` = BigInteger.valueOf(36L - 4 * n) }
        }
        styles.addStyle(XWPFStyle(ct))
    }
}

private val TABLE_RULE = Regex("""^\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?$""")
private val NUMBERED = Regex("""^(\d+)\.\s+(.*)""")

private fun XWPFParagraph.addInline(text: String) {
    // `**bold**` only; other Markdown stays literal text.
    text.split("**").forEachIndexed { i, part -> if (part.isNotEmpty()) createRun().apply { setText(part); isBold = i % 2 == 1 } }
}

private fun cells(line: String) = line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

/**
 * Appends Markdown: `#`..`###` headings, `-`/`*` bullets, `1.` items, pipe tables, plain paragraphs, `**bold**`.
 * ponytail: lists are "• "/"1. " text, not Word numbering; add a numbering part if real list styles are wanted.
 */
fun XWPFDocument.addMarkdown(markdown: String) {
    val lines = markdown.lines()
    var i = 0
    while (i < lines.size) {
        val line = lines[i].trim()
        when {
            line.isEmpty() -> i++
            line.startsWith("|") -> {
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].trim().startsWith("|")) {
                    if (!TABLE_RULE.matches(lines[i].trim())) rows += cells(lines[i])
                    i++
                }
                if (rows.isEmpty()) continue
                val cols = rows.maxOf { it.size }
                val table = createTable(rows.size, cols)
                rows.forEachIndexed { r, row -> row.forEachIndexed { c, v -> table.getRow(r).getCell(c).text = v } }
            }
            else -> {
                val p = createParagraph()
                val heading = Regex("""^(#{1,6})\s+(.*)""").find(line)
                val numbered = NUMBERED.find(line)
                when {
                    heading != null -> {
                        ensureHeadingStyles()
                        p.style = "Heading" + heading.groupValues[1].length.coerceAtMost(3)
                        p.addInline(heading.groupValues[2])
                    }
                    line.startsWith("- ") || line.startsWith("* ") -> { p.indentationLeft = 360; p.addInline("• " + line.drop(2).trim()) }
                    numbered != null -> { p.indentationLeft = 360; p.addInline(numbered.groupValues[1] + ". " + numbered.groupValues[2]) }
                    else -> p.addInline(line)
                }
                i++
            }
        }
    }
}

private fun XWPFParagraph.replaceIn(find: String, with: String): Int {
    val count = text.split(find).size - 1
    if (count == 0) return 0
    if (runs.any { (it.text() ?: "").contains(find) } && runs.sumOf { (it.text() ?: "").split(find).size - 1 } == count) {
        runs.forEach { r -> r.text()?.takeIf { find in it }?.let { r.setText(it.replace(find, with), 0) } }
    } else {
        // The match spans runs: merging is only safe when they are plain text runs formatted alike.
        val plain = runs.all { r -> r.javaClass == XWPFRun::class.java && r.ctr.domNode.childNodes.let { n -> (0 until n.length).all { n.item(it).localName in setOf(null, "rPr", "t") } } }
        val formats = runs.map { it.ctr.rPr?.xmlText() ?: "" }.toSet()
        require(plain && formats.size <= 1) {
            "Can't replace \"$find\": it runs across text with different formatting, a link or a picture. " +
                "Replace a shorter piece that sits inside one stretch of formatting."
        }
        val full = text.replace(find, with)
        while (runs.size > 1) removeRun(runs.size - 1)
        (runs.firstOrNull() ?: createRun()).setText(full, 0)
    }
    return count
}

/** Replaces every [find] in body paragraphs and table cells; returns how many were replaced. */
fun XWPFDocument.replaceText(find: String, with: String): Int {
    require(find.isNotEmpty()) { "replace: 'find' is empty" }
    val inTables = tables.flatMap { t -> t.rows.flatMap { r -> r.tableCells.flatMap { it.paragraphs } } }
    return (paragraphs + inTables).sumOf { it.replaceIn(find, with) }
}

// ---------- xlsx ----------

/** Puts [value] in [ref] (A1): numbers and booleans as such, `=…` as a formula, null as empty text. */
fun Sheet.setCell(ref: String, value: Any?) {
    val at = CellReference(ref)
    require(at.row >= 0 && at.col >= 0) { "Not a cell address: $ref" }
    val cell = (getRow(at.row) ?: createRow(at.row)).let { it.getCell(at.col.toInt()) ?: it.createCell(at.col.toInt()) }
    when (value) {
        null -> cell.setCellValue("")
        is Number -> cell.setCellValue(value.toDouble())
        is Boolean -> cell.setCellValue(value)
        else -> value.toString().let { if (it.startsWith("=") && it.length > 1) cell.cellFormula = it.drop(1) else cell.setCellValue(it) }
    }
}

/** Adds sheet [name] filled with [rows] from A1. */
fun XSSFWorkbook.addSheetRows(name: String, rows: List<List<Any?>>) {
    require(getSheet(name) == null) { "Sheet already exists: $name" }
    val sheet = createSheet(name)
    rows.forEachIndexed { r, row ->
        row.forEachIndexed { c, v -> sheet.setCell(CellReference(r, c).formatAsString(), v) }
    }
}

/**
 * One block per sheet ([sheet] = only that one): a header of column letters, then each non-empty row as
 * `rowNumber<TAB>cells…`. Formulas show their value and the formula. [range] is A1 notation, e.g. `B2:D10`.
 */
fun readXlsx(input: InputStream, sheet: String? = null, range: String? = null): String = xlsxSheets(input, sheet, range).joinToString("\n\n")

/** [readXlsx]'s sheet blocks, one string each. */
fun xlsxSheets(input: InputStream, sheet: String? = null, range: String? = null): List<String> = XSSFWorkbook(input).use { wb ->
    val fmt = DataFormatter()
    val eval = wb.creationHelper.createFormulaEvaluator()
    val sheets = if (sheet == null) wb.toList() else listOf(wb.getSheet(sheet)
        ?: throw IllegalArgumentException("No sheet '$sheet'; sheets: ${wb.joinToString { it.sheetName }}"))
    fun show(c: Cell?): String = when {
        c == null -> ""
        c.cellType == org.apache.poi.ss.usermodel.CellType.FORMULA ->
            "${runCatching { fmt.formatCellValue(c, eval) }.getOrDefault("?")} (=${c.cellFormula})"
        else -> fmt.formatCellValue(c)
    }
    sheets.map { s ->
        val area = range?.let { CellRangeAddress.valueOf(it) }
        val firstRow = area?.firstRow ?: s.firstRowNum.coerceAtLeast(0)
        val lastRow = area?.lastRow ?: s.lastRowNum
        val firstCol = area?.firstColumn ?: 0
        val lastCol = area?.lastColumn ?: ((firstRow..lastRow).maxOfOrNull { s.getRow(it)?.lastCellNum?.toInt() ?: 0 } ?: 0) - 1
        val header = (firstCol..lastCol).joinToString("\t", "\t") { CellReference.convertNumToColString(it) }
        val rows = (firstRow..lastRow).mapNotNull { r ->
            val row = s.getRow(r) ?: return@mapNotNull null
            val values = (firstCol..lastCol).map { show(row.getCell(it)) }
            if (values.all { it.isEmpty() }) null else "${r + 1}\t" + values.joinToString("\t")
        }
        "## Sheet: ${s.sheetName}\n" + if (rows.isEmpty()) "(empty)" else header + "\n" + rows.joinToString("\n")
    }
}
