package dev.sophi.office

import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.RuleVerdict
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

class OfficeToolsTest : FunSpec({
    val root = Files.createTempDirectory("office-tools").toRealPath()
    val tools = officeTools(root).associateBy { it.name }
    val read = tools.getValue("office_read")
    val write = tools.getValue("office_write")
    val edit = tools.getValue("office_edit")

    test("four tools; writes are DESTRUCTIVE file writes like write_file, reads are SAFE") {
        tools.keys shouldBe setOf("office_read", "office_write", "office_edit", "document_look")
        // Behind tool_search: the schemas stay out of every prompt until a turn needs them (ToolPrefixSizeTest).
        tools.values.all { it.deferred } shouldBe true
        read.riskLevel("""{"path":"a.docx"}""") shouldBe RiskLevel.SAFE
        write.riskLevel("""{"path":"a.docx"}""") shouldBe RiskLevel.DESTRUCTIVE
        edit.riskLevel("""{"path":"a.docx"}""") shouldBe RiskLevel.DESTRUCTIVE
        write.effects("""{"path":"a.docx"}""") shouldBe setOf(EffectKind.WRITES)
        edit.ruleVerdict("""{"path":"../a.xlsx"}""") shouldBe RuleVerdict.HIGH_RISK
        write.ruleVerdict("""{"path":"tmp/a.xlsx"}""") shouldBe RuleVerdict.LOW_RISK
        write.permissionSubjects("""{"path":"a.docx"}""")!!.single().text shouldBe "a.docx"
    }

    test("xlsx: write rows, set cells, add a sheet, read a range") {
        write.execute("""{"path":"out/budget.xlsx","sheets":[{"name":"Budget","rows":[["Item","Cost"],["Rent",1200],["Total","=SUM(B2:B2)"]]}]}""") shouldContain "Wrote out/budget.xlsx"
        edit.execute("""{"path":"out/budget.xlsx","sheet":"Budget","set":[{"cell":"B2","value":1300}],"add_sheet":{"name":"Notes","rows":[["ok",true]]}}""") shouldContain "Edited out/budget.xlsx"
        val all = read.execute("""{"path":"out/budget.xlsx"}""")
        all shouldContain "3\tTotal\t1300 (=SUM(B2:B2))"
        all shouldContain "## Sheet: Notes"
        read.execute("""{"path":"out/budget.xlsx","sheet":"Budget","range":"A1:A2"}""") shouldNotContain "1300"
        root.resolve("out").listDirectoryEntries().map { it.fileName.toString() } shouldBe listOf("budget.xlsx")
    }

    test("docx: write Markdown, append and replace") {
        write.execute("""{"path":"memo.docx","markdown":"# Memo\nDue Friday."}""")
        edit.execute("""{"path":"memo.docx","append":"- new point","replace":[{"find":"Friday","with":"Monday"}]}""") shouldContain "1 replaced"
        read.execute("""{"path":"memo.docx"}""") shouldBe "# Memo\nDue Monday.\n• new point"
    }

    test("pptx: write an outline and read it back") {
        write.execute("""{"path":"deck.pptx","slides":[{"title":"Plan","bullets":["a","b"],"notes":"talk"},{"title":"Thanks"}]}""") shouldContain "2 slides"
        read.execute("""{"path":"deck.pptx"}""") shouldContain "## Slide 1: Plan\na\nb\nNotes: talk"
    }

    test("refuses paths outside the folder, legacy formats, missing content and editing a deck") {
        shouldThrow<IllegalArgumentException> { write.execute("""{"path":"../x.docx","markdown":"x"}""") }.message shouldContain "escapes"
        root.resolve("old.xls").writeText("x")
        shouldThrow<IllegalArgumentException> { read.execute("""{"path":"old.xls"}""") }.message shouldContain "older binary"
        shouldThrow<IllegalArgumentException> { write.execute("""{"path":"a.docx"}""") }.message shouldContain "markdown"
        shouldThrow<IllegalArgumentException> { write.execute("""{"path":"a.txt","markdown":"x"}""") }.message shouldContain ".docx, .xlsx or .pptx"
        write.execute("""{"path":"d.pptx","slides":[{"title":"t"}]}""")
        shouldThrow<IllegalArgumentException> { edit.execute("""{"path":"d.pptx","append":"x"}""") }.message shouldContain "office_write"
        shouldThrow<IllegalArgumentException> { edit.execute("""{"path":"memo2.docx","append":"x"}""") }.message shouldContain "not found"
        root.resolve("a.docx").exists() shouldBe false
    }

    test("a symlink inside the folder that points outside is refused for read and write") {
        val outside = Files.createTempDirectory("office-outside").toRealPath()
        write.execute("""{"path":"src.docx","markdown":"secret"}""")
        val target = Files.copy(root.resolve("src.docx"), outside.resolve("t.docx"))
        val before = Files.readAllBytes(target)
        // Making symlinks needs a privilege on Windows; without one there is nothing to escape through.
        val made = runCatching {
            Files.createSymbolicLink(root.resolve("link.docx"), target)
            Files.createSymbolicLink(root.resolve("linkdir"), outside)
        }.isSuccess
        if (made) {
            shouldThrow<IllegalArgumentException> { read.execute("""{"path":"link.docx"}""") }.message shouldContain "escapes"
            shouldThrow<IllegalArgumentException> { read.execute("""{"path":"linkdir/t.docx"}""") }.message shouldContain "escapes"
            shouldThrow<IllegalArgumentException> { write.execute("""{"path":"link.docx","markdown":"x"}""") }.message shouldContain "escapes"
            shouldThrow<IllegalArgumentException> { write.execute("""{"path":"linkdir/new.docx","markdown":"x"}""") }.message shouldContain "escapes"
            shouldThrow<IllegalArgumentException> { edit.execute("""{"path":"linkdir/t.docx","append":"x"}""") }.message shouldContain "escapes"
            Files.readAllBytes(target) shouldBe before
            outside.resolve("new.docx").exists() shouldBe false
        }
    }

    test("overwriting keeps the file's POSIX permissions") {
        write.execute("""{"path":"perm.docx","markdown":"a"}""")
        val file = root.resolve("perm.docx")
        // Windows has no POSIX permissions; the ACL of the folder applies there.
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"))
            edit.execute("""{"path":"perm.docx","append":"b"}""")
            PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) shouldBe "rw-r-----"
            write.execute("""{"path":"perm.docx","markdown":"c"}""")
            PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) shouldBe "rw-r-----"
        }
    }

    test("reads over 10 MB are refused") {
        RandomAccessFile(root.resolve("big.xlsx").toFile(), "rw").use { it.setLength(10_000_001) }
        shouldThrow<IllegalArgumentException> { read.execute("""{"path":"big.xlsx"}""") }.message shouldContain "too large"
        shouldThrow<IllegalArgumentException> { edit.execute("""{"path":"big.xlsx","set":[{"cell":"A1","value":1}]}""") }.message shouldContain "too large"
    }

    test("long reads are cut at 100k characters with a note") {
        // Varied text: a run of one letter trips POI's zip-bomb guard on read.
        val md = (1..12_000).joinToString("\\n") { "row $it ${it * 7919L % 104_729}" }
        write.execute("""{"path":"long.docx","markdown":"$md"}""")
        val text = read.execute("""{"path":"long.docx"}""")
        text.substringBefore("\n…").length shouldBe 100_000
        text shouldContain "truncated at 100000 characters"
    }

    test("a failed write leaves the old file untouched and no temp file behind") {
        write.execute("""{"path":"keep/k.xlsx","sheets":[{"name":"A","rows":[["old"]]}]}""")
        val file = root.resolve("keep/k.xlsx")
        val before = Files.readAllBytes(file)
        shouldThrow<IllegalArgumentException> { write.execute("""{"path":"keep/k.xlsx","sheets":[{"name":"A"},{"name":"A"}]}""") }
        val tiny = OfficeWriteTool(root, maxBytes = 100)
        shouldThrow<IllegalArgumentException> { tiny.execute("""{"path":"keep/k.xlsx","sheets":[{"name":"B","rows":[["new"]]}]}""") }.message shouldContain "Result too large"
        Files.readAllBytes(file) shouldBe before
        root.resolve("keep").listDirectoryEntries().map { it.fileName.toString() } shouldBe listOf("k.xlsx")
    }
})
