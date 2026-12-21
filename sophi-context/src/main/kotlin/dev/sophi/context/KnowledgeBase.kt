package dev.sophi.context

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Turns a document into text, pages separated by form feed (`\f`). sophi-context only reads plain text
 * ([PLAIN]); hosts pass the PDF and Office reader from sophi-office (`documentText`).
 */
class DocumentReader(val extensions: Set<String>, val read: (relPath: String, bytes: ByteArray) -> String) {
    companion object {
        val PLAIN = DocumentReader(setOf("md", "markdown", "txt", "csv")) { _, b -> String(b, Charsets.UTF_8) }
    }
}

/** A passage found in a knowledge store: [file] is the absolute path, [start]..[end] pages/slides/sheets or lines. */
data class Passage(val file: String, val start: Int, val end: Int, val text: String) {
    fun cite(): String = when (val unit = KnowledgeText.PAGED[file.substringAfterLast('.').lowercase()]) {
        null -> if (start == end) "$file, line $start" else "$file, lines $start-$end"
        else -> "$file, $unit $start"
    }
}

/** A file or folder added to a store. [files] = null until its first scan. */
data class KnowledgeSource(
    val id: String, val store: String, val path: String, val files: Int?,
    val noText: List<String>, val unreadable: List<String>, val missing: Boolean
)

/**
 * How a knowledge search ranks: [ours] = this process's embedding model, [stored] = the one the index's vectors were
 * made with (by whichever SoPhi holds the knowledge writer lock), [embedded] of [total] passages have a vector.
 */
data class SearchMode(val ours: String?, val stored: String?, val embedded: Int, val total: Int, val vectors: Boolean)

sealed interface AddResult {
    data class Added(val source: KnowledgeSource) : AddResult
    data class Refused(val reason: String) : AddResult
}

enum class RemoveResult { Removed, NoStore, NoSource, NotReady }

/** Splits extracted text into chunks: one or more per page for paged files, the markdown analyzer otherwise. */
object KnowledgeText {
    const val NO_TEXT = "no text found"
    const val UNREADABLE = "could not read"
    internal const val UNREADABLE_MARK = "\u0000unreadable\u0000"
    /** Extension → what a page is called in citations. */
    val PAGED = mapOf("pdf" to "page", "pptx" to "slide", "xlsx" to "sheet")
    private const val MAX_PASSAGE = 1_500

    fun analyze(relPath: String, role: Role, lang: String, text: String): Analysis {
        if (text.startsWith(UNREADABLE_MARK)) return Analysis(emptyList(), UNREADABLE + ": " + text.removePrefix(UNREADABLE_MARK))
        if (text.isBlank()) return Analysis(emptyList(), NO_TEXT)
        val unit = PAGED[relPath.substringAfterLast('.').lowercase()]
            ?: return Analyzers.analyze(relPath, role, if (lang in setOf("md", "markdown")) "markdown" else "text", text)
        val chunks = text.split('\u000C').flatMapIndexed { i, page -> passages(page).map { ChunkDraft(i + 1, i + 1, unit, null, it) } }
        return Analysis(chunks, null)
    }

    /** Paragraphs packed into passages of at most [MAX_PASSAGE] characters; a longer paragraph is cut. */
    private fun passages(page: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (para in page.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }.flatMap { it.chunked(MAX_PASSAGE) }) {
            if (cur.isNotEmpty() && cur.length + 2 + para.length > MAX_PASSAGE) { out += cur.toString(); cur.clear() }
            if (cur.isNotEmpty()) cur.append("\n\n")
            cur.append(para)
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }
}

object KnowledgeFiles {
    const val MAX_BYTES = 50_000_000L

    /** Supported files under [root] (or just [only] in it), skipping hidden and secret files and links. */
    fun list(root: Path, only: String?, extensions: Set<String>, maxFiles: Int = ProjectFiles.MAX_FILES): Listing {
        fun ok(name: String, a: BasicFileAttributes) = a.isRegularFile && !a.isSymbolicLink && a.size() <= MAX_BYTES &&
            !name.startsWith(".") && !ProjectFiles.isSecret(name) && name.substringAfterLast('.', "").lowercase() in extensions
        fun entry(rel: String, a: BasicFileAttributes) = FileEntry(rel, a.size(), a.lastModifiedTime().toMillis(), Role.DOC, rel.substringAfterLast('.', "").lowercase())
        if (only != null) {
            val a = runCatching { Files.readAttributes(root.resolve(only), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
            return Listing(if (a != null && ok(only, a)) listOf(entry(only, a)) else emptyList(), false)
        }
        val out = ArrayList<FileEntry>()
        var partial = false
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) =
                if (dir != root && dir.fileName.toString().startsWith(".")) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!ok(file.fileName.toString(), attrs)) return FileVisitResult.CONTINUE
                if (out.size >= maxFiles) { partial = true; return FileVisitResult.TERMINATE }
                out += entry(root.relativize(file).joinToString("/"), attrs)
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
        return Listing(out.sortedBy { it.relPath }, partial)
    }
}

/**
 * Named knowledge stores (roadmap C2): files and folders indexed into the `knowledge` database of the shared
 * index host, searched with the context engine's ranking. A source is a `Project` row with `store` and, for a
 * single file, `only`. Searches rescan the store's sources first, so changed files are re-read.
 */
class KnowledgeBase(
    root: Path = ContextEngine.defaultRoot(),
    private val reader: DocumentReader = DocumentReader.PLAIN,
    /**
     * Finds this process's embedder, given the model the index's vectors were made with (null = none yet), so every
     * SoPhi sharing the index picks the same one when it can. Default: SOPHI_CONTEXT_EMBED, else a local embedding model
     * found running, the stored one first. Returns null = word search.
     */
    private val embedder: (stored: String?) -> ChunkEmbedder? = { ChunkEmbedder.detect(System.getenv(), prefer = it) },
    drainEveryMillis: Long = 300,
    private val staleMillis: Long = 10_000
) : AutoCloseable {
    companion object {
        const val DATABASE = "knowledge"
        private val NAME = Regex("[A-Za-z0-9_-]{1,64}")
        const val BAD_NAME = "store names use letters, digits, - and _ (up to 64 characters)"
        fun sourceId(store: String, path: Path): String = "kb-" + MessageDigest.getInstance("SHA-256")
            .digest("$store\u0000$path".toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }

    private val extract: (String, ByteArray) -> String = { rel, bytes ->
        try { reader.read(rel, bytes) } catch (e: Exception) { KnowledgeText.UNREADABLE_MARK + (e.message ?: e.javaClass.simpleName) }
    }

    // ownWriter: the index host may be a SoPhi without knowledge stores (the companion, a plain chat), so the
    // knowledge writer is elected on its own lock and may be a client.
    val engine = ContextEngine(root, GitProbe.none, drainEveryMillis = drainEveryMillis, embedder = null, database = DATABASE,
        ownWriter = true, newIndexer = { s, cancelled ->
            Indexer(s, GitProbe.none, cancelled = cancelled, analyze = KnowledgeText::analyze, extract = extract,
                list = { r, only -> KnowledgeFiles.list(r, only, reader.extensions) })
        })

    val extensions: Set<String> get() = reader.extensions

    private val found = java.util.concurrent.CountDownLatch(1)

    /** Opens the index, then finds the embedder in the background ([embedder] needs the stored model). */
    fun start(): KnowledgeBase = apply {
        engine.start()
        Thread({
            try { if (engine.awaitReady(30_000)) engine.embedder = embedder(engine.withStoreOrNull { ChunkEmbedder.stored(it) }?.first) }
            finally { found.countDown() }
        }, "sophi-kb-embedder").apply { isDaemon = true }.start()
    }

    /**
     * How a search of [stores] ranks now: by meaning ([SearchMode.vectors]) only when this process embeds queries with
     * the model the index's vectors were made with and some passages have one. Waits for the embedder to be found. null = not ready.
     */
    fun mode(stores: List<String>): SearchMode? {
        found.await(30, java.util.concurrent.TimeUnit.SECONDS)
        val ids = (rows() ?: return null).filter { it.store in stores }.map { it.id }
        val e = engine.embedder
        return engine.withStoreOrNull { s ->
            fun count(where: String) = if (ids.isEmpty()) 0
                else (s.query("SELECT count(*) AS n FROM ${ContextSchema.CHUNK} WHERE projectId IN ? $where", ids).single()["n"] as Number).toInt()
            val stored = ChunkEmbedder.stored(s)
            val embedded = count("AND vec = true")
            val same = e != null && stored == (e.model to e.provider.dimensions)
            SearchMode(e?.model, stored?.first, embedded, count(""), e != null && (ids.isEmpty() || (same && embedded > 0)))
        }
    }
    fun awaitReady(timeoutMillis: Long) = engine.awaitReady(timeoutMillis)
    val ready: Boolean get() = engine.ready

    fun add(store: String, path: Path): AddResult {
        if (!NAME.matches(store)) return AddResult.Refused(BAD_NAME)
        val real = try { path.toRealPath() } catch (e: IOException) { return AddResult.Refused("$path does not exist") }
        val (root, only) = when {
            Files.isDirectory(real) -> { ProjectRegistry.refusal(real)?.let { return AddResult.Refused(it) }; real to null }
            real.fileName.toString().substringAfterLast('.', "").lowercase() !in reader.extensions ->
                return AddResult.Refused("${real.fileName} is not a supported file (${reader.extensions.joinToString(", ")})")
            else -> real.parent to real.fileName.toString()
        }
        val id = sourceId(store, real)
        engine.withStoreOrNull { s ->
            s.deleteDocument(ContextSchema.REQUEST, "drop:$id")
            s.upsertDocument(ContextSchema.PROJECT, id, mapOf("root" to root.toString(), "only" to only, "name" to store, "store" to store,
                "path" to real.toString(), "status" to "active", "isGlobal" to false))
            s.command("UPDATE ${ContextSchema.PROJECT} SET lastScanAt = null WHERE id = ?", id)
        } ?: return AddResult.Refused(ContextEngine.NOT_READY)
        engine.requestScan(id)
        return AddResult.Added(KnowledgeSource(id, store, real.toString(), null, emptyList(), emptyList(), false))
    }

    private data class Row(val id: String, val store: String, val path: String, val root: String, val lastScanAt: Long?, val missing: Boolean)

    private fun rows(): List<Row>? = engine.withStoreOrNull { s ->
        s.documents(ContextSchema.PROJECT).filter { it["store"] != null }.map {
            Row(it["id"] as String, it["store"] as String, it["path"] as String, it["root"] as String,
                (it["lastScanAt"] as Number?)?.toLong(), it["status"] == "missing")
        }
    }

    /** Every source of every store, sorted by store then path; null = not ready. */
    fun sources(): List<KnowledgeSource>? {
        val rows = rows() ?: return null
        return engine.withStoreOrNull { s ->
            rows.map { r ->
                val files = s.query("SELECT path, summary FROM ${ContextSchema.FILE} WHERE projectId = ?", r.id)
                fun named(p: (String?) -> Boolean) = files.filter { p(it["summary"] as String?) }.map { it["path"] as String }.sorted()
                KnowledgeSource(r.id, r.store, r.path, if (r.lastScanAt == null) null else files.size,
                    named { it == KnowledgeText.NO_TEXT }, named { it?.startsWith(KnowledgeText.UNREADABLE) == true }, r.missing)
            }.sortedWith(compareBy({ it.store }, { it.path }))
        }
    }

    fun remove(store: String, path: Path?): RemoveResult {
        val rows = rows() ?: return RemoveResult.NotReady
        val inStore = rows.filter { it.store == store }
        if (inStore.isEmpty()) return RemoveResult.NoStore
        val target = path?.let { p -> val real = runCatching { p.toRealPath().toString() }.getOrDefault(p.toAbsolutePath().normalize().toString())
            inStore.filter { it.path == real }.ifEmpty { return RemoveResult.NoSource } } ?: inStore
        target.forEach { engine.remove(it.id) }
        return RemoveResult.Removed
    }

    /**
     * Rescans [stores]' sources not scanned in the last [staleMillis] and waits up to [waitMillis] for them;
     * true = all scanned (or missing). Whichever knowledge base holds the knowledge writer lock scans (see ContextEngine.ownWriter).
     */
    fun refresh(stores: List<String>, waitMillis: Long): Boolean {
        val asked = System.currentTimeMillis()
        val due = (rows() ?: return false).filter { it.store in stores && (it.lastScanAt == null || asked - it.lastScanAt >= staleMillis) }
        due.forEach { engine.requestScan(it.id) }
        val ids = due.map { it.id }.toSet()
        val end = asked + waitMillis
        while (true) {
            val now = rows()?.filter { it.id in ids } ?: return false
            if (now.all { it.missing || (it.lastScanAt ?: 0) >= asked }) return true
            if (System.currentTimeMillis() >= end) return false
            Thread.sleep(50)
        }
    }

    /** Best passages in [stores], after a [refresh] of up to [waitMillis]; null = not ready. */
    fun search(stores: List<String>, query: String, limit: Int, waitMillis: Long): List<Passage>? =
        searchWithMode(stores, query, limit, waitMillis)?.first

    /** [search], with how it ranked: [SearchMode.vectors] = false when the query could not be embedded either. */
    fun searchWithMode(stores: List<String>, query: String, limit: Int, waitMillis: Long): Pair<List<Passage>, SearchMode>? {
        refresh(stores, waitMillis)
        val mode = mode(stores) ?: return null
        val roots = (rows() ?: return null).filter { it.store in stores }.associate { it.id to it.root }
        if (roots.isEmpty()) return emptyList<Passage>() to mode
        val qv = if (mode.vectors) engine.queryVector(query) else null
        val hits = engine.withStoreOrNull { s ->
            Retriever(s, Weights(perFile = 3, perDirectory = limit), qv?.let { v -> { _: String -> v } }, passage = ::passage)
                .search(query, roots.keys.toList(), limit)
        } ?: return null
        return hits.map { h -> Passage(Path.of(roots.getValue(h.projectId)).resolve(h.path).toString(), h.startLine, h.endLine, h.snippet) } to
            mode.copy(vectors = qv != null)
    }

    private fun passage(text: String): String = text.replace(Regex("\\s+"), " ").trim().let { if (it.length > 600) it.take(600) + "…" else it }

    override fun close() = engine.close()
}
