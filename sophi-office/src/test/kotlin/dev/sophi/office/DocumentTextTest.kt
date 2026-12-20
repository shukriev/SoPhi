package dev.sophi.office

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import java.io.ByteArrayOutputStream

/** A PDF with one page per entry; a null entry is a page without a text layer (like a scan). */
fun pdf(vararg pages: String?): ByteArray = PDDocument().use { doc ->
    for (text in pages) {
        val page = PDPage().also { doc.addPage(it) }
        if (text == null) continue
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText(); cs.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
            cs.newLineAtOffset(72f, 700f); cs.showText(text); cs.endText()
        }
    }
    ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
}

private fun bytes(write: (ByteArrayOutputStream) -> Unit) = ByteArrayOutputStream().also(write).toByteArray()

class DocumentTextTest : FunSpec({
    test("a PDF gives one form-feed-separated page per page") {
        val pages = documentText("a.pdf", pdf("Walrus tusks grow", "Narwhal horns spiral")).split('\u000C')
        pages.size shouldBe 2
        pages[0] shouldContain "Walrus tusks grow"
        pages[1] shouldContain "Narwhal horns spiral"
    }

    test("a PDF without a text layer gives blank pages") {
        documentText("scan.pdf", pdf(null, null)).isBlank() shouldBe true
    }

    test("pptx splits per slide, xlsx per sheet, docx and text as one page") {
        val deck = bytes { writeDeck(listOf(Slide("Intro", listOf("hello")), Slide("Costs", listOf("rent"))), it) }
        documentText("d.pptx", deck).split('\u000C').map { it.lines().first() } shouldBe listOf("## Slide 1: Intro", "## Slide 2: Costs")
        val book = bytes { out -> XSSFWorkbook().use { it.addSheetRows("Q1", listOf(listOf("rent", 10))); it.addSheetRows("Q2", listOf(listOf("food", 5))); it.write(out) } }
        val sheets = documentText("b.xlsx", book).split('\u000C')
        sheets.map { it.lines().first() } shouldBe listOf("## Sheet: Q1", "## Sheet: Q2")
        val doc = bytes { out -> XWPFDocument().use { it.addMarkdown("# Plan\nBuy a boat"); it.write(out) } }
        documentText("p.docx", doc) shouldBe "# Plan\nBuy a boat"
        documentText("n.md", "héllo".toByteArray()) shouldBe "héllo"
        DOCUMENT_EXTENSIONS shouldContainAll listOf("pdf", "docx", "xlsx", "pptx", "md", "txt", "csv")
    }
})
