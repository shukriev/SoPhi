package dev.sophi.context

import dev.sophi.store.arcade.ArcadeStore
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

data class ScanStats(val added: Int, val changed: Int, val removed: Int, val unchanged: Int, val partial: Boolean)

/** What gets indexed beyond file text (E2 variants; defaults = the shipped engine). */
data class IndexOptions(val summaryTokens: Boolean = false)

/**
 * Brings one project's index in line with its files (spec §5.2). Host-only and single-threaded by
 * contract (ContextEngine runs every call on its one writer thread): TermStat/ContextMeta are
 * read-modify-write, so two concurrent indexers would lose updates.
 * Callers must run [rebuildIfStale] before the first [scan] (ContextEngine does).
 */
class Indexer(
    private val store: ArcadeStore,
    private val git: GitProbe = GitProbe.system,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxFiles: Int = ProjectFiles.MAX_FILES,
    private val analyze: (String, Role, String, String) -> Analysis = Analyzers::analyze,
    private val cancelled: () -> Boolean = { false },
    private val progressEvery: Int = 250,
    private val options: IndexOptions = IndexOptions(),
    /** Files of a project: its root and, for a one-file source, that file's name (the `only` field). */
    private val list: (Path, String?) -> Listing = { root, _ -> ProjectFiles.list(root, git, maxFiles) },
    /** A file's bytes as text (knowledge stores: PDF and Office extraction). */
    private val extract: (String, ByteArray) -> String = { _, bytes -> String(bytes, Charsets.UTF_8) }
) {
    /** ChunkVec is content-addressed (id = chunk hash) and deliberately kept: vectors stay valid across a rebuild. */
    fun rebuildIfStale(schemaVersion: Int) {
        val m = ContextSchema.meta(store)
        if (m != null && m.schemaVersion == schemaVersion && m.tokenizerVersion == Tokenizer.VERSION) return
        store.transaction {
            listOf(ContextSchema.FILE, ContextSchema.CHUNK, ContextSchema.TERM, ContextSchema.SYMBOL, ContextSchema.RELATION).forEach { store.deleteAll(it) }
            ContextSchema.putMeta(store, Meta(schemaVersion, Tokenizer.VERSION, 0, 0))
            // so searches re-request scans right away, and the first scan rebuilds relations
            store.command("UPDATE ${ContextSchema.PROJECT} SET lastScanAt = null, relationsAt = null")
        }
    }

    fun scan(projectId: String): ScanStats {
        val project = store.query("SELECT FROM ${ContextSchema.PROJECT} WHERE id = ?", projectId).firstOrNull()
            ?: return ScanStats(0, 0, 0, 0, false)
        val root = Path.of(project["root"] as String)
        if (!Files.isDirectory(root)) {
            store.command("UPDATE ${ContextSchema.PROJECT} SET status = 'missing', scanned = null, scanTotal = null WHERE id = ?", projectId)
            return ScanStats(0, 0, 0, 0, false)
        }
        val listing = list(root, project["only"] as String?)
        val paths = Relations.PathIndex(listing.files.map { it.relPath })
        var relationsDirty = project["relationsAt"] == null
        fun markDirty() {   // before the first add/remove, so a crash mid-scan still leaves relations due for a rebuild
            if (relationsDirty) return
            store.command("UPDATE ${ContextSchema.PROJECT} SET relationsAt = null WHERE id = ?", projectId)
            relationsDirty = true
        }
        val known = store.query("SELECT id, path, size, mtime, contentHash FROM ${ContextSchema.FILE} WHERE projectId = ?", projectId)
            .associateBy { it["path"] as String }
        store.command("UPDATE ${ContextSchema.PROJECT} SET scanned = 0, scanTotal = ? WHERE id = ?", listing.files.size, projectId)
        var added = 0; var changed = 0; var unchanged = 0; var seen = 0
        for (f in listing.files) {
            if (cancelled()) { clearProgress(projectId); return ScanStats(added, changed, 0, unchanged, listing.partial) }
            if (++seen % progressEvery == 0) store.command("UPDATE ${ContextSchema.PROJECT} SET scanned = ? WHERE id = ?", seen, projectId)
            val old = known[f.relPath]
            if (old != null && (old["size"] as Number).toLong() == f.size && (old["mtime"] as Number).toLong() == f.mtime) { unchanged++; continue }
            try {
                // unreadable existing file keeps its old chunks: transient errors shouldn't delete
                val bytes = try { Files.readAllBytes(root.resolve(f.relPath)) } catch (e: java.io.IOException) { continue }
                val hash = sha256(bytes)
                if (old != null && old["contentHash"] == hash) {
                    store.command("UPDATE ${ContextSchema.FILE} SET mtime = ?, size = ? WHERE id = ?", f.mtime, f.size, old["id"])
                    unchanged++
                } else {
                    if (old == null) markDirty()
                    replaceFile(projectId, f, extract(f.relPath, bytes), hash, paths)
                    if (old == null) added++ else changed++
                }
            } catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw e
            } catch (e: Error) { throw e
            } catch (e: Exception) { System.err.println("context: skipped ${f.relPath}: ${e.message}") }
        }
        val present = listing.files.mapTo(HashSet()) { it.relPath }
        val gone = if (listing.partial) emptyList() else known.keys.filter { it !in present }
        var removedOk = 0
        if (gone.isNotEmpty()) markDirty()
        for (rel in gone) {
            if (cancelled()) { clearProgress(projectId); return ScanStats(added, changed, removedOk, unchanged, listing.partial) }
            runCatching { removeFile(ContextSchema.fileId(projectId, rel)) }
                .onFailure { System.err.println("context: skipped removal of $rel: ${it.message}") }.onSuccess { removedOk++ }
        }
        if (relationsDirty) {
            if (cancelled()) { clearProgress(projectId); return ScanStats(added, changed, removedOk, unchanged, listing.partial) }
            rebuildRelations(projectId)
            if (cancelled()) { clearProgress(projectId); return ScanStats(added, changed, removedOk, unchanged, listing.partial) }
        }
        val modules = listing.files.filter { !it.relPath.contains('/') && (it.relPath == "pom.xml" || it.relPath.startsWith("settings.gradle")) }
            .flatMap { f -> runCatching { Analyzers.analyze(f.relPath, f.role, f.lang, Files.readString(root.resolve(f.relPath))).modules }.getOrDefault(emptyList()) }
        store.command("UPDATE ${ContextSchema.PROJECT} SET lastScanAt = ?, fileCount = ?, partial = ?, modules = ?, scanned = null, scanTotal = null WHERE id = ?",
            now(), listing.files.size, listing.partial, modules, projectId)
        store.command("UPDATE ${ContextSchema.PROJECT} SET status = 'active' WHERE id = ? AND status = 'missing'", projectId)
        return ScanStats(added, changed, removedOk, unchanged, listing.partial)
    }

    private fun clearProgress(projectId: String) =
        store.command("UPDATE ${ContextSchema.PROJECT} SET scanned = null, scanTotal = null WHERE id = ?", projectId)

    fun dropProject(projectId: String) {
        store.query("SELECT id FROM ${ContextSchema.FILE} WHERE projectId = ?", projectId).forEach { removeFile(it["id"] as String) }
        store.command("DELETE FROM ${ContextSchema.SYMBOL} WHERE projectId = ?", projectId)
        store.command("DELETE FROM ${ContextSchema.RELATION} WHERE projectId = ?", projectId)
        // The project record isn't ours: remove() already deleted it, and a register since then owns it again.
    }

    private fun replaceFile(projectId: String, f: FileEntry, text: String, hash: String, paths: Relations.PathIndex) {
        val fileId = ContextSchema.fileId(projectId, f.relPath)
        val analysis = analyze(f.relPath, f.role, f.lang, text)
        val drafts = analysis.chunks.mapIndexed { i, c ->
            val summary = analysis.summary.takeIf { i == 0 && options.summaryTokens }
            c to Tokenizer.indexText(f.relPath, listOfNotNull(summary, c.label, c.text).joinToString("\n"))
        }
        store.transaction {
            val (oldTerms, oldCount, oldLen) = deleteChunks(fileId)
            val newTerms = HashMap<String, Int>()
            var newLen = 0L
            drafts.forEachIndexed { i, (c, toks) ->
                val terms = toks.split(' ').filter { it.isNotEmpty() }
                terms.toSet().forEach { newTerms.merge(it, 1, Int::plus) }
                newLen += terms.size
                store.upsertDocument(ContextSchema.CHUNK, ContextSchema.chunkId(fileId, i), mapOf(
                    "projectId" to projectId, "fileId" to fileId, "path" to f.relPath, "role" to f.role.name,
                    "startLine" to c.startLine, "endLine" to c.endLine, "kind" to c.kind, "label" to c.label,
                    "text" to c.text, "toks" to toks, "len" to terms.size, "chunkHash" to sha256(c.text.toByteArray())))
            }
            applyDf(oldTerms, newTerms)
            bumpMeta(drafts.size - oldCount, newLen - oldLen)
            store.command("DELETE FROM ${ContextSchema.SYMBOL} WHERE fileId = ?", fileId)
            analysis.symbols.forEach { sym ->
                store.upsertDocument(ContextSchema.SYMBOL, "$fileId@${sym.line}", mapOf(
                    "projectId" to projectId, "fileId" to fileId, "path" to f.relPath, "role" to f.role.name,
                    "name" to sym.name, "lname" to sym.name.lowercase(), "kind" to sym.kind, "line" to sym.line))
            }
            store.command("DELETE FROM ${ContextSchema.RELATION} WHERE fromFileId = ? AND kind <> ?", fileId, Relations.TESTS)
            Relations.outgoing(Relations.Source(f.relPath, f.lang, f.role, analysis.imports, analysis.links), paths)
                .forEach { putRelation(projectId, it) }
            store.upsertDocument(ContextSchema.FILE, fileId, mapOf(
                "projectId" to projectId, "path" to f.relPath, "lang" to f.lang, "role" to f.role.name,
                "size" to f.size, "mtime" to f.mtime, "contentHash" to hash, "summary" to analysis.summary,
                "imports" to analysis.imports, "links" to analysis.links))
        }
    }

    private fun removeFile(fileId: String) = store.transaction {
        val (oldTerms, oldCount, oldLen) = deleteChunks(fileId)
        applyDf(oldTerms, emptyMap())
        bumpMeta(-oldCount, -oldLen)
        store.command("DELETE FROM ${ContextSchema.SYMBOL} WHERE fileId = ?", fileId)
        store.command("DELETE FROM ${ContextSchema.RELATION} WHERE fromFileId = ?", fileId)
        store.command("DELETE FROM ${ContextSchema.RELATION} WHERE toFileId = ?", fileId)
        store.deleteDocument(ContextSchema.FILE, fileId)
    }

    /** Phase two (ADR-041 §10): after adds/removes, every edge of the project is re-derived from the stored raw imports/links. */
    private fun rebuildRelations(projectId: String) {
        val files = store.query("SELECT path, lang, role, imports, links FROM ${ContextSchema.FILE} WHERE projectId = ?", projectId).map { r ->
            Relations.Source(r["path"] as String, r["lang"] as String, Role.valueOf(r["role"] as String), strings(r["imports"]), strings(r["links"]))
        }
        val edges = Relations.all(files)
        store.command("DELETE FROM ${ContextSchema.RELATION} WHERE projectId = ?", projectId)
        // ponytail: one upsert per edge, 500 per transaction; batch INSERTs if E7 shows a large repo's rebuild dominates the scan.
        for (batch in edges.chunked(500)) {
            if (cancelled()) return   // relationsAt stays null: the next scan rebuilds
            store.transaction { batch.forEach { putRelation(projectId, it) } }
        }
        store.command("UPDATE ${ContextSchema.PROJECT} SET relationsAt = ? WHERE id = ?", now(), projectId)
    }

    private fun putRelation(projectId: String, e: Relations.Edge) {
        val from = ContextSchema.fileId(projectId, e.from)
        store.upsertDocument(ContextSchema.RELATION, "$from>${e.kind}>${e.to}", mapOf(
            "projectId" to projectId, "fromFileId" to from, "toFileId" to ContextSchema.fileId(projectId, e.to),
            "fromPath" to e.from, "toPath" to e.to, "kind" to e.kind))
    }

    private fun strings(v: Any?): List<String> = (v as List<*>?)?.map { it.toString() } ?: emptyList()

    /** Deletes a file's chunks; returns (per-term chunk counts, chunk count, total token length) they contributed. */
    private fun deleteChunks(fileId: String): Triple<Map<String, Int>, Int, Long> {
        val old = store.query("SELECT toks, len FROM ${ContextSchema.CHUNK} WHERE fileId = ?", fileId)
        val terms = HashMap<String, Int>()
        old.forEach { r -> (r["toks"] as String).split(' ').filter { it.isNotEmpty() }.toSet().forEach { terms.merge(it, 1, Int::plus) } }
        if (old.isNotEmpty()) store.command("DELETE FROM ${ContextSchema.CHUNK} WHERE fileId = ?", fileId)
        return Triple(terms, old.size, old.sumOf { (it["len"] as Number).toLong() })
    }

    /** Puts [summary]'s words into the file's first chunk (replacing any earlier summary) and records it; writer thread only. */
    fun applySummary(fileId: String, summary: String, summaryHash: String) = store.transaction {
        val id = ContextSchema.chunkId(fileId, 0)
        val c = store.query("SELECT path, label, text, toks FROM ${ContextSchema.CHUNK} WHERE id = ?", id).firstOrNull() ?: return@transaction
        val old = (c["toks"] as String).split(' ').filter { it.isNotEmpty() }
        val toks = Tokenizer.indexText(c["path"] as String, listOfNotNull(summary, c["label"] as String?, c["text"] as String).joinToString("\n"))
        val new = toks.split(' ').filter { it.isNotEmpty() }
        applyDf(old.toSet().associateWith { 1 }, new.toSet().associateWith { 1 })
        bumpMeta(0, (new.size - old.size).toLong())
        store.command("UPDATE ${ContextSchema.CHUNK} SET toks = ?, len = ? WHERE id = ?", toks, new.size, id)
        store.command("UPDATE ${ContextSchema.FILE} SET summary = ?, summaryHash = ? WHERE id = ?", summary, summaryHash, fileId)
    }

    // ponytail: one read + one upsert per distinct term per changed file; initial indexing of a
    // large repo is bounded by this. Batch by file group if E7 shows it dominates.
    private fun applyDf(removed: Map<String, Int>, added: Map<String, Int>) {
        val delta = HashMap<String, Int>(added)
        removed.forEach { (t, n) -> delta.merge(t, -n, Int::plus) }
        val touched = delta.filterValues { it != 0 }
        if (touched.isEmpty()) return
        val current = store.query("SELECT id, df FROM ${ContextSchema.TERM} WHERE id IN ?", touched.keys.toList())
            .associate { it["id"] as String to (it["df"] as Number).toInt() }
        touched.forEach { (t, d) ->
            val v = (current[t] ?: 0) + d
            if (v <= 0) store.deleteDocument(ContextSchema.TERM, t) else store.upsertDocument(ContextSchema.TERM, t, mapOf("df" to v))
        }
    }

    private fun bumpMeta(chunks: Int, len: Long) {
        val m = ContextSchema.meta(store) ?: Meta(0, Tokenizer.VERSION, 0, 0)
        ContextSchema.putMeta(store, m.copy(chunkCount = maxOf(0, m.chunkCount + chunks), totalLen = maxOf(0, m.totalLen + len)))
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
