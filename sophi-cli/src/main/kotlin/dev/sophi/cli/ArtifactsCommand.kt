package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.BuildAction
import dev.sophi.artifacts.buildPrompt
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.export.downloadsDir
import dev.sophi.artifacts.export.fileBase
import dev.sophi.artifacts.export.freeFile
import dev.sophi.artifacts.export.standaloneHtml
import dev.sophi.artifacts.export.toMermaid
import dev.sophi.artifacts.export.toCsv
import dev.sophi.artifacts.export.toPptx
import dev.sophi.artifacts.export.toXlsx
import dev.sophi.artifacts.kinds.Kinds
import com.github.ajalt.clikt.parameters.options.required
import java.nio.file.Files
import dev.sophi.artifacts.server.ArtifactServer
import dev.sophi.artifacts.tools.ArtifactListener
import dev.sophi.core.tools.Desktop
import dev.sophi.core.tools.SystemDesktop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val Kind.display get() = wire.replaceFirstChar { it.uppercase() }

/** The one-line card a turn prints for an artifact SoPhi made or changed. */
fun artifactCard(meta: ArtifactMeta, url: String, created: Boolean): String =
    if (created) "◆ ${meta.kind.display} “${meta.title}” (v${meta.latest}) → $url"
    else "◆ ${meta.kind.display} “${meta.title}” updated (v${meta.latest})"

private fun openLinkLine(url: String) = "Open it in a browser: $url"

/** Opens [url], or says where to open it when this computer can't. Never throws. */
private suspend fun openOrPrint(desktop: Desktop, url: String, print: (String) -> Unit) {
    if (!desktop.canOpen) return print(openLinkLine(url))
    try {
        desktop.open(url)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        print(openLinkLine(url))
    }
}

/**
 * Shows artifacts in the CLI: prints a card and, on create, opens the viewer in the browser. The viewer server
 * starts with the first artifact ([serverUrl]), not with the CLI; an update only prints, as the page reloads itself.
 */
class CliArtifactListener(
    private val store: ArtifactStore,
    private val autoOpen: Boolean,
    private val desktop: Desktop,
    private val print: (String) -> Unit,
    private val serverUrl: (String) -> String = { id -> ArtifactServer.ensure(store).url(id) },
) : ArtifactListener {
    override suspend fun shown(meta: ArtifactMeta, created: Boolean) {
        if (!created) return print(artifactCard(meta, "", created = false))
        val url = try {
            serverUrl(meta.id)
        } catch (e: Exception) {
            return print("◆ ${meta.kind.display} “${meta.title}” (v${meta.latest}). The viewer couldn't start: ${e.message ?: e}")
        }
        print(artifactCard(meta, url, created = true))
        if (autoOpen) openOrPrint(desktop, url, print)
    }
}

private fun CliktCommand.rootOption() =
    option("--root", hidden = true, help = "Artifacts folder (tests)")

private fun storeAt(root: String?) = ArtifactStore(root?.let { Path.of(it) } ?: ArtifactStore.DEFAULT_ROOT)

private val WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

class ArtifactsCommand : CliktCommand(name = "artifacts", help = "List, open, undo and remove the diagrams, decks, sheets, charts, pages and flows SoPhi made") {
    override fun run() = Unit
}

class ArtifactsListCommand : CliktCommand(name = "list", help = "List artifacts, newest first") {
    private val root by rootOption()
    private val session by option("--session", help = "Only this session's artifacts")
    private val kind by option("--kind", help = "Only this kind").choice(*Kind.entries.map { it.wire }.toTypedArray())
    private val json by option("--json", help = "Print a JSON array").flag()

    override fun run() {
        val all = storeAt(root).list(session).filter { kind == null || it.kind.wire == kind }
        if (json) return echo(Json.encodeToString(ListSerializer(ArtifactMeta.serializer()), all))
        if (all.isEmpty()) return echo("No artifacts yet.")
        all.forEach {
            val updated = Instant.ofEpochMilli(it.updatedAtMs).atZone(ZoneId.systemDefault()).format(WHEN)
            echo("${it.id}  ${it.kind.wire}  v${it.latest}  $updated  ${it.title}")
        }
    }
}

class ArtifactsOpenCommand : CliktCommand(name = "open", help = "Open an artifact in the browser") {
    private val root by rootOption()
    private val id by argument()
    private val exportDir by option("--export-dir", help = "Where exports from the page are saved (default: your Downloads folder)")

    override fun run() {
        val store = storeAt(root)
        if (store.get(id) == null) { echo("No artifact $id."); throw ProgramResult(1) }
        val server = ArtifactServer.ensure(store, exportDir = exportDir?.let { userPath(it) } ?: downloadsDir())
        if (exportDir != null && !server.owned) echo("A SoPhi viewer is already running, so exports go to the folder it started with.")
        runBlocking { openOrPrint(SystemDesktop.detect(), server.url(id)) { echo(it) } }
        if (server.owned) {
            echo("Serving artifacts until Ctrl-C.")
            Thread.currentThread().join()
        }
    }
}

class ArtifactsUndoCommand : CliktCommand(name = "undo", help = "Bring back the version before the one shown now") {
    private val root by rootOption()
    private val id by argument()

    override fun run() {
        val store = storeAt(root)
        if (store.get(id) == null) { echo("Nothing to undo for $id."); throw ProgramResult(1) }
        val v = try {
            store.undo(id)
        } catch (_: IllegalStateException) {
            echo("Nothing to undo for $id."); throw ProgramResult(1)
        }
        echo("$id restored to version ${v.restoredFrom} (now v${v.n})")
    }
}

class ArtifactsRemoveCommand : CliktCommand(name = "rm", help = "Remove an artifact and all its versions") {
    private val root by rootOption()
    private val id by argument()

    override fun run() {
        if (storeAt(root).remove(id)) echo("Removed $id.")
        else { echo("No artifact $id."); throw ProgramResult(1) }
    }
}

/** `~/x` → the home folder's `x`; any other path as given. Absolute and normalized. */
internal fun userPath(s: String, home: String = System.getProperty("user.home")): Path =
    (if (s == "~" || s.startsWith("~/") || s.startsWith("~\\")) Path.of(home, s.drop(1).trimStart('/', '\\')) else Path.of(s))
        .toAbsolutePath().normalize()

/** Starts the chat: `--plan-first every` and the artifact's session as [args], [prompt] as its first turn. */
internal val startChat: (List<String>, String) -> Unit = { args, prompt -> SophiCli(firstMessage = prompt).main(args) }

class ArtifactsBuildCommand(
    private val chat: (args: List<String>, prompt: String) -> Unit = startChat,
) : CliktCommand(name = "build", help = "Build from an artifact: a diagram can build, spec, tasks, deck; a deck can pptx, notes; a sheet can chart, xlsx. Every change waits for your OK.") {
    private val root by rootOption()
    private val id by argument()
    private val action by argument(help = "build, spec, tasks, deck (diagram); pptx, notes (deck); chart, xlsx (sheet)")
    private val into by option("--into", help = "The folder to build in (build, spec); nothing is written outside it")

    override fun run() {
        val store = storeAt(root)
        val meta = store.get(id) ?: run { echo("No artifact $id."); throw ProgramResult(1) }
        val a = BuildAction.parse(meta.kind, action) ?: run {
            val can = BuildAction.forKind(meta.kind).joinToString { it.wire }
            echo(if (can.isEmpty()) "A ${meta.kind.wire} has nothing to build." else "A ${meta.kind.wire} can: $can.")
            throw ProgramResult(1)
        }
        val folder = into?.let { userPath(it) }
        if (a.needsFolder && folder == null) { echo("Pick a folder first: add --into <folder>."); throw ProgramResult(1) }
        val source = store.latest(id)?.source ?: run { echo("No artifact $id."); throw ProgramResult(1) }
        // Plan-first on every change for this turn: you see the plan and approve it before anything is written.
        chat(listOf("--plan-first", "every") + listOfNotNull(meta.sessionId?.let { "--session" }, meta.sessionId), buildPrompt(a, meta, source, folder))
    }
}

private val EXPORTS = mapOf(
    Kind.DIAGRAM to listOf("mermaid", "html"), Kind.DECK to listOf("html", "pptx"), Kind.PAGE to listOf("html"),
    Kind.SHEET to listOf("csv", "xlsx"), Kind.CHART to emptyList(), Kind.FLOW to listOf("bpmn"),
)
private val EXTENSIONS = mapOf("mermaid" to "mmd", "html" to "html", "pptx" to "pptx", "csv" to "csv", "xlsx" to "xlsx", "bpmn" to "bpmn")

class ArtifactsExportCommand : CliktCommand(name = "export", help = "Save an artifact as a file: Mermaid (diagram), a standalone HTML file, PowerPoint (deck), or CSV and Excel (sheet)") {
    private val root by rootOption()
    private val id by argument()
    private val format by option("--format", help = "mermaid, html, pptx, csv, xlsx or bpmn (flow)").choice("mermaid", "html", "pptx", "csv", "xlsx", "bpmn").required()
    private val out by option("--out", help = "The file to write (default: a new file in your Downloads folder)")
    private val force by option("--force", help = "Replace --out if it exists").flag()

    override fun run() {
        val store = storeAt(root)
        val meta = store.get(id) ?: run { echo("No artifact $id."); throw ProgramResult(1) }
        val formats = EXPORTS.getValue(meta.kind)
        if (meta.kind == Kind.CHART) { echo("A chart exports as SVG or PNG from the page: sophi artifacts open $id, then Export."); throw ProgramResult(1) }
        if (format !in formats) { echo("A ${meta.kind.wire} exports as: ${formats.joinToString()}."); throw ProgramResult(1) }
        val v = store.latest(id) ?: run { echo("No artifact $id."); throw ProgramResult(1) }
        val file = out?.let { userPath(it) }
            ?: downloadsDir().also { Files.createDirectories(it) }.let { freeFile(it, fileBase(meta.title, meta.id), EXTENSIONS.getValue(format)) }
        if (out != null && Files.exists(file) && !force) { echo("$file already exists. Add --force to replace it."); throw ProgramResult(1) }
        Files.createDirectories(file.parent)
        when (format) {
            "mermaid" -> Files.writeString(file, toMermaid(Kinds.diagram(v.source)))
            "bpmn" -> Files.writeString(file, dev.sophi.artifacts.export.toBpmn(Kinds.flow(v.source)))
            "html" -> {
                // A deck's diagrams and charts, and the sheets those charts draw from.
                val diagrams = if (meta.kind == Kind.DECK) {
                    val ids = Kinds.deck(v.source).slides.flatMap { listOfNotNull(it.diagram, it.chart) }.distinct()
                    val sheets = ids.mapNotNull { c -> store.find(c)?.takeIf { it.first == Kind.CHART }?.let { Kinds.chart(it.second).sheet } }
                    (ids + sheets).distinct().mapNotNull { d -> store.latest(d)?.let { d to it.source } }.toMap()
                } else emptyMap()
                Files.writeString(file, standaloneHtml(meta, v, diagrams))
            }
            "pptx" -> {
                val deck = Kinds.deck(v.source)
                val diagrams = deck.slides.mapNotNull { it.diagram }.distinct()
                    .mapNotNull { d -> store.latest(d)?.let { d to Kinds.diagram(it.source) } }.toMap()
                if (deck.slides.any { it.layout == "diagram" }) {
                    echo("Diagram slides list their boxes here; for the pictures, export from the page (sophi artifacts open $id).")
                }
                if (deck.slides.any { it.layout == "chart" }) {
                    echo("Chart slides are drawn by the page: export from there to get them (sophi artifacts open $id).")
                }
                toPptx(deck, emptyMap(), file, diagrams)
            }
            "csv" -> Files.write(file, toCsv(Kinds.sheet(v.source)))
            "xlsx" -> toXlsx(Kinds.sheet(v.source), file)
        }
        echo("Saved $file")
    }
}
