package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Column
import dev.sophi.artifacts.kinds.Sheet
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.nio.file.Files
import java.time.LocalDate

class XlsxTest : FunSpec({
    val sheet = Sheet(
        listOf(Column("Item", "text"), Column("Cost", "currency"), Column("Qty", "number"), Column("Total"), Column("Due", "date"), Column("Flag")),
        listOf(
            listOf("Rent", "1200.5", "2", "=B2*C2", "2027-01-31", "=D2>1000"),
            listOf("007", "10", "3", "=ROUND(B3*C3,0)&\" x\"", "soon", "=1/0"),
            listOf("Loop", "=B5", "=B4", "", "", "=SUM(D2:D2)"),
        ),
    )
    val file = tempdir().toPath().resolve("s.xlsx")
    toXlsx(sheet, file)
    val wb = Files.newInputStream(file).use { XSSFWorkbook(it) }
    val s = wb.getSheetAt(0)
    fun cell(ref: String) = s.getRow(ref.drop(1).toInt() - 1).getCell(ref[0] - 'A')

    test("the header row is bold and holds the column names") {
        s.getRow(0).map { it.stringCellValue } shouldBe listOf("Item", "Cost", "Qty", "Total", "Due", "Flag")
        wb.getFontAt(cell("A1").cellStyle.fontIndex).bold shouldBe true
    }

    test("formulas round-trip as Excel formulas with their cached values") {
        cell("D2").cellType shouldBe CellType.FORMULA
        cell("D2").cellFormula shouldBe "B2*C2"
        cell("D2").numericCellValue shouldBe 2401.0
        cell("D3").cellFormula shouldBe "ROUND(B3*C3,0)&\" x\""
        cell("D3").stringCellValue shouldBe "30 x"
        cell("F2").booleanCellValue shouldBe true
        cell("F3").cachedFormulaResultType shouldBe CellType.ERROR
        cell("F4").numericCellValue shouldBe 2401.0
    }

    test("values keep their kind: text stays text, numbers are numbers, ISO dates are dates") {
        cell("A3").stringCellValue shouldBe "007"
        cell("B2").numericCellValue shouldBe 1200.5
        DateUtil.isCellDateFormatted(cell("E2")) shouldBe true
        cell("E2").localDateTimeCellValue.toLocalDate() shouldBe LocalDate.of(2027, 1, 31)
        cell("E3").stringCellValue shouldBe "soon"
    }

    test("column types become number formats") {
        cell("B2").cellStyle.dataFormatString shouldBe "#,##0.00"
        cell("A2").cellStyle.dataFormatString shouldBe "@"
        cell("E2").cellStyle.dataFormatString shouldBe "yyyy-mm-dd"
    }

    test("Excel recalculates on open") { wb.forceFormulaRecalculation shouldBe true }
})
