package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.CellValue
import dev.sophi.artifacts.kinds.Column
import dev.sophi.artifacts.kinds.Sheet
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class CsvTest : FunSpec({
    val sheet = Sheet(
        listOf(Column("Item"), Column("Cost", "currency"), Column("Note")),
        listOf(
            listOf("Rent", "1200.50", "=\"a, \"\"b\"\"\""),
            listOf("=1+1", "=B2*2", "line one\nline two"),
            listOf("+cmd", "-5", "@SUM(A1)"),
            listOf("-x", "=1/0", ""),
        ),
    )
    val bytes = toCsv(sheet)
    val text = bytes.decodeToString()

    test("UTF-8 with a BOM, so Excel reads it as UTF-8") {
        bytes.take(3) shouldBe listOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    }

    test("RFC 4180: CRLF lines, quotes around commas, quotes and line breaks, doubled quotes; values, not formulas") {
        text.removePrefix("\uFEFF") shouldBe "Item,Cost,Note\r\n" +
            "Rent,1200.5,\"a, \"\"b\"\"\"\r\n" +
            "2,2401,\"line one\nline two\"\r\n" +
            "'+cmd,-5,'@SUM(A1)\r\n" +
            "'-x,#DIV0,\r\n"
    }

    test("text that a spreadsheet would run as a formula gets a leading quote; numbers don't") {
        csvField(CellValue.Text("=HYPERLINK(\"x\")")) shouldBe "\"'=HYPERLINK(\"\"x\"\")\""
        csvField(CellValue.Text("\tcmd")) shouldBe "'\tcmd"
        csvField(CellValue.Text("plain")) shouldBe "plain"
    }
})
