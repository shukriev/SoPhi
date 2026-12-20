package dev.sophi.office

import dev.sophi.core.tools.ToolImages
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.withContext
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.io.path.outputStream

class DocumentLookTest : FunSpec({
    System.setProperty("java.awt.headless", "true")
    val root = Files.createTempDirectory("doc-look").toRealPath()
    val look = DocumentLookTool(root, maxEdge = 800)
    PDDocument().use { d -> repeat(3) { d.addPage(PDPage(PDRectangle.A4)) }; d.save(root.resolve("report.pdf").toFile()) }
    root.resolve("deck.pptx").outputStream().use { writeDeck(listOf(Slide("Plan", listOf("a")), Slide("Thanks", emptyList())), it) }

    suspend fun run(args: String, canSee: Boolean = true): Pair<String, ToolImages> {
        val sink = ToolImages(canSee)
        return withContext(sink) { look.execute(args) } to sink
    }

    fun longEdge(p: String) = ImageIO.read(Path.of(p).toFile()).let { maxOf(it.width, it.height) }

    test("PDF pages come back as PNG images, no larger than the max edge") {
        val (text, sink) = run("""{"path":"report.pdf","pages":[1,3]}""")
        text shouldContain "report.pdf: pages 1, 3 of 3"
        sink.all() shouldHaveSize 2
        sink.all().forEach { img ->
            Files.readAllBytes(Path.of(img.path)).take(4).toByteArray().decodeToString(1, 4) shouldBe "PNG"
            longEdge(img.path) shouldBeLessThanOrEqual 800
            (longEdge(img.path) > 790) shouldBe true
        }
    }

    test("pptx slides are drawn; default is the first") {
        val (text, sink) = run("""{"path":"deck.pptx"}""")
        text shouldContain "deck.pptx: slide 1 of 2"
        sink.all() shouldHaveSize 1
        longEdge(sink.all().single().path) shouldBeLessThanOrEqual 800
    }

    test("a model that can't see images, or no image path at all, gets a text error") {
        run("""{"path":"report.pdf"}""", canSee = false).first shouldStartWith "Error: "
        run("""{"path":"report.pdf"}""", canSee = false).first shouldContain "can't see images"
        look.execute("""{"path":"report.pdf"}""") shouldContain "can't see images"
    }

    test("docx and xlsx are out of scope and say so") {
        run("""{"path":"memo.docx"}""").first shouldContain "only draws .pdf pages and .pptx slides"
        run("""{"path":"book.xlsx"}""").first shouldContain "office_read"
    }

    test("too many pages, a page out of range, a path outside the folder") {
        run("""{"path":"report.pdf","pages":[1,2,3,1,2]}""").first shouldContain "at most 4"
        run("""{"path":"report.pdf","pages":[4]}""").first shouldContain "has 3 pages"
        run("""{"path":"../x.pdf"}""").first shouldStartWith "Error: "
        run("""{"path":"missing.pdf"}""").first shouldContain "not found"
    }
})
