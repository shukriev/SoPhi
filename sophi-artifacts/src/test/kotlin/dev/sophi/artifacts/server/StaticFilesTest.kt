package dev.sophi.artifacts.server

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith

class StaticFilesTest : FunSpec({
    fun resource(name: String) =
        StaticFilesTest::class.java.getResourceAsStream("/artifacts/web/$name")!!.use { it.readBytes().decodeToString() }

    val ours = listOf("viewer.js", "diagram.js", "deck.js", "toolbar.js", "edit-diagram.js", "edit-deck.js", "export.js", "formula.js", "sheet.js", "edit-sheet.js", "chart.js", "flow.js", "edit-flow.js")

    test("everything the viewer loads is allow-listed and served with the right type") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "<p>x</p>", Author.SOPHI).id
        val h = ArtifactServer.ensure(store)
        try {
            val html = get(h.url(id)).body()
            val refs = Regex("""(?:src|href)="([^"]+)"""").findAll(html).map { it.groupValues[1] }.toList()
            refs.shouldNotBeEmpty()
            val imports = ours.flatMap { file ->
                Regex("""(?:from|import)\s*\(?\s*['"]([^'"]+)['"]""").findAll(resource(file)).map {
                    "/static/" + it.groupValues[1].removePrefix("./")
                }.toList()
            }
            imports.shouldNotBeEmpty()
            for (ref in refs + imports) {
                ref shouldStartWith "/static/"
                val name = ref.removePrefix("/static/")
                name shouldBeIn STATIC_FILES.keys
                val r = get("http://127.0.0.1:${h.port}$ref")
                r.statusCode() shouldBe 200
                val expected = when {
                    name.endsWith(".js") -> "text/javascript"
                    name.endsWith(".css") -> "text/css"
                    else -> "text/html"
                }
                r.headers().firstValue("Content-Type").get() shouldStartWith expected
            }
            // and every allow-listed file exists
            for (name in STATIC_FILES.keys) get("http://127.0.0.1:${h.port}/static/$name").statusCode() shouldBe 200
        } finally {
            h.stop()
        }
    }

    test("renderers never write markup from text") {
        for (file in ours) {
            val js = resource(file)
            for (bad in listOf("innerHTML", "outerHTML", "insertAdjacentHTML", "document.write")) js shouldNotContain bad
        }
    }
})
