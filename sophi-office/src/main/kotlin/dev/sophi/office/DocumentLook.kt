package dev.sophi.office

import dev.sophi.ai.api.ImageRef
import dev.sophi.ai.api.MAX_IMAGES
import dev.sophi.ai.api.MAX_IMAGE_BYTES
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.permissions.pathSubject
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolImages
import dev.sophi.core.tools.realInside
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.poi.xslf.usermodel.XMLSlideShow
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import javax.imageio.ImageIO
import kotlin.coroutines.coroutineContext
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile

/** Longest edge of a drawn page: what Anthropic sends a model without resizing; plenty for OpenAI-compatible ones. */
const val PAGE_MAX_EDGE = 1568
private const val MAX_LOOK_BYTES = 50_000_000L

@Serializable
private data class LookArgs(val path: String, val pages: List<Int> = listOf(1))

private val lookJson = Json { ignoreUnknownKeys = true }

/**
 * document_look: draws pages of a .pdf (PDFBox) or slides of a .pptx (POI) and hands them to the model as images
 * through [ToolImages]. No LibreOffice, so .docx and .xlsx (no layout engine) are not drawn.
 */
class DocumentLookTool(private val root: Path = Paths.get("").toAbsolutePath(), private val maxEdge: Int = PAGE_MAX_EDGE) : Tool {
    override val name = "document_look"
    override val deferred = true
    override val description = "See pages of a PDF or slides of a PowerPoint (.pptx) in the working directory as images: " +
        "charts, layouts, scans, design. At most $MAX_IMAGES per call. For text, use office_read or search_knowledge."
    override val parametersJson = """
        {"type":"object","properties":{"path":{"type":"string","description":"A .pdf or .pptx, relative to the working directory"},"pages":{"type":"array","items":{"type":"integer"},"description":"Page or slide numbers, from 1 (default [1]); at most $MAX_IMAGES"}},"required":["path"]}
    """.trimIndent()

    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        runCatching { lookJson.decodeFromString<LookArgs>(argumentsJson).path }.getOrNull()
            ?.let { pathSubject(root, root.resolve(it).normalize()) }?.let { listOf(it) }

    // ponytail: one temp folder per tool, emptied when the JVM exits; per-session cleanup if long runs pile up pages.
    private val outDir by lazy { Files.createTempDirectory("sophi-pages").also { it.toFile().deleteOnExit() } }

    override suspend fun execute(argumentsJson: String): String = try {
        look(argumentsJson)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "Error: ${e.message ?: e.javaClass.simpleName}"
    }

    private suspend fun look(argumentsJson: String): String {
        val args = lookJson.decodeFromString<LookArgs>(argumentsJson)
        val sink = coroutineContext[ToolImages]
        if (sink == null || !sink.canSee) return "Error: document_look shows pages as images, and this model can't see images. " +
            "Read the text with office_read or search_knowledge instead."
        val path = root.resolve(args.path).normalize()
        require(path.startsWith(root) && realInside(root, path)) { "Path escapes working directory: ${args.path}" }
        val ext = path.extension.lowercase()
        require(ext in setOf("pdf", "pptx")) {
            "document_look only draws .pdf pages and .pptx slides" +
                (if (ext in setOf("docx", "xlsx", "doc", "xls")) "; .$ext has no page layout to draw here, read it with office_read" else "")
        }
        require(args.pages.size in 1..MAX_IMAGES) { "Ask for 1 to at most $MAX_IMAGES pages per call" }
        require(path.isRegularFile()) { "File not found: ${args.path}" }
        require(path.fileSize() <= MAX_LOOK_BYTES) { "File too large (max $MAX_LOOK_BYTES bytes): ${args.path}" }
        val pages = args.pages.distinct()
        val (what, count) = if (ext == "pdf") "page" to drawPdf(path, pages, sink) else "slide" to drawPptx(path, pages, sink)
        val s = if (pages.size > 1) "s" else ""
        return "${args.path}: $what$s ${pages.joinToString()} of $count, drawn as image$s below"
    }

    private fun checkRange(pages: List<Int>, count: Int, what: String) =
        pages.firstOrNull { it !in 1..count }?.let { throw IllegalArgumentException("$it is out of range: the file has $count ${what}s") }

    private fun drawPdf(path: Path, pages: List<Int>, sink: ToolImages): Int = Loader.loadPDF(path.toFile()).use { doc ->
        checkRange(pages, doc.numberOfPages, "page")
        val renderer = PDFRenderer(doc)
        for (n in pages) {
            val box = doc.getPage(n - 1).cropBox
            val scale = maxEdge / maxOf(box.width, box.height)
            val img = runCatching { renderer.renderImage(n - 1, scale, ImageType.RGB) }
                .getOrElse { throw IllegalStateException("couldn't draw page $n: ${it.message}") }
            sink.add(save(img))
        }
        doc.numberOfPages
    }

    private fun drawPptx(path: Path, pages: List<Int>, sink: ToolImages): Int = path.inputStream().use { XMLSlideShow(it) }.use { deck ->
        checkRange(pages, deck.slides.size, "slide")
        val size = deck.pageSize
        val scale = maxEdge.toDouble() / maxOf(size.width, size.height)
        for (n in pages) {
            val img = BufferedImage((size.width * scale).toInt(), (size.height * scale).toInt(), BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g.color = Color.WHITE
                g.fillRect(0, 0, img.width, img.height)
                g.scale(scale, scale)
                runCatching { deck.slides[n - 1].draw(g) }.getOrElse { throw IllegalStateException("couldn't draw slide $n: ${it.message}") }
            } finally {
                g.dispose()
            }
            sink.add(save(img))
        }
        deck.slides.size
    }

    /** PNG; a photo-heavy page over the provider image limit goes as JPEG instead. */
    private fun save(img: BufferedImage): ImageRef {
        val png = Files.createTempFile(outDir, "page", ".png").also { it.toFile().deleteOnExit() }
        ImageIO.write(img, "png", png.toFile())
        if (png.fileSize() <= MAX_IMAGE_BYTES) return ImageRef(png.toString())
        Files.delete(png)
        val jpg = Files.createTempFile(outDir, "page", ".jpg").also { it.toFile().deleteOnExit() }
        ImageIO.write(img, "jpg", jpg.toFile())
        return ImageRef(jpg.toString())
    }
}
