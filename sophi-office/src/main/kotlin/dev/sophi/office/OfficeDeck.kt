package dev.sophi.office

import org.apache.poi.sl.usermodel.Placeholder
import org.apache.poi.xslf.usermodel.SlideLayout
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xslf.usermodel.XSLFTextShape
import org.apache.poi.xslf.usermodel.XSLFSheet
import org.apache.poi.xslf.usermodel.XSLFSimpleShape
import org.openxmlformats.schemas.presentationml.x2006.main.CTShape
import java.awt.Dimension
import java.awt.geom.Rectangle2D
import java.io.InputStream
import java.io.OutputStream

/** One slide of an outline: a title, bullet lines, optional speaker notes. */
data class Slide(val title: String, val bullets: List<String> = emptyList(), val notes: String? = null)

/** Writes [slides] as a .pptx on the default template (title + bullets, or title only when there are none). */
fun writeDeck(slides: List<Slide>, out: OutputStream) = XMLSlideShow().use { ppt ->
    val master = ppt.slideMasters[0]
    widen(ppt)
    for (s in slides) {
        val layout = master.getLayout(if (s.bullets.isEmpty()) SlideLayout.TITLE_ONLY else SlideLayout.TITLE_AND_CONTENT)
        val slide = ppt.createSlide(layout)
        slide.placeholders.forEach { ph ->
            when (ph.textType) {
                Placeholder.TITLE, Placeholder.CENTERED_TITLE -> ph.text = s.title
                Placeholder.BODY, Placeholder.CONTENT -> { ph.clearText(); s.bullets.forEach { ph.addNewTextParagraph().addNewTextRun().setText(it) } }
                else -> {}
            }
        }
        s.notes?.takeIf { it.isNotBlank() }?.let { notes ->
            ppt.getNotesSlide(slide).placeholders.firstOrNull { it.textType == Placeholder.BODY }?.text = notes
        }
    }
    ppt.write(out)
}

/**
 * 16:9 (960x540 pt) instead of POI's 4:3 default; the template's placeholders are stretched to match.
 * Only shapes with their own xfrm are scaled: an inheriting layout placeholder's anchor *is* the
 * master's xfrm (POI fetches it up the chain), so setting it would rescale the master once per layout.
 */
private fun widen(ppt: XMLSlideShow) {
    val old = ppt.pageSize
    val scale = 960.0 / old.width
    ppt.pageSize = Dimension(960, 540)
    val master = ppt.slideMasters[0]
    (listOf<XSLFSheet>(master) + master.slideLayouts).flatMap { it.shapes }.filterIsInstance<XSLFSimpleShape>()
        .filter { (it.xmlObject as? CTShape)?.spPr?.isSetXfrm == true }.forEach { s ->
        s.anchor = s.anchor.let { Rectangle2D.Double(it.x * scale, it.y, it.width * scale, it.height) }
    }
}

/** Each slide as `## Slide n: title`, its other text, then `Notes: …` when it has speaker notes. */
fun readPptx(input: InputStream): String = pptxSlides(input).joinToString("\n\n")

/** [readPptx]'s slides, one string each. */
fun pptxSlides(input: InputStream): List<String> = XMLSlideShow(input).use { ppt ->
    ppt.slides.mapIndexed { i, slide ->
        val title = slide.title.orEmpty()
        val body = slide.shapes.filterIsInstance<XSLFTextShape>()
            .filter { it.textType != Placeholder.TITLE && it.textType != Placeholder.CENTERED_TITLE }
            .map { it.text.trim() }.filter { it.isNotEmpty() }
        val notes = slide.notes?.placeholders?.filter { it.textType == Placeholder.BODY }
            ?.joinToString("\n") { it.text.trim() }?.takeIf { it.isNotBlank() }
        listOfNotNull("## Slide ${i + 1}: $title", body.joinToString("\n").takeIf { it.isNotEmpty() }, notes?.let { "Notes: $it" })
            .joinToString("\n")
    }
}
