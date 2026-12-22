package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import dev.sophi.context.AddResult
import dev.sophi.context.ChunkEmbedder
import dev.sophi.context.ContextEngine
import dev.sophi.context.DocumentReader
import dev.sophi.context.KnowledgeBase
import dev.sophi.context.RemoveResult
import dev.sophi.context.SearchMode
import dev.sophi.context.tools.formatPassages
import dev.sophi.context.tools.noPassages
import dev.sophi.office.DOCUMENT_EXTENSIONS
import dev.sophi.office.documentText
import java.nio.file.Path

internal const val KB_NOT_READY_MSG = "knowledge index not ready (another SoPhi may be starting, or it's from a different version) — try again"

internal const val KB_WORD_SEARCH = "Search mode: word search only — to search by meaning, run an embedding model " +
    "(e.g. nomic-embed-text) in LM Studio, Ollama or llama.cpp on this computer, or set SOPHI_CONTEXT_EMBED=<model>"

/** The mode a search used (or, for `kb list`, would use now). */
internal fun searchMode(m: SearchMode): String = when {
    m.vectors -> "Search mode: meaning search with ${m.ours}" +
        if (m.embedded < m.total) " (${m.embedded} of ${m.total} passages so far; the rest by words)" else ""
    m.ours != null && m.ours == m.stored ->
        if (m.embedded == 0) "Search mode: word search for now — ${m.ours} has not embedded these passages yet"
        else "Search mode: word search this time — ${m.ours} did not answer in time"
    m.stored != null -> "Search mode: word search only — the passages were embedded with ${m.stored}, which this SoPhi did not find running"
    m.ours != null -> "Search mode: word search only — the passages have no vectors yet (another SoPhi may be keeping the index without an embedding model)"
    else -> KB_WORD_SEARCH
}

/** A local embedding model for knowledge stores: SOPHI_CONTEXT_EMBED, else one running at [urls] (loopback only) or the default ports, [stored] first. */
internal fun kbEmbedder(urls: List<String?>): (String?) -> ChunkEmbedder? = { stored ->
    ChunkEmbedder.detect(System.getenv(), urls.filterNotNull() + ChunkEmbedder.defaultUrls(), prefer = stored)
}

/** PDF, Office and text files (sophi-office's reader). */
val kbReader = DocumentReader(DOCUMENT_EXTENSIONS, ::documentText)

private fun files(n: Int) = if (n == 1) "1 file" else "$n files"
internal fun noStore(store: String) = "No knowledge store named $store — add files with: sophi kb add $store <file|folder>"

class KbAdd(private val kb: KnowledgeBase, private val store: String, private val path: Path, private val waitMillis: Long, private val echo: (String) -> Unit) {
    fun run() {
        val added = when (val r = kb.add(store, path)) {
            is AddResult.Refused -> { echo("Not added: ${if (r.reason == ContextEngine.NOT_READY) KB_NOT_READY_MSG else r.reason}"); return }
            is AddResult.Added -> r.source
        }
        val done = kb.refresh(listOf(store), waitMillis)
        val src = kb.sources()?.firstOrNull { it.id == added.id }
        if (!done || src?.files == null) { echo("Added ${added.path} to $store — still indexing; check with: sophi kb list"); return }
        echo("Added ${src.path} to $store: ${files(src.files!!)} indexed")
        src.noText.forEach { echo("  no text found: $it (scanned pages need OCR, which SoPhi doesn't do yet)") }
        src.unreadable.forEach { echo("  could not read: $it") }
    }
}

class KbList(private val kb: KnowledgeBase, private val echo: (String) -> Unit) {
    fun run() {
        val all = kb.sources() ?: run { echo(KB_NOT_READY_MSG); return }
        if (all.isEmpty()) echo("No knowledge stores.")
        all.groupBy { it.store }.forEach { (store, sources) ->
            val noText = sources.sumOf { it.noText.size }; val unreadable = sources.sumOf { it.unreadable.size }
            echo("$store  ${files(sources.sumOf { it.files ?: 0 })}" + (if (noText > 0) ", $noText without text" else "") +
                if (unreadable > 0) ", $unreadable could not be read" else "")
            sources.forEach { s -> echo("  ${s.path}  ${when { s.missing -> "missing"; s.files == null -> "indexing…"; else -> files(s.files!!) }}") }
        }
        kb.mode(all.map { it.store }.distinct())?.let { echo(searchMode(it)) }
    }
}

class KbRemove(private val kb: KnowledgeBase, private val store: String, private val path: Path?, private val echo: (String) -> Unit) {
    fun run() = echo(when (kb.remove(store, path)) {
        RemoveResult.Removed -> if (path == null) "Removed $store" else "Removed ${runCatching { path!!.toRealPath() }.getOrDefault(path)} from $store"
        RemoveResult.NoStore -> "No knowledge store named $store"
        RemoveResult.NoSource -> "$store has no source $path"
        RemoveResult.NotReady -> KB_NOT_READY_MSG
    })
}

class KbSearch(private val kb: KnowledgeBase, private val store: String, private val query: String, private val limit: Int, private val echo: (String) -> Unit) {
    fun run() {
        val sources = kb.sources() ?: run { echo(KB_NOT_READY_MSG); return }
        if (sources.none { it.store == store }) { echo(noStore(store)); return }
        val (hits, mode) = kb.searchWithMode(listOf(store), query, limit.coerceIn(1, 20), 60_000) ?: run { echo(KB_NOT_READY_MSG); return }
        echo(if (hits.isEmpty()) noPassages(listOf(store), query) else formatPassages(hits))
        echo(searchMode(mode))
    }
}

/** Runs [block] with a ready knowledge base, or prints the not-ready line. */
private fun withKb(echo: (String) -> Unit, block: (KnowledgeBase) -> Unit) =
    KnowledgeBase(reader = kbReader, embedder = CliSettingsStore {}.usable().let { kbEmbedder(listOf(it["embedding-base-url"], it["base-url"])) }).start().use { if (it.awaitReady(5_000)) block(it) else echo(KB_NOT_READY_MSG) }

class KbCommand : CliktCommand(name = "kb", help = "Knowledge stores: named sets of documents SoPhi searches and cites (chat with --kb <store>)") { override fun run() = Unit }

class KbAddCommand : CliktCommand(name = "add", help = "Add a file or folder (PDF, Word, Excel, PowerPoint, text) to a store") {
    private val store by argument()
    private val path by argument()
    override fun run() = withKb(::echo) { KbAdd(it, store, Path.of(path), 60_000) { m -> echo(m) }.run() }
}

class KbListCommand : CliktCommand(name = "list", help = "List stores and what is in them") {
    override fun run() = withKb(::echo) { KbList(it) { m -> echo(m) }.run() }
}

class KbRemoveCommand : CliktCommand(name = "remove", help = "Remove a whole store, or one file or folder from it") {
    private val store by argument()
    private val path by argument().optional()
    override fun run() = withKb(::echo) { KbRemove(it, store, path?.let { p -> Path.of(p) }) { m -> echo(m) }.run() }
}

class KbSearchCommand : CliktCommand(name = "search", help = "Search a store; prints passages with file and page") {
    private val store by argument()
    private val query by argument().multiple(required = true)
    private val limit by option("--limit", help = "Max passages (1-20)").int().default(6)
    override fun run() = withKb(::echo) { KbSearch(it, store, query.joinToString(" "), limit) { m -> echo(m) }.run() }
}
