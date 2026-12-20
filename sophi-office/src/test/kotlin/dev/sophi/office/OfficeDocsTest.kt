package dev.sophi.office

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import org.apache.poi.sl.usermodel.Placeholder
import org.apache.poi.xwpf.usermodel.Document

private val ONE_PIXEL_PNG = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")

private fun bytes(write: (ByteArrayOutputStream) -> Unit) = ByteArrayOutputStream().also(write).toByteArray()

class OfficeDocsTest : FunSpec({
    test("docx from Markdown round-trips headings, paragraphs, bullets, bold and a table") {
        val md = """
            # Budget 2027
            Plain **bold** words.
            - first
            - second
            1. one
            | Item | Cost |
            |---|---|
            | Rent | 1200 |
        """.trimIndent()
        val data = bytes { out -> XWPFDocument().use { it.addMarkdown(md); it.write(out) } }

        XWPFDocument(ByteArrayInputStream(data)).use { doc ->
            doc.paragraphs[0].style shouldBe "Heading1"
            doc.paragraphs[0].text shouldBe "Budget 2027"
            doc.paragraphs[1].text shouldBe "Plain bold words."
            doc.paragraphs[1].runs.single { it.text() == "bold" }.isBold shouldBe true
            doc.paragraphs[2].text shouldBe "• first"
            doc.paragraphs[4].text shouldBe "1. one"
            doc.tables.single().getRow(1).getCell(1).text shouldBe "1200"
        }
        val text = readDocx(ByteArrayInputStream(data))
        text shouldContain "# Budget 2027"
        text shouldContain "| Item | Cost |"
        text shouldContain "| Rent | 1200 |"
        text shouldNotContain "---|---|---"
    }

    test("docx replace changes text inside runs, across runs and in table cells") {
        val doc = XWPFDocument()
        doc.createParagraph().apply { createRun().setText("Hello "); createRun().setText("Wor"); createRun().setText("ld") }
        doc.createParagraph().createRun().setText("Total: old")
        doc.addMarkdown("| a |\n| old |")
        doc.replaceText("World", "There") shouldBe 1
        doc.replaceText("old", "new") shouldBe 2
        doc.paragraphs[0].text shouldBe "Hello There"
        doc.paragraphs[1].text shouldBe "Total: new"
        doc.tables[0].getRow(1).getCell(0).text shouldBe "new"
    }

    test("a pipe block of only separator lines makes no table and does not crash") {
        XWPFDocument().use { doc ->
            doc.addMarkdown("|---|---|\n|---|")
            doc.tables.size shouldBe 0
        }
    }

    test("replace across a link, a picture or differently formatted runs is refused, nothing changes") {
        val doc = XWPFDocument()
        val p = doc.createParagraph()
        p.createRun().apply { setText("Hello "); isBold = true }
        p.createRun().setText("World")
        shouldThrow<IllegalArgumentException> { doc.replaceText("o W", "o, W") }.message shouldContain "formatting"
        p.runs.size shouldBe 2
        p.runs[0].isBold shouldBe true
        p.text shouldBe "Hello World"

        val pic = doc.createParagraph()
        pic.createRun().setText("Logo ")
        pic.createRun().addPicture(ByteArrayInputStream(ONE_PIXEL_PNG), Document.PICTURE_TYPE_PNG, "x.png", 9525, 9525)
        pic.createRun().setText(" here")
        shouldThrow<IllegalArgumentException> { doc.replaceText("Logo  here", "x") }
        pic.runs[1].embeddedPictures.size shouldBe 1
    }

    test("xlsx from rows keeps numbers as numbers and makes formulas; read shows addresses and values") {
        val data = bytes { out ->
            XSSFWorkbook().use { wb ->
                wb.addSheetRows("Budget", listOf(listOf("Item", "Cost"), listOf("Rent", 1200), listOf("Food", 300.5), listOf("Total", "=SUM(B2:B3)")))
                wb.write(out)
            }
        }
        XSSFWorkbook(ByteArrayInputStream(data)).use { wb ->
            val s = wb.getSheet("Budget")
            s.getRow(1).getCell(1).numericCellValue shouldBe 1200.0
            s.getRow(3).getCell(1).cellFormula shouldBe "SUM(B2:B3)"
        }
        val text = readXlsx(ByteArrayInputStream(data))
        text shouldContain "## Sheet: Budget"
        text shouldContain "\tA\tB"
        text shouldContain "2\tRent\t1200"
        text shouldContain "4\tTotal\t1500.5 (=SUM(B2:B3))"
        readXlsx(ByteArrayInputStream(data), range = "A2:A3") shouldNotContain "Cost"
        readXlsx(ByteArrayInputStream(data), range = "A2:A3") shouldContain "3\tFood"
    }

    test("xlsx set cells and add sheet") {
        XSSFWorkbook().use { wb ->
            wb.addSheetRows("S", listOf(listOf("a", 1)))
            wb.getSheet("S").setCell("C5", "=1+1")
            wb.getSheet("S").setCell("B1", 7)
            wb.getSheet("S").setCell("A1", null)
            wb.addSheetRows("New", emptyList())
            wb.getSheet("S").getRow(4).getCell(2).cellFormula shouldBe "1+1"
            wb.getSheet("S").getRow(0).getCell(1).numericCellValue shouldBe 7.0
            wb.getSheet("S").getRow(0).getCell(0).stringCellValue shouldBe ""
            wb.getSheet("New") shouldNotBe null
        }
    }

    test("deck from an outline round-trips titles, bullets and notes") {
        val data = bytes { out ->
            writeDeck(listOf(Slide("Intro", listOf("Why", "How"), "Say hi"), Slide("End")), out)
        }
        XMLSlideShow(ByteArrayInputStream(data)).use { ppt ->
            ppt.slides.size shouldBe 2
            ppt.slides[0].title shouldBe "Intro"
            ppt.slides[1].title shouldBe "End"
        }
        val text = readPptx(ByteArrayInputStream(data))
        text shouldContain "## Slide 1: Intro"
        text shouldContain "Why\nHow"
        text shouldContain "Notes: Say hi"
        text shouldContain "## Slide 2: End"
    }

    test("decks are 16:9 and the title spans the wide slide") {
        val data = bytes { out -> writeDeck(listOf(Slide("Wide", listOf("a"))), out) }
        XMLSlideShow(ByteArrayInputStream(data)).use { ppt ->
            ppt.pageSize.width shouldBe 960
            ppt.pageSize.height shouldBe 540
            val title = ppt.slides[0].placeholders.first { it.textType == Placeholder.TITLE }
            (title.anchor.maxX > 800.0) shouldBe true
        }
    }
    test("every shape on every deck slide, layout and master lies inside the 960x540 slide") {
        val data = bytes { out -> writeDeck(listOf(Slide("Title only"), Slide("With bullets", listOf("a", "b"))), out) }
        XMLSlideShow(ByteArrayInputStream(data)).use { ppt ->
            val sheets = ppt.slides + ppt.slides.map { it.slideLayout } + ppt.slideMasters
            sheets.flatMap { sh -> sh.shapes.map { sh to it } }.forEach { (sh, shape) ->
                val a = shape.anchor
                withClue("${sh.javaClass.simpleName} ${shape.shapeName} anchor $a") {
                    (a.x >= 0.0 && a.y >= 0.0 && a.maxX <= 960.0 && a.maxY <= 540.0) shouldBe true
                }
            }
        }
    }
})


