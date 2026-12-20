package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Deck
import dev.sophi.artifacts.kinds.Diagram
import dev.sophi.artifacts.kinds.Slide
import org.apache.poi.sl.usermodel.PictureData
import org.apache.poi.sl.usermodel.Placeholder
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign
import org.apache.poi.sl.usermodel.TextShape.TextAutofit
import org.apache.poi.xslf.usermodel.SlideLayout
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xslf.usermodel.XSLFSlide
import org.apache.poi.xslf.usermodel.XSLFTextShape
import java.awt.Color
import java.awt.Dimension
import java.awt.geom.Rectangle2D
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.ceil
import kotlin.math.min

// A 16:9 page in points, and where things go on it.
private const val W = 960.0
private const val H = 540.0
private const val M = 48.0
private val TITLE_BOX = Rectangle2D.Double(M, 28.0, W - 2 * M, 84.0)
private val BODY_BOX = Rectangle2D.Double(M, 124.0, W - 2 * M, H - 124.0 - 36.0)
private const val GAP = 32.0
private const val MIN_PT = 14.0

private val DARK_BG = Color(0x1c, 0x1c, 0x22)
private val DARK_FG = Color(0xf2, 0xf2, 0xf5)

/**
 * The biggest size from [start] down to 14 pt at which [lines] are likely to fit [box] (a rough measure: CJK is one
 * em wide, other text about half). Below 14 pt the text wraps and PowerPoint's own shrink-on-overflow takes over.
 */
internal fun fitSize(lines: List<String>, box: Rectangle2D, start: Double): Double {
    val inner = box.width - 20
    fun height(pt: Double) = lines.sumOf { line ->
        val w = line.sumOf { c -> if (c.code >= 0x2E80) pt else pt * 0.55 }
        maxOf(1.0, ceil(w / inner)) * pt * 1.2 + pt * 0.3
    }
    return generateSequence(start) { it - 2 }.takeWhile { it >= MIN_PT }.firstOrNull { height(it) <= box.height - 10 } ?: MIN_PT
}

/** POI logs through log4j-api; with no log4j behind it, it would print a warning on every first export. */
internal fun quietPoiLogging() {
    if (System.getProperty("log4j2.loggerContextFactory") == null) {
        System.setProperty("log4j2.loggerContextFactory", "org.apache.logging.log4j.simple.SimpleLoggerContextFactory")
    }
}

/**
 * Writes [deck] as a PowerPoint file. A diagram or chart slide shows its picture from [diagramPngs] (by artifact id, made
 * by the page), else a
 * list of the boxes in [diagrams], else a line saying it isn't available. Notes go into the speaker notes.
 */
fun toPptx(deck: Deck, diagramPngs: Map<String, ByteArray>, out: Path, diagrams: Map<String, Diagram> = emptyMap()) {
    quietPoiLogging()
    XMLSlideShow().use { ppt ->
        ppt.pageSize = Dimension(W.toInt(), H.toInt())
        val master = ppt.slideMasters.first()
        val dark = deck.theme == "dark"
        for (s in deck.slides) {
            val slide = when (s.layout) {
                "title" -> titleSlide(ppt.createSlide(master.getLayout(SlideLayout.TITLE)), s)
                "bullets" -> content(ppt.createSlide(master.getLayout(SlideLayout.TITLE_AND_CONTENT)), s.title, listOf(s.bullets.orEmpty()))
                "two-column" -> content(ppt.createSlide(master.getLayout(SlideLayout.TWO_OBJ)), s.title, listOf(s.left.orEmpty(), s.right.orEmpty()))
                "diagram", "chart" -> diagramSlide(ppt, ppt.createSlide(master.getLayout(SlideLayout.TITLE_AND_CONTENT)), s, diagramPngs, diagrams)
                else -> quoteSlide(ppt.createSlide(master.getLayout(SlideLayout.BLANK)), s)
            }
            if (dark) {
                slide.background.fillColor = DARK_BG
                slide.shapes.filterIsInstance<XSLFTextShape>().forEach { t -> t.textParagraphs.forEach { p -> p.textRuns.forEach { it.setFontColor(DARK_FG) } } }
            }
            s.notes?.takeIf { it.isNotBlank() }?.let { notes ->
                ppt.getNotesSlide(slide).placeholders.firstOrNull { it.placeholder == Placeholder.BODY }?.text = notes
            }
        }
        Files.newOutputStream(out).use { ppt.write(it) }
    }
}

private fun XSLFSlide.placeholder(vararg types: Placeholder) = placeholders.filter { it.placeholder in types }

private fun XSLFTextShape.fill(lines: List<String>, box: Rectangle2D, start: Double) {
    anchor = box
    clearText()
    val pt = fitSize(lines, box, start)
    for (line in lines) addNewTextParagraph().addNewTextRun().apply { setText(line); fontSize = pt }
    wordWrap = true
    textAutofit = TextAutofit.NORMAL
}

/** The title placeholder holds [title]; with none it's removed, so the slide has no empty "Click to add title". */
private fun XSLFSlide.setTitle(title: String?, box: Rectangle2D = TITLE_BOX, start: Double = 40.0) {
    val ph = placeholder(Placeholder.TITLE, Placeholder.CENTERED_TITLE).firstOrNull() ?: return
    if (title.isNullOrBlank()) removeShape(ph) else ph.fill(listOf(title), box, start)
}

private fun titleSlide(slide: XSLFSlide, s: Slide): XSLFSlide {
    slide.setTitle(s.title, Rectangle2D.Double(M, 150.0, W - 2 * M, 150.0), 54.0)
    val sub = slide.placeholder(Placeholder.SUBTITLE, Placeholder.BODY).firstOrNull()
    if (sub != null) {
        if (s.subtitle.isNullOrBlank()) slide.removeShape(sub) else sub.fill(listOf(s.subtitle), Rectangle2D.Double(M, 310.0, W - 2 * M, 90.0), 28.0)
    }
    return slide
}

/** Title and one or two columns of bullets, in the layout's own content placeholders. */
private fun content(slide: XSLFSlide, title: String?, columns: List<List<String>>): XSLFSlide {
    slide.setTitle(title)
    val bodies = slide.placeholder(Placeholder.BODY, Placeholder.CONTENT)
    val colW = (BODY_BOX.width - GAP * (columns.size - 1)) / columns.size
    bodies.forEachIndexed { i, ph ->
        val items = columns.getOrNull(i) ?: run { slide.removeShape(ph); return@forEachIndexed }
        ph.fill(items, Rectangle2D.Double(BODY_BOX.x + i * (colW + GAP), BODY_BOX.y, colW, BODY_BOX.height), 28.0)
    }
    return slide
}

private fun diagramSlide(ppt: XMLSlideShow, slide: XSLFSlide, s: Slide, pngs: Map<String, ByteArray>, diagrams: Map<String, Diagram>): XSLFSlide {
    val png = (s.diagram ?: s.chart)?.let { pngs[it] }
    if (png == null) {
        val boxes = s.diagram?.let { diagrams[it] }?.nodes?.map { it.label }
        val missing = if (s.chart != null) "Chart ${s.chart} isn't available." else "Diagram ${s.diagram} isn't available."
        return content(slide, s.title, listOf(boxes ?: listOf(missing)))
    }
    slide.setTitle(s.title)
    slide.placeholder(Placeholder.BODY, Placeholder.CONTENT).forEach { slide.removeShape(it) }
    val data = ppt.addPicture(png, PictureData.PictureType.PNG)
    val box = if (s.title.isNullOrBlank()) Rectangle2D.Double(M, M, W - 2 * M, H - 2 * M) else BODY_BOX
    val img = data.imageDimension
    val k = min(box.width / img.width, box.height / img.height)
    val w = img.width * k
    val h = img.height * k
    slide.createPicture(data).anchor = Rectangle2D.Double(box.x + (box.width - w) / 2, box.y + (box.height - h) / 2, w, h)
    return slide
}

/** A big centred quote, and its attribution under it. */
private fun quoteSlide(slide: XSLFSlide, s: Slide): XSLFSlide {
    val box = Rectangle2D.Double(M * 2, 110.0, W - 4 * M, 260.0)
    slide.createTextBox().apply {
        fill(listOf("“${s.quote.orEmpty()}”"), box, 44.0)
        textParagraphs.forEach { it.textAlign = TextAlign.CENTER }
        verticalAlignment = org.apache.poi.sl.usermodel.VerticalAlignment.MIDDLE
    }
    s.subtitle?.takeIf { it.isNotBlank() }?.let { by ->
        slide.createTextBox().apply {
            fill(listOf("— $by"), Rectangle2D.Double(M * 2, 390.0, W - 4 * M, 60.0), 24.0)
            textParagraphs.forEach { it.textAlign = TextAlign.CENTER }
        }
    }
    return slide
}
