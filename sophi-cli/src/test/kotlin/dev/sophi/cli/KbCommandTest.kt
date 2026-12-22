package dev.sophi.cli

import dev.sophi.context.KnowledgeBase
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

class KbCommandTest : FunSpec({
    fun kb() = autoClose(KnowledgeBase(tempdir().toPath(), kbReader, embedder = { null }, drainEveryMillis = 50, staleMillis = 0).start())
        .also { it.awaitReady(10_000) shouldBe true }
    fun Path.write(rel: String, text: String): Path = resolve(rel).also { Files.createDirectories(it.parent); Files.writeString(it, text) }
    fun run(block: ((String) -> Unit) -> Unit) = mutableListOf<String>().also { out -> block { out += it } }

    test("add reports indexed files and the ones without text") {
        val k = kb(); val d = tempdir().toPath()
        d.write("notes.md", "# Walrus\n\nTusks.\n"); d.write("empty.txt", "  \n")
        run { KbAdd(k, "research", d, 10_000, it).run() } shouldBe listOf(
            "Added ${d.toRealPath()} to research: 2 files indexed",
            "  no text found: empty.txt (scanned pages need OCR, which SoPhi doesn't do yet)")
    }

    test("a real PDF is cited by page, and a scanned one reports no text") {
        fun pdf(vararg pages: String?): ByteArray = org.apache.pdfbox.pdmodel.PDDocument().use { doc ->
            for (text in pages) {
                val page = org.apache.pdfbox.pdmodel.PDPage().also { doc.addPage(it) }
                if (text != null) org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page).use { cs ->
                    cs.beginText(); cs.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA), 12f)
                    cs.newLineAtOffset(72f, 700f); cs.showText(text); cs.endText()
                }
            }
            java.io.ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
        val k = kb(); val d = tempdir().toPath()
        Files.write(d.resolve("report.pdf"), pdf("Introduction", "Walrus tusks grow all their lives"))
        Files.write(d.resolve("scan.pdf"), pdf(null))
        run { KbAdd(k, "research", d, 20_000, it).run() } shouldBe listOf(
            "Added ${d.toRealPath()} to research: 2 files indexed",
            "  no text found: scan.pdf (scanned pages need OCR, which SoPhi doesn't do yet)")
        run { KbSearch(k, "research", "walrus tusks", 5, it).run() } shouldBe
            listOf("[1] ${d.toRealPath().resolve("report.pdf")}, page 2\n    Walrus tusks grow all their lives", KB_WORD_SEARCH)
    }

    test("add refuses bad input with one line") {
        val k = kb(); val d = tempdir().toPath()
        run { KbAdd(k, "a b", d, 1_000, it).run() } shouldBe listOf("Not added: store names use letters, digits, - and _ (up to 64 characters)")
        run { KbAdd(k, "s", d.resolve("nope"), 1_000, it).run() } shouldBe listOf("Not added: ${d.resolve("nope")} does not exist")
        run { KbAdd(k, "s", d.write("x.exe", "x"), 1_000, it).run() } shouldBe
            listOf("Not added: x.exe is not a supported file (pdf, docx, xlsx, pptx, md, markdown, txt, csv)")
    }

    test("list shows stores, their sources and counts") {
        val k = kb()
        run { KbList(k, it).run() } shouldBe listOf("No knowledge stores.", KB_WORD_SEARCH)
        val d = tempdir().toPath(); d.write("a.md", "alpha\n"); d.write("b.txt", "")
        val f = tempdir().toPath().write("c.md", "gamma\n")
        KbAdd(k, "research", d, 10_000) {}.run(); KbAdd(k, "research", f, 10_000) {}.run()
        val (first, second) = listOf(d.toRealPath().toString(), f.toRealPath().toString()).sorted()
        val count = { p: String -> if (p == d.toRealPath().toString()) "2 files" else "1 file" }
        run { KbList(k, it).run() } shouldBe listOf("research  3 files, 1 without text", "  $first  ${count(first)}", "  $second  ${count(second)}", KB_WORD_SEARCH)
    }

    test("search prints numbered passages with citations; unknown store and no match say so") {
        val k = kb(); val d = tempdir().toPath(); d.write("a.md", "# Tusks\n\nThe walrus has long tusks.\n")
        KbAdd(k, "research", d, 10_000) {}.run()
        run { KbSearch(k, "research", "walrus", 5, it).run() } shouldBe
            listOf("[1] ${d.toRealPath().resolve("a.md")}, lines 1-3\n    # Tusks The walrus has long tusks.", KB_WORD_SEARCH)
        run { KbSearch(k, "research", "zeppelin", 5, it).run() } shouldBe listOf("No passages in research match \"zeppelin\".", KB_WORD_SEARCH)
        run { KbSearch(k, "nope", "walrus", 5, it).run() } shouldBe
            listOf("No knowledge store named nope — add files with: sophi kb add nope <file|folder>")
    }

    test("remove drops a source or a store") {
        val k = kb(); val d = tempdir().toPath(); d.write("a.md", "alpha\n")
        KbAdd(k, "research", d, 10_000) {}.run()
        run { KbRemove(k, "research", tempdir().toPath(), it).run() }.single().startsWith("research has no source ") shouldBe true
        run { KbRemove(k, "research", d, it).run() } shouldBe listOf("Removed ${d.toRealPath()} from research")
        KbAdd(k, "research", d, 10_000) {}.run()
        run { KbRemove(k, "research", null, it).run() } shouldBe listOf("Removed research")
        run { KbRemove(k, "research", null, it).run() } shouldBe listOf("No knowledge store named research")
    }

    test("a knowledge base that never started prints the not-ready line") {
        val k = autoClose(KnowledgeBase(tempdir().toPath(), kbReader, embedder = { null }))
        run { KbList(k, it).run() } shouldBe listOf(KB_NOT_READY_MSG)
    }

    class Fake(private val gate: java.util.concurrent.CountDownLatch? = null) : dev.sophi.ai.api.EmbeddingProvider {
        override val dimensions = 3
        override suspend fun embed(texts: List<String>) = texts.map { gate?.await(); floatArrayOf(1f, 0f, 0f) }
    }
    fun waitEmbedded(k: KnowledgeBase) {
        val end = System.currentTimeMillis() + 10_000
        while (k.mode(listOf("research"))!!.let { it.total == 0 || it.embedded < it.total }) { check(System.currentTimeMillis() < end) { "never embedded" }; Thread.sleep(50) }
    }

    test("list and search name the embedding model when meaning search is on") {
        val k = autoClose(KnowledgeBase(tempdir().toPath(), kbReader, embedder = { dev.sophi.context.ChunkEmbedder(Fake(), "nomic-embed-text") },
            drainEveryMillis = 50, staleMillis = 0).start()).also { it.awaitReady(10_000) shouldBe true }
        run { KbList(k, it).run() }.last() shouldBe "Search mode: meaning search with nomic-embed-text"
        val d = tempdir().toPath(); d.write("a.md", "walrus\n"); KbAdd(k, "research", d, 10_000) {}.run()
        waitEmbedded(k)
        run { KbSearch(k, "research", "walrus", 5, it).run() }.last() shouldBe "Search mode: meaning search with nomic-embed-text"
    }

    test("a search before the passages are embedded says it searched by words") {
        val gate = java.util.concurrent.CountDownLatch(1)
        val e = dev.sophi.context.ChunkEmbedder(Fake(gate), "nomic-embed-text", queryProvider = Fake())
        val k = autoClose(KnowledgeBase(tempdir().toPath(), kbReader, embedder = { e }, drainEveryMillis = 50, staleMillis = 60_000).start())
            .also { it.awaitReady(10_000) shouldBe true }
        val d = tempdir().toPath(); d.write("a.md", "walrus\n"); KbAdd(k, "research", d, 10_000) {}.run()
        run { KbSearch(k, "research", "walrus", 5, it).run() }.last() shouldBe "Search mode: word search for now — nomic-embed-text has not embedded these passages yet"
        gate.countDown()
        waitEmbedded(k)
        run { KbSearch(k, "research", "walrus", 5, it).run() }.last() shouldBe "Search mode: meaning search with nomic-embed-text"
    }

    test("when another SoPhi keeps the index without an embedding model, search says words, not meaning") {
        val root = tempdir().toPath()
        autoClose(KnowledgeBase(root, kbReader, embedder = { null }, drainEveryMillis = 50, staleMillis = 0).start()).awaitReady(10_000) shouldBe true
        Thread.sleep(500)   // its writer thread takes the knowledge writer lock
        val k = autoClose(KnowledgeBase(root, kbReader, embedder = { dev.sophi.context.ChunkEmbedder(Fake(), "nomic-embed-text") },
            drainEveryMillis = 50, staleMillis = 0).start()).also { it.awaitReady(10_000) shouldBe true }
        val d = tempdir().toPath(); d.write("a.md", "walrus\n"); KbAdd(k, "research", d, 10_000) {}.run()
        run { KbSearch(k, "research", "walrus", 5, it).run() }.last() shouldBe
            "Search mode: word search only — the passages have no vectors yet (another SoPhi may be keeping the index without an embedding model)"
    }
})
