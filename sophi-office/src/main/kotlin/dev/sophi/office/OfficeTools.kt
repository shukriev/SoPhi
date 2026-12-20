package dev.sophi.office

import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.permissions.pathSubject
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.RuleVerdict
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.classifyPathRisk
import dev.sophi.core.tools.realInside
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.apache.poi.xwpf.usermodel.XWPFDocument
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.extension
import kotlin.io.path.fileSize
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream

/** Same as CheckpointStore's default snapshot limit, so /undo can always restore what these tools touch. */
private const val MAX_FILE_BYTES = 10_000_000L
private const val MAX_READ_CHARS = 100_000

/** office_read, office_write, office_edit and document_look, confined to [root]. */
fun officeTools(root: Path = Paths.get("").toAbsolutePath()): List<Tool> =
    listOf(OfficeReadTool(root), OfficeWriteTool(root), OfficeEditTool(root), DocumentLookTool(root))

private val json = Json { ignoreUnknownKeys = true }

private fun pathOf(argumentsJson: String): String? =
    runCatching { json.parseToJsonElement(argumentsJson).jsonObject["path"]?.jsonPrimitive?.content }.getOrNull()

/** Shared path handling: resolve inside root, known extension, permission subjects like read_file/write_file. */
abstract class OfficeTool(protected val root: Path, protected val maxBytes: Long) : Tool {
    /** Behind tool_search: three large schemas most turns never need stay out of the prompt. */
    override val deferred = true
    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        pathOf(argumentsJson)?.let { pathSubject(root, root.resolve(it).normalize()) }?.let { listOf(it) }

    protected fun resolve(raw: String): Pair<Path, String> {
        val path = root.resolve(raw).normalize()
        // Real path too: a symlink inside the folder must not lead outside it.
        require(path.startsWith(root) && realInside(root, path)) { "Path escapes working directory: $raw" }
        val ext = path.extension.lowercase()
        require(ext !in setOf("doc", "xls", "ppt")) { "$raw is an older binary Office file; save it as .${ext}x first" }
        require(ext in setOf("docx", "xlsx", "pptx")) { "Only .docx, .xlsx or .pptx files: $raw" }
        return path to ext
    }

    protected fun existing(raw: String): Pair<Path, String> {
        val (path, ext) = resolve(raw)
        require(path.isRegularFile()) { "File not found: $raw" }
        require(path.fileSize() <= maxBytes) { "File too large (max $maxBytes bytes): $raw" }
        return path to ext
    }
}

/** For write and edit: DESTRUCTIVE like write_file, so the round is checkpointed and /undo restores the file. */
abstract class OfficeWritingTool(root: Path, maxBytes: Long) : OfficeTool(root, maxBytes) {
    override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
    override fun effects(argumentsJson: String) = setOf(EffectKind.WRITES)
    override fun ruleVerdict(argumentsJson: String): RuleVerdict =
        pathOf(argumentsJson)?.let { classifyPathRisk(root, it) } ?: RuleVerdict.LOW_RISK

    /** Writes to a temp file next to [path], then moves it into place: a failed write never leaves half a file. */
    protected fun save(path: Path, write: (OutputStream) -> Unit) {
        path.parent?.let(Files::createDirectories)
        val tmp = Files.createTempFile(path.parent, ".${path.fileName}", ".tmp")
        try {
            // The temp file is 0600; an overwrite keeps the old file's mode (POSIX only, Windows keeps the folder's ACL).
            if (path.exists() && Files.getFileStore(tmp).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(path))
            }
            tmp.outputStream().use(write)
            require(tmp.fileSize() <= maxBytes) { "Result too large (max $maxBytes bytes): ${root.relativize(path)}" }
            runCatching { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
                .getOrElse { Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING) }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}

@Serializable
private data class ReadArgs(val path: String, val sheet: String? = null, val range: String? = null)

class OfficeReadTool(root: Path = Paths.get("").toAbsolutePath(), maxBytes: Long = MAX_FILE_BYTES) : OfficeTool(root, maxBytes) {
    override val name = "office_read"
    override val description = "Read a Word (.docx), Excel (.xlsx) or PowerPoint (.pptx) file in the working directory. " +
        "docx: text as Markdown with tables. xlsx: rows with row numbers and column letters (formulas show value and formula); " +
        "optional sheet and A1 range. pptx: each slide's title, text and speaker notes."
    override val parametersJson = """
        {"type":"object","properties":{"path":{"type":"string","description":"Path to the file, relative to the working directory"},"sheet":{"type":"string","description":"xlsx only: one sheet by name (default: all)"},"range":{"type":"string","description":"xlsx only: A1 range such as B2:D20"}},"required":["path"]}
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): String {
        val args = json.decodeFromString<ReadArgs>(argumentsJson)
        val (path, ext) = existing(args.path)
        val text = path.inputStream().use {
            when (ext) {
                "docx" -> readDocx(it)
                "xlsx" -> readXlsx(it, args.sheet, args.range)
                else -> readPptx(it)
            }
        }
        return if (text.length <= MAX_READ_CHARS) text
        else text.take(MAX_READ_CHARS) + "\n… truncated at $MAX_READ_CHARS characters; read a sheet or range for the rest"
    }
}

@Serializable
private data class SheetArg(val name: String, val rows: List<List<JsonElement>> = emptyList())

@Serializable
private data class SlideArg(val title: String, val bullets: List<String> = emptyList(), val notes: String? = null)

@Serializable
private data class WriteArgs(val path: String, val markdown: String? = null, val sheets: List<SheetArg>? = null, val slides: List<SlideArg>? = null)

private fun JsonElement.toCellValue(): Any? = when {
    this is JsonNull -> null
    this !is JsonPrimitive -> toString()
    isString -> content
    else -> booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
}

class OfficeWriteTool(root: Path = Paths.get("").toAbsolutePath(), maxBytes: Long = MAX_FILE_BYTES) : OfficeWritingTool(root, maxBytes) {
    override val name = "office_write"
    override val description = "Create or replace a Word, Excel or PowerPoint file in the working directory. " +
        ".docx from markdown (# headings, - bullets, 1. items, **bold**, | pipe | tables |); " +
        ".xlsx from sheets of rows (numbers stay numbers, \"=SUM(A1:A3)\" is a formula); " +
        ".pptx from slides, each a title with bullets and optional speaker notes."
    override val parametersJson = """
        {"type":"object","properties":{"path":{"type":"string","description":"Path ending in .docx, .xlsx or .pptx, relative to the working directory"},"markdown":{"type":"string","description":".docx: the document as Markdown"},"sheets":{"type":"array","description":".xlsx: sheets in order","items":{"type":"object","properties":{"name":{"type":"string"},"rows":{"type":"array","items":{"type":"array","items":{}}}},"required":["name"]}},"slides":{"type":"array","description":".pptx: slides in order","items":{"type":"object","properties":{"title":{"type":"string"},"bullets":{"type":"array","items":{"type":"string"}},"notes":{"type":"string"}},"required":["title"]}}},"required":["path"]}
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): String {
        val args = json.decodeFromString<WriteArgs>(argumentsJson)
        val (path, ext) = resolve(args.path)
        val replaced = path.exists()
        val what = when (ext) {
            "docx" -> {
                val md = requireNotNull(args.markdown) { "Writing a .docx needs 'markdown'" }
                save(path) { out -> XWPFDocument().use { it.addMarkdown(md); it.write(out) } }
                "document"
            }
            "xlsx" -> {
                val sheets = requireNotNull(args.sheets?.takeIf { it.isNotEmpty() }) { "Writing a .xlsx needs 'sheets'" }
                save(path) { out ->
                    XSSFWorkbook().use { wb -> sheets.forEach { s -> wb.addSheetRows(s.name, s.rows.map { r -> r.map { it.toCellValue() } }) }; wb.write(out) }
                }
                "${sheets.size} sheet(s)"
            }
            else -> {
                val slides = requireNotNull(args.slides?.takeIf { it.isNotEmpty() }) { "Writing a .pptx needs 'slides'" }
                save(path) { out -> writeDeck(slides.map { Slide(it.title, it.bullets, it.notes) }, out) }
                "${slides.size} slides"
            }
        }
        return "Wrote ${args.path}: $what" + if (replaced) " (replaced the old file)" else ""
    }
}

@Serializable
private data class CellArg(val cell: String, val value: JsonElement = JsonNull)

@Serializable
private data class ReplaceArg(val find: String, val with: String)

@Serializable
private data class EditArgs(
    val path: String,
    val sheet: String? = null,
    val set: List<CellArg> = emptyList(),
    @SerialName("add_sheet") val addSheet: SheetArg? = null,
    val append: String? = null,
    val replace: List<ReplaceArg> = emptyList(),
)

class OfficeEditTool(root: Path = Paths.get("").toAbsolutePath(), maxBytes: Long = MAX_FILE_BYTES) : OfficeWritingTool(root, maxBytes) {
    override val name = "office_edit"
    override val description = "Change an existing Word or Excel file in the working directory. " +
        ".xlsx: 'set' cells on 'sheet' (default first sheet; \"=…\" is a formula), 'add_sheet' with optional rows. " +
        ".docx: 'append' Markdown at the end, 'replace' text (every match). To change a deck, rewrite it with office_write."
    override val parametersJson = """
        {"type":"object","properties":{"path":{"type":"string","description":"Path to a .xlsx or .docx, relative to the working directory"},"sheet":{"type":"string","description":".xlsx: sheet for 'set' (default: first)"},"set":{"type":"array","description":".xlsx: cells to set","items":{"type":"object","properties":{"cell":{"type":"string","description":"A1 address"},"value":{}},"required":["cell"]}},"add_sheet":{"type":"object","description":".xlsx: a new sheet","properties":{"name":{"type":"string"},"rows":{"type":"array","items":{"type":"array","items":{}}}},"required":["name"]},"append":{"type":"string","description":".docx: Markdown to add at the end"},"replace":{"type":"array","description":".docx: text replacements","items":{"type":"object","properties":{"find":{"type":"string"},"with":{"type":"string"}},"required":["find","with"]}}},"required":["path"]}
    """.trimIndent()

    override suspend fun execute(argumentsJson: String): String {
        val args = json.decodeFromString<EditArgs>(argumentsJson)
        val (path, ext) = existing(args.path)
        return when (ext) {
            "xlsx" -> {
                require(args.set.isNotEmpty() || args.addSheet != null) { "Editing a .xlsx needs 'set' or 'add_sheet'" }
                val wb = path.inputStream().use { XSSFWorkbook(it) }
                wb.use {
                    if (args.set.isNotEmpty()) {
                        val sheet = args.sheet?.let { n -> wb.getSheet(n) ?: throw IllegalArgumentException("No sheet '$n'; sheets: ${wb.joinToString { it.sheetName }}") }
                            ?: wb.getSheetAt(0)
                        args.set.forEach { sheet.setCell(it.cell, it.value.toCellValue()) }
                    }
                    args.addSheet?.let { s -> wb.addSheetRows(s.name, s.rows.map { r -> r.map { it.toCellValue() } }) }
                    save(path) { out -> wb.write(out) }
                }
                "Edited ${args.path}: ${args.set.size} cell(s) set" + (args.addSheet?.let { ", sheet '${it.name}' added" } ?: "")
            }
            "docx" -> {
                require(args.append != null || args.replace.isNotEmpty()) { "Editing a .docx needs 'append' or 'replace'" }
                val doc = path.inputStream().use { XWPFDocument(it) }
                val replaced = doc.use {
                    val n = args.replace.sumOf { r -> doc.replaceText(r.find, r.with) }
                    args.append?.let(doc::addMarkdown)
                    save(path) { out -> doc.write(out) }
                    n
                }
                "Edited ${args.path}: $replaced replaced" + if (args.append != null) ", text appended" else ""
            }
            else -> throw IllegalArgumentException("office_edit can't change a deck; rewrite it with office_write")
        }
    }
}
