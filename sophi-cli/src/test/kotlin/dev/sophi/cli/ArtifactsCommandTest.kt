package dev.sophi.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

class ArtifactsCommandTest : FunSpec({
    fun cmd() = ArtifactsCommand().subcommands(
        ArtifactsListCommand(), ArtifactsOpenCommand(), ArtifactsUndoCommand(), ArtifactsRemoveCommand(),
    )

    test("list with nothing stored") {
        val root = tempdir()
        cmd().test("list --root \"$root\"").output shouldBe "No artifacts yet.\n"
    }

    test("list prints one line per artifact, filtered by session and kind") {
        val store = ArtifactStore(tempdir().toPath())
        val a = store.create(Kind.DIAGRAM, "Auth flow", "s1", "{}", Author.SOPHI)
        Thread.sleep(5)
        store.create(Kind.DECK, "Pitch", "s2", "{}", Author.SOPHI)
        val all = cmd().test("list --root \"${store.root}\"").output.trim().lines()
        all.size shouldBe 2
        all[1] shouldMatch Regex("""${a.id}  diagram  v1  \d{4}-\d\d-\d\d \d\d:\d\d  Auth flow""")
        cmd().test("list --root \"${store.root}\" --session s1").output.trim().lines().single() shouldMatch Regex(".*Auth flow")
        cmd().test("list --root \"${store.root}\" --kind deck").output.trim().lines().single() shouldMatch Regex(".*Pitch")
        Json.parseToJsonElement(cmd().test("list --root \"${store.root}\" --json --kind diagram").output).jsonArray.size shouldBe 1
    }

    test("list --json with nothing stored is an empty array") {
        cmd().test("list --root \"${tempdir()}\" --json").output.trim() shouldBe "[]"
    }

    test("undo restores the previous version") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        store.save(id, 1, "two", Author.SOPHI)
        val r = cmd().test("undo --root \"${store.root}\" $id")
        r.output shouldBe "$id restored to version 1 (now v3)\n"
        r.statusCode shouldBe 0
        store.latest(id)!!.source shouldBe "one"
    }

    test("undo with nothing to undo exits 1") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        val r = cmd().test("undo --root \"${store.root}\" $id")
        r.output shouldBe "Nothing to undo for $id.\n"
        r.statusCode shouldBe 1
        cmd().test("undo --root \"${store.root}\" art-00000000").statusCode shouldBe 1
    }

    test("rm removes, and an unknown id exits 1") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        cmd().test("rm --root \"${store.root}\" $id").let { it.output shouldBe "Removed $id.\n"; it.statusCode shouldBe 0 }
        cmd().test("rm --root \"${store.root}\" $id").let { it.output shouldBe "No artifact $id.\n"; it.statusCode shouldBe 1 }
    }

    test("open of an unknown id exits 1") {
        val r = cmd().test("open --root \"${tempdir()}\" art-00000000")
        r.output shouldBe "No artifact art-00000000.\n"
        r.statusCode shouldBe 1
    }

    test("build runs a plan-first turn in the artifact's session with the build prompt") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.DIAGRAM, "Auth", "s1", "{\"nodes\":[]}", Author.SOPHI).id
        var ran: Pair<List<String>, String>? = null
        val c = ArtifactsCommand().subcommands(ArtifactsBuildCommand { args, prompt -> ran = args to prompt })
        val into = tempdir().toPath().resolve("auth")
        c.test("build --root \"${store.root}\" $id build --into \"$into\"").statusCode shouldBe 0
        ran!!.first shouldBe listOf("--plan-first", "every", "--session", "s1")
        ran!!.second.lines().first() shouldBe "Build what this diagram describes in $into. Make a plan first."
    }

    test("build without a folder, or with another kind's action, says what to do and exits 1") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.DIAGRAM, "Auth", null, "{}", Author.SOPHI).id
        val c = { ArtifactsCommand().subcommands(ArtifactsBuildCommand { _, _ -> error("must not run") }) }
        c().test("build --root \"${store.root}\" $id build").let {
            it.output shouldBe "Pick a folder first: add --into <folder>.\n"; it.statusCode shouldBe 1
        }
        c().test("build --root \"${store.root}\" $id notes").let {
            it.output shouldBe "A diagram can: build, spec, tasks, deck.\n"; it.statusCode shouldBe 1
        }
    }

    test("a folder given with ~ is under the home folder") {
        val home = tempdir().toPath().toString()
        userPath("~/auth", home) shouldBe java.nio.file.Path.of(home, "auth")
        userPath("~", home) shouldBe java.nio.file.Path.of(home)
    }

    val flow = """{"type":"flowchart","direction":"TB","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B"}],"edges":[{"from":"a","to":"b"}]}"""
    fun exportCmd() = ArtifactsCommand().subcommands(ArtifactsExportCommand())

    test("export writes Mermaid and standalone HTML, and won't replace a file without --force") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.DIAGRAM, "Flow", null, flow, Author.SOPHI).id
        val out = tempdir().toPath()
        val mmd = out.resolve("flow.mmd")
        exportCmd().test("export --root \"${store.root}\" $id --format mermaid --out \"$mmd\"").let {
            it.statusCode shouldBe 0; it.output shouldBe "Saved $mmd\n"
        }
        java.nio.file.Files.readString(mmd) shouldBe "flowchart TB\n  a[\"A\"]\n  b[\"B\"]\n  a --> b\n"
        exportCmd().test("export --root \"${store.root}\" $id --format mermaid --out \"$mmd\"").let {
            it.statusCode shouldBe 1; it.output shouldBe "$mmd already exists. Add --force to replace it.\n"
        }
        exportCmd().test("export --root \"${store.root}\" $id --format mermaid --out \"$mmd\" --force").statusCode shouldBe 0
        val html = out.resolve("flow.html")
        exportCmd().test("export --root \"${store.root}\" $id --format html --out \"$html\"").statusCode shouldBe 0
        java.nio.file.Files.readString(html) shouldContain "connect-src 'none'"
    }

    test("export of a format the kind has not exits 1") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "<p>x</p>", Author.SOPHI).id
        exportCmd().test("export --root \"${store.root}\" $id --format mermaid --out \"${tempdir()}/x.mmd\"").let {
            it.statusCode shouldBe 1; it.output shouldBe "A page exports as: html.\n"
        }
    }

    test("export of a deck as pptx lists the diagram's boxes and says the pictures come from the page") {
        val store = ArtifactStore(tempdir().toPath())
        val d = store.create(Kind.DIAGRAM, "Flow", null, flow, Author.SOPHI).id
        val id = store.create(Kind.DECK, "Pitch", null, """{"theme":"light","slides":[{"id":"s1","layout":"diagram","title":"T","diagram":"$d"}]}""", Author.SOPHI).id
        val file = tempdir().toPath().resolve("p.pptx")
        exportCmd().test("export --root \"${store.root}\" $id --format pptx --out \"$file\"").let {
            it.statusCode shouldBe 0
            it.output shouldBe "Diagram slides list their boxes here; for the pictures, export from the page (sophi artifacts open $id).\nSaved $file\n"
        }
        java.nio.file.Files.size(file) shouldNotBe 0L
    }

    test("a sheet exports as csv and xlsx; a chart says it exports from the page") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.SHEET, "Budget", null, """{"columns":[{"name":"A"}],"rows":[["=1+1"]]}""", Author.SOPHI).id
        val out = tempdir().toPath()
        exportCmd().test("export --root \"${store.root}\" $id --format csv --out \"${out.resolve("b.csv")}\"").statusCode shouldBe 0
        java.nio.file.Files.readString(out.resolve("b.csv")) shouldBe "\uFEFFA\r\n2\r\n"
        exportCmd().test("export --root \"${store.root}\" $id --format xlsx --out \"${out.resolve("b.xlsx")}\"").statusCode shouldBe 0
        java.nio.file.Files.size(out.resolve("b.xlsx")) shouldNotBe 0L
        val chart = store.create(Kind.CHART, "C", null, """{"type":"bar","sheet":"$id","x":"A","series":["A"]}""", Author.SOPHI).id
        exportCmd().test("export --root \"${store.root}\" $chart --format csv --out \"${out.resolve("c.csv")}\"").let {
            it.statusCode shouldBe 1
            it.output shouldBe "A chart exports as SVG or PNG from the page: sophi artifacts open $chart, then Export.\n"
        }
    }

    test("a flow exports as BPMN") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.FLOW, "Morning", null, dev.sophi.flows.FlowTemplates.get("morning-check")!!, Author.SOPHI).id
        val out = tempdir().toPath().resolve("m.bpmn")
        val r = ArtifactsCommand().subcommands(ArtifactsExportCommand()).test("export --root \"${store.root}\" $id --format bpmn --out \"$out\"")
        r.output shouldBe "Saved $out\n"
        java.nio.file.Files.readString(out) shouldContain "<bpmn:process"
    }
})
