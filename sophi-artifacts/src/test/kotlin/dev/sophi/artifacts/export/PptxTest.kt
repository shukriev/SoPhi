package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Deck
import dev.sophi.artifacts.kinds.Diagram
import dev.sophi.artifacts.kinds.Node
import dev.sophi.artifacts.kinds.Slide
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.doubles.shouldBeLessThanOrEqual
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.apache.poi.xslf.usermodel.XMLSlideShow
import org.apache.poi.xslf.usermodel.XSLFPictureShape
import org.apache.poi.xslf.usermodel.XSLFSlide
import org.apache.poi.xslf.usermodel.XSLFTextShape
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

private fun open(p: Path) = Files.newInputStream(p).use { XMLSlideShow(it) }
private fun XSLFSlide.texts() = shapes.filterIsInstance<XSLFTextShape>().map { it.text }
private fun XSLFSlide.notesText() = notes?.shapes?.filterIsInstance<XSLFTextShape>()?.joinToString("\n") { it.text }.orEmpty()

private fun png(w: Int, h: Int): ByteArray =
    ByteArrayOutputStream().also { ImageIO.write(BufferedImage(w, h, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()

class PptxTest : FunSpec({
    val deck = Deck(theme = "light", slides = listOf(
        Slide("s1", "title", title = "Payments, rebuilt", subtitle = "Q1 plan", notes = "Welcome everyone."),
        Slide("s2", "bullets", title = "Why now", bullets = listOf("Checkout fails", "Two processors")),
        Slide("s3", "two-column", title = "Today vs next", left = listOf("Manual"), right = listOf("Self-serve")),
        Slide("s4", "diagram", title = "Architecture", diagram = "art-00000001", notes = "Left to right."),
        Slide("s5", "quote", quote = "Make the boring path the fast path.", subtitle = "Team motto"),
    ))
    val diagram = Diagram(type = "flowchart", nodes = listOf(Node("a", "Web app"), Node("b", "API gateway")))

    test("slides, titles, bullets and notes read back") {
        val out = tempdir().toPath().resolve("d.pptx")
        toPptx(deck, mapOf("art-00000001" to png(800, 400)), out)
        val ppt = open(out)
        ppt.slides.size shouldBe 5
        ppt.slides.drop(1).map { it.title } shouldBe listOf("Why now", "Today vs next", "Architecture", null)
        ppt.slides[0].texts() shouldBe listOf("Payments, rebuilt", "Q1 plan")
        ppt.slides[1].texts()[1] shouldBe "Checkout fails\nTwo processors"
        ppt.slides[2].texts().drop(1) shouldBe listOf("Manual", "Self-serve")
        ppt.slides[4].texts().joinToString("\n") shouldContain "Make the boring path the fast path."
        ppt.slides[0].notesText() shouldContain "Welcome everyone."
        ppt.slides[3].notesText() shouldContain "Left to right."
        ppt.pageSize.width.toDouble() / ppt.pageSize.height shouldBe (16.0 / 9 plusOrMinus 0.01)
    }

    test("a diagram slide has the picture, or a list of its boxes when there is none") {
        val dir = tempdir().toPath()
        toPptx(deck, mapOf("art-00000001" to png(800, 400)), dir.resolve("a.pptx"))
        open(dir.resolve("a.pptx")).slides[3].shapes.filterIsInstance<XSLFPictureShape>().size shouldBe 1
        toPptx(deck, emptyMap(), dir.resolve("b.pptx"), mapOf("art-00000001" to diagram))
        val s = open(dir.resolve("b.pptx")).slides[3]
        s.shapes.filterIsInstance<XSLFPictureShape>().size shouldBe 0
        s.texts()[1] shouldBe "Web app\nAPI gateway"
    }

    test("60 slides with a 400-character bullet stay on the slide, at 14 pt or more") {
        val long = "word ".repeat(80).trim()
        val big = Deck(slides = (1..60).map { Slide("s$it", "bullets", title = "Slide $it", bullets = List(12) { long }) })
        val out = tempdir().toPath().resolve("big.pptx")
        toPptx(big, emptyMap(), out)
        val ppt = open(out)
        ppt.slides.size shouldBe 60
        val page = ppt.pageSize
        for (slide in ppt.slides) for (shape in slide.shapes) {
            val a = shape.anchor
            a.x shouldBeGreaterThanOrEqual 0.0
            a.y shouldBeGreaterThanOrEqual 0.0
            a.maxX shouldBeLessThanOrEqual page.width.toDouble()
            a.maxY shouldBeLessThanOrEqual page.height.toDouble()
            if (shape is XSLFTextShape) for (p in shape.textParagraphs) for (r in p.textRuns) (r.fontSize ?: 18.0) shouldBeGreaterThanOrEqual 14.0
        }
    }

    test("Cyrillic and CJK round-trip, and a dark deck gets a dark background") {
        val out = tempdir().toPath().resolve("u.pptx")
        toPptx(Deck(theme = "dark", slides = listOf(Slide("s1", "bullets", title = "Привет, мир", bullets = listOf("你好，世界", "Здравей")))), emptyMap(), out)
        val s = open(out).slides[0]
        s.title shouldBe "Привет, мир"
        s.texts()[1] shouldBe "你好，世界\nЗдравей"
        val bg = s.background.fillColor
        (bg.red + bg.green + bg.blue) / 3.0 shouldBeLessThanOrEqual 60.0
    }

    test("a chart slide has the chart's picture, or says it isn't available") {
        val charts = Deck(slides = listOf(Slide("c1", "chart", title = "Sales", chart = "art-0000c0de")))
        val dir = tempdir().toPath()
        toPptx(charts, mapOf("art-0000c0de" to png(800, 450)), dir.resolve("a.pptx"))
        open(dir.resolve("a.pptx")).slides[0].shapes.filterIsInstance<XSLFPictureShape>().size shouldBe 1
        toPptx(charts, emptyMap(), dir.resolve("b.pptx"))
        open(dir.resolve("b.pptx")).slides[0].texts().joinToString("\n") shouldContain "Chart art-0000c0de isn't available"
    }
})

