package dev.sophi.artifacts.export

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.Version
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.Enabled
import io.kotest.engine.spec.tempdir
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class StandaloneHtmlTest : FunSpec({
    val flow = """{"type":"flowchart","direction":"TB","nodes":[{"id":"a","label":"Ünïcode Привет 你好"},{"id":"b","label":"</script><script>alert(1)</script>"}],"edges":[{"from":"a","to":"b"}]}"""
    val meta = ArtifactMeta("art-0000abcd", Kind.DIAGRAM, "Flow <b>", null, 0, 0, 1)

    test("a diagram file needs no server and loads nothing from the network") {
        val html = standaloneHtml(meta, Version(1, Author.SOPHI, 0, flow))
        Regex("https?://(?!www\\.w3\\.org/2000/svg)").find(html) shouldBe null
        html shouldContain "connect-src 'none'"
        html shouldContain "Ünïcode Привет 你好"
        html shouldContain "renderDiagram"
        html shouldContain "dagre"
        html shouldContain "<title>Flow &lt;b&gt;</title>"
        html shouldNotContain "/static/"
    }

    test("a label can't end the script it sits in") {
        val html = standaloneHtml(meta, Version(1, Author.SOPHI, 0, flow))
        html shouldNotContain "</script><script>alert(1)"
        Regex("</script>", RegexOption.IGNORE_CASE).findAll(html).count() shouldBe Regex("<script", RegexOption.IGNORE_CASE).findAll(html).count()
    }

    test("a deck carries the diagrams its slides show") {
        val deck = """{"theme":"dark","slides":[{"id":"s1","layout":"diagram","diagram":"art-00000001"}]}"""
        val html = standaloneHtml(meta.copy(kind = Kind.DECK), Version(1, Author.SOPHI, 0, deck), mapOf("art-00000001" to flow))
        html shouldContain "renderDeck"
        html shouldContain "art-00000001"
        html shouldContain "Привет"
    }

    test("a page keeps its HTML with a CSP that blocks the network") {
        val html = standaloneHtml(meta.copy(kind = Kind.PAGE), Version(1, Author.SOPHI, 0, "<!DOCTYPE html><p>hi</p>"))
        html.startsWith("<!DOCTYPE html><meta http-equiv=\"Content-Security-Policy\"") shouldBe true
        html shouldContain "connect-src 'none'"
        html shouldContain "<p>hi</p>"
    }

    val chartDeck = """{"theme":"light","slides":[{"id":"s1","layout":"chart","chart":"art-0000c0de"}]}"""
    val chart = """{"type":"bar","sheet":"art-00005eed","x":"M","series":["V"]}"""
    val sheet = """{"columns":[{"name":"M"},{"name":"V"}],"rows":[["Jan","=1+1"]]}"""

    test("a deck carries its charts and their sheets, with the chart and formula code") {
        val html = standaloneHtml(meta.copy(kind = Kind.DECK), Version(1, Author.SOPHI, 0, chartDeck), mapOf("art-0000c0de" to chart, "art-00005eed" to sheet))
        html shouldContain "renderChart"
        html shouldContain "function evaluate"
        html shouldContain "art-00005eed"
    }

    val node = runCatching {
        ProcessBuilder("node", "--version").redirectErrorStream(true).start().let { it.waitFor(20, TimeUnit.SECONDS) && it.exitValue() == 0 }
    }.getOrDefault(false)
    test("the inlined module parses").config(
        enabledOrReasonIf = { if (node) Enabled.enabled else Enabled.disabled("node is not on PATH, so the inlined script was not parsed") },
    ) {
        val html = standaloneHtml(meta.copy(kind = Kind.DECK), Version(1, Author.SOPHI, 0, chartDeck), mapOf("art-0000c0de" to chart, "art-00005eed" to sheet))
        val js = Regex("<script type=\"module\">(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(html)!!.groupValues[1]
        val f = tempdir().toPath().resolve("boot.mjs")
        Files.writeString(f, js)
        val p = ProcessBuilder("node", "--check", f.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        p.waitFor(30, TimeUnit.SECONDS)
        if (p.exitValue() != 0) throw AssertionError(out)
    }
})
