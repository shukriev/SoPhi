package dev.sophi.office

import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.RuleVerdict
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText

class OfficeToolsTest : FunSpec({
    val root = Files.createTempDirectory("office-tools").toRealPath()
    val tools = officeTools(root).associateBy { it.name }
    val read = tools.getValue("office_read")
    val write = tools.getValue("office_write")
    val edit = tools.getValue("office_edit")

    test("three tools; writes are DESTRUCTIVE file writes like write_file, reads are SAFE") {
        tools.keys shouldBe setOf("office_read", "office_write", "office_edit")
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
})
