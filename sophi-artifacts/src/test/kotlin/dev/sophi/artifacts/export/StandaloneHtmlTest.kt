package dev.sophi.artifacts.export

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.Version
import io.kotest.core.spec.style.FunSpec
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
})
