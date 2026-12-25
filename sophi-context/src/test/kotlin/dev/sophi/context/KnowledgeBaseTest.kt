package dev.sophi.context

import dev.sophi.store.arcade.ArcadeHost
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.nio.file.Path

/** Stands in for the Office/PDF reader: a ".pdf" here is UTF-8 text with form feeds between pages; "bad.pdf" can't be read. */
private val testReader = DocumentReader(setOf("pdf", "md", "txt")) { rel, bytes ->
    if (rel.endsWith("bad.pdf")) error("encrypted") else String(bytes, Charsets.UTF_8)
}

class KnowledgeBaseTest : FunSpec({
    fun Path.write(rel: String, text: String): Path = resolve(rel).also { Files.createDirectories(it.parent); Files.writeString(it, text) }
    fun kb() = autoClose(KnowledgeBase(tempdir().toPath(), testReader, embedder = { null }, drainEveryMillis = 50, staleMillis = 0).start())
        .also { it.awaitReady(10_000) shouldBe true }

    test("paged text becomes one chunk per page, cited by page; text files by lines") {
        val a = KnowledgeText.analyze("r.pdf", Role.DOC, "pdf", "intro words\u000C\u000Cwalrus tusks")
        a.chunks.map { Triple(it.startLine, it.endLine, it.kind) } shouldBe listOf(Triple(1, 1, "page"), Triple(3, 3, "page"))
        KnowledgeText.analyze("d.pptx", Role.DOC, "pptx", "x").chunks.single().kind shouldBe "slide"
        KnowledgeText.analyze("b.xlsx", Role.DOC, "xlsx", "x").chunks.single().kind shouldBe "sheet"
        KnowledgeText.analyze("scan.pdf", Role.DOC, "pdf", " \u000C ").let { it.chunks.shouldBeEmpty(); it.summary shouldBe KnowledgeText.NO_TEXT }
        KnowledgeText.analyze("n.md", Role.DOC, "md", "# A\nline\n").chunks.single().startLine shouldBe 1
        val long = "word ".repeat(1_000)
        KnowledgeText.analyze("l.pdf", Role.DOC, "pdf", long).chunks.all { it.text.length <= 1_500 && it.startLine == 1 } shouldBe true
        Passage("/d/r.pdf", 3, 3, "t").cite() shouldBe "/d/r.pdf, page 3"
        Passage("/d/s.pptx", 2, 2, "t").cite() shouldBe "/d/s.pptx, slide 2"
        Passage("/d/b.xlsx", 1, 1, "t").cite() shouldBe "/d/b.xlsx, sheet 1"
        Passage("/d/n.md", 4, 9, "t").cite() shouldBe "/d/n.md, lines 4-9"
        Passage("/d/n.md", 4, 4, "t").cite() shouldBe "/d/n.md, line 4"
    }

    test("listing takes supported files, skips hidden, secret and other files; a one-file source lists only it") {
        val d = tempdir().toPath()
        listOf("a.pdf", "sub/b.md", ".hidden/c.md", ".d.md", "e.exe", "credentials.txt").forEach { d.write(it, "x") }
        KnowledgeFiles.list(d, null, testReader.extensions).files.map { it.relPath }.sorted() shouldBe listOf("a.pdf", "sub/b.md")
        KnowledgeFiles.list(d, "a.pdf", testReader.extensions).files.map { it.relPath } shouldBe listOf("a.pdf")
        KnowledgeFiles.list(d, "gone.pdf", testReader.extensions).files.shouldBeEmpty()
    }

    test("add a folder, search cites file and page; scanned and unreadable files are reported") {
        val k = kb(); val d = tempdir().toPath()
        d.write("report.pdf", "intro words\u000Cwalrus tusks grow long")
        d.write("scan.pdf", " \u000C ")
        d.write("bad.pdf", "x")
        val added = k.add("research", d).shouldBeInstanceOf<AddResult.Added>()
        k.refresh(listOf("research"), 10_000) shouldBe true
        val hit = k.search(listOf("research"), "walrus", 5, 10_000)!!.single()
        hit.cite() shouldBe "${d.toRealPath().resolve("report.pdf")}, page 2"
        hit.text shouldContain "walrus tusks"
        val src = k.sources()!!.single()
        src.id shouldBe added.source.id
        src.files shouldBe 3
        src.noText shouldBe listOf("scan.pdf")
        src.unreadable shouldBe listOf("bad.pdf")
    }

    test("a changed file is re-indexed before the next search, a deleted one drops out") {
        val k = kb(); val d = tempdir().toPath()
        val f = d.write("notes.md", "the walrus\n")
        k.add("s", f).shouldBeInstanceOf<AddResult.Added>()
        k.search(listOf("s"), "walrus", 5, 10_000)!!.size shouldBe 1
        Files.writeString(f, "now about narwhals instead of anything else\n")
        k.search(listOf("s"), "narwhal", 5, 10_000)!!.size shouldBe 1
        k.search(listOf("s"), "walrus", 5, 10_000)!!.shouldBeEmpty()
        Files.delete(f)
        k.search(listOf("s"), "narwhal", 5, 10_000)!!.shouldBeEmpty()
    }

    test("stores are separate, and remove drops a source or a whole store") {
        val k = kb(); val d1 = tempdir().toPath(); val d2 = tempdir().toPath()
        d1.write("a.md", "walrus\n"); d2.write("b.md", "walrus\n")
        k.add("one", d1); k.add("two", d2); k.add("two", d1)
        k.search(listOf("one"), "walrus", 5, 10_000)!!.map { it.file } shouldBe listOf(d1.toRealPath().resolve("a.md").toString())
        k.remove("two", d1) shouldBe RemoveResult.Removed
        k.sources()!!.filter { it.store == "two" }.map { it.path } shouldBe listOf(d2.toRealPath().toString())
        k.remove("two", null) shouldBe RemoveResult.Removed
        k.remove("two", null) shouldBe RemoveResult.NoStore
        k.remove("one", d2) shouldBe RemoveResult.NoSource
        k.sources()!!.map { it.store } shouldBe listOf("one")
    }

    test("refuses a bad name, a missing path and an unsupported file") {
        val k = kb(); val d = tempdir().toPath()
        k.add("no spaces", d).shouldBeInstanceOf<AddResult.Refused>().reason shouldContain "store names"
        k.add("s", d.resolve("nope")).shouldBeInstanceOf<AddResult.Refused>().reason shouldContain "does not exist"
        k.add("s", d.write("x.exe", "x")).shouldBeInstanceOf<AddResult.Refused>().reason shouldContain "not a supported file"
    }

    test("a client of another SoPhi's index host (one without knowledge stores) still scans, searches and drops") {
        val root = tempdir().toPath(); val d = tempdir().toPath()
        d.write("notes.md", "the walrus\n")
        ArcadeHost.open(root, "other-sophi").use { _ ->   // e.g. the companion holding the host with only `context`
            KnowledgeBase(root, testReader, embedder = { null }, drainEveryMillis = 50, staleMillis = 0).start().use { k ->
                k.awaitReady(10_000) shouldBe true
                k.engine.status().role shouldBe "client"
                k.add("s", d).shouldBeInstanceOf<AddResult.Added>()
                k.refresh(listOf("s"), 10_000) shouldBe true
                k.search(listOf("s"), "walrus", 5, 10_000)!!.size shouldBe 1
                k.remove("s", null) shouldBe RemoveResult.Removed
                val end = System.currentTimeMillis() + 10_000
                while (k.engine.withStoreOrNull { it.documents(ContextSchema.FILE) }!!.isNotEmpty()) {
                    check(System.currentTimeMillis() < end) { "files of a removed source were never dropped" }; Thread.sleep(50)
                }
            }
        }
    }
    test("a second SoPhi is offered the index's model, and searches by words when its own model differs") {
        val root = tempdir().toPath(); val d = tempdir().toPath(); d.write("notes.md", "the walrus\n")
        class Fake : dev.sophi.ai.api.EmbeddingProvider {
            val calls = java.util.concurrent.atomic.AtomicInteger()
            override val dimensions = 3
            override suspend fun embed(texts: List<String>) = texts.map { calls.incrementAndGet(); floatArrayOf(1f, 0f, 0f) }
        }
        val writer = autoClose(KnowledgeBase(root, testReader, embedder = { ChunkEmbedder(Fake(), "model-a") }, drainEveryMillis = 50, staleMillis = 0).start())
        writer.awaitReady(10_000) shouldBe true
        writer.add("s", d).shouldBeInstanceOf<AddResult.Added>()
        val end = System.currentTimeMillis() + 10_000
        while (writer.mode(listOf("s"))!!.let { it.total == 0 || it.embedded < it.total }) { check(System.currentTimeMillis() < end) { "never embedded" }; Thread.sleep(50) }
        writer.mode(listOf("s"))!!.vectors shouldBe true

        val offered = mutableListOf<String?>(); val other = Fake()
        val client = autoClose(KnowledgeBase(root, testReader, embedder = { offered += it; ChunkEmbedder(other, "model-b") }, drainEveryMillis = 50, staleMillis = 0).start())
        client.awaitReady(10_000) shouldBe true
        val (hits, mode) = client.searchWithMode(listOf("s"), "walrus", 5, 10_000)!!
        hits.size shouldBe 1
        offered shouldBe listOf("model-a")
        mode shouldBe SearchMode(ours = "model-b", stored = "model-a", embedded = 1, total = 1, vectors = false)
        other.calls.get() shouldBe 0
    }

    test("right after an add, the search mode already knows which model the index is embedded with") {
        val d = tempdir().toPath(); d.write("notes.md", "the walrus\n")
        // prepare() reads dimensions first: a slow first read keeps the index's model unrecorded for a while.
        class SlowStart : dev.sophi.ai.api.EmbeddingProvider {
            private val first = java.util.concurrent.atomic.AtomicBoolean(true)
            override val dimensions: Int get() { if (first.getAndSet(false)) Thread.sleep(800); return 3 }
            override suspend fun embed(texts: List<String>) = texts.map { floatArrayOf(1f, 0f, 0f) }
        }
        val k = autoClose(KnowledgeBase(tempdir().toPath(), testReader, embedder = { ChunkEmbedder(SlowStart(), "model-a") },
            drainEveryMillis = 50, staleMillis = 60_000).start())
        k.awaitReady(10_000) shouldBe true
        k.add("s", d).shouldBeInstanceOf<AddResult.Added>()
        k.refresh(listOf("s"), 10_000) shouldBe true
        k.mode(listOf("s"))!!.stored shouldBe "model-a"
    }
})
