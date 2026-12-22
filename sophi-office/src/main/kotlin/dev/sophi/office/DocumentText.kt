package dev.sophi.office

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper

/** The file types [documentText] reads (knowledge stores index these). */
val DOCUMENT_EXTENSIONS = setOf("pdf", "docx", "xlsx", "pptx", "md", "markdown", "txt", "csv")

/**
 * A document's text, pages separated by form feed: PDF pages, pptx slides, xlsx sheets. docx and text files are
 * one page. A PDF without a text layer (a scan) gives blank pages. Throws on an unreadable file (encrypted, corrupt).
 */
fun documentText(relPath: String, bytes: ByteArray): String = when (relPath.substringAfterLast('.').lowercase()) {
    "pdf" -> Loader.loadPDF(bytes).use { doc ->
        val stripper = PDFTextStripper()
        (1..doc.numberOfPages).joinToString("\u000C") { n -> stripper.startPage = n; stripper.endPage = n; stripper.getText(doc).trim() }
    }
    "pptx" -> pptxSlides(bytes.inputStream()).joinToString("\u000C")
    "xlsx" -> xlsxSheets(bytes.inputStream()).joinToString("\u000C")
    "docx" -> readDocx(bytes.inputStream())
    else -> String(bytes, Charsets.UTF_8)
}
