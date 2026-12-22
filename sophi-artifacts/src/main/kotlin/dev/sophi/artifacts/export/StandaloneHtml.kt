package dev.sophi.artifacts.export

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.Version
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** No network at all: everything the file needs is inside it. */
const val STANDALONE_CSP = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; " +
    "font-src data:; media-src data: blob:; connect-src 'none'; form-action 'none'; base-uri 'none'"

private fun web(name: String): String =
    ArtifactMeta::class.java.getResourceAsStream("/artifacts/web/$name")!!.use { it.readBytes().decodeToString() }

private fun escapeHtml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Script text that can't end or comment out the `<script>` element it sits in. */
private fun inScript(js: String) =
    js.replace(Regex("</(script)", RegexOption.IGNORE_CASE)) { "<\\/${it.groupValues[1]}" }.replace("<!--", "<\\!--")

private fun unexported(js: String) =
    js.lines().filterNot { it.startsWith("import ") }.joinToString("\n") { it.removePrefix("export ") }

/**
 * One read-only HTML file for [v]: the renderer, its CSS, dagre and the source inlined, so it opens from disk with no
 * server. A deck takes the [diagrams] (id → source) its slides show: diagrams, charts and the charts' sheets. A page keeps its own HTML under the same CSP.
 */
fun standaloneHtml(meta: ArtifactMeta, v: Version, diagrams: Map<String, String> = emptyMap()): String {
    val csp = "<meta http-equiv=\"Content-Security-Policy\" content=\"$STANDALONE_CSP\">"
    if (meta.kind == Kind.PAGE) {
        val doctype = Regex("^\\s*<!doctype[^>]*>", RegexOption.IGNORE_CASE).find(v.source)?.value.orEmpty()
        return doctype + csp + v.source.removePrefix(doctype)
    }
    val data = JsonObject(mapOf(
        "kind" to JsonPrimitive(meta.kind.wire),
        "source" to Json.parseToJsonElement(v.source),
        "diagrams" to JsonObject(diagrams.mapValues { Json.parseToJsonElement(it.value) }),
    )).toString().replace("<", "\\u003c")
    // Joined, not trimMargin'd: the inlined files have lines that start with `|`.
    val boot = listOf(
        "const D = (() => {", unexported(web("diagram.js")), "return { renderDiagram }; })();",
        "const F = (() => {", unexported(web("formula.js")), "return { evaluate, numText }; })();",
        "const C = ((evaluate, numText) => {", unexported(web("chart.js")), "return { renderChart }; })(F.evaluate, F.numText);",
        "const K = ((renderDiagram, renderChart) => {", unexported(web("deck.js")), "return { renderDeck }; })(D.renderDiagram, C.renderChart);",
        "const data = JSON.parse(document.getElementById('sophi-source').textContent);",
        "const view = document.getElementById('view');",
        "view.className = 'kind-' + data.kind;",
        "if (data.kind === 'diagram') D.renderDiagram(view, data.source);",
        "else K.renderDeck(view, data.source, {",
        "  loadDiagram: (id) => data.diagrams[id] ? Promise.resolve(data.diagrams[id]) : Promise.reject(new Error(id)),",
        "});",
    ).joinToString("\n")
    return listOf(
        "<!DOCTYPE html>", "<html lang=\"en\">", "<head>", "<meta charset=\"utf-8\">", csp,
        "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">",
        "<title>${escapeHtml(meta.title)}</title>",
        "<style>", web("viewer.css"), "</style>",
        "<script>", inScript(web("vendor/dagre.min.js")), "</script>",
        "<script type=\"application/json\" id=\"sophi-source\">$data</script>",
        "<script type=\"module\">", inScript(boot), "</script>",
        "</head>", "<body>", "<main id=\"view\"></main>", "</body>", "</html>", "",
    ).joinToString("\n")
}
