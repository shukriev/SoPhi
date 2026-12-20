package dev.sophi.artifacts.server

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Kinds
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files

private fun fixture(name: String) =
    FixturesTest::class.java.getResourceAsStream("/artifacts/fixtures/$name")!!.use { it.readBytes().decodeToString() }

private const val HOSTILE_TITLE = "<img src=x onerror=alert(1)></title><script>alert(5)</script>"

/** Loads every fixture into [store]; returns (name, id) pairs. Fails on a fixture that doesn't validate. */
private fun loadFixtures(store: ArtifactStore): List<Pair<String, String>> {
    fun add(kind: Kind, title: String, raw: String): String {
        val c = Kinds.check(kind, JsonPrimitive(raw), store::find) { store.get(it)?.kind == Kind.DIAGRAM }
        c.shouldBeInstanceOf<Checked.Ok>()
        return store.create(kind, title, "fixtures", c.canonical, Author.SOPHI).id
    }
    val flow = add(Kind.DIAGRAM, "Password reset", fixture("flowchart.json"))
    val arch = add(Kind.DIAGRAM, "Payments architecture", fixture("architecture.json"))
    val mind = add(Kind.DIAGRAM, "Trip planning", fixture("mindmap.json"))
    val deck = add(Kind.DECK, "Payments, rebuilt", fixture("deck.json").replace("@ARCH@", arch))
    val page = add(Kind.PAGE, "Counter page", fixture("page.html"))
    val hostile = add(Kind.DIAGRAM, HOSTILE_TITLE, fixture("hostile.json"))
    val hostileDeck = add(Kind.DECK, HOSTILE_TITLE, fixture("hostile-deck.json").replace("@HOSTILE@", hostile))
    val sheet = add(Kind.SHEET, "Household budget", fixture("budget.json"))
    val hostileSheet = add(Kind.SHEET, HOSTILE_TITLE, fixture("hostile-sheet.json"))
    fun chart(title: String, json: String) = add(Kind.CHART, title, json.replace("@SHEET@", sheet))
    val inline = { type: String, extra: String ->
        """{"type":"$type",$extra"data":{"labels":["Q1","Q2","Q3","Q4"],"series":[{"name":"North","values":[120,-40,310,90]},
            {"name":"South","values":[80,60,-20,140]},{"name":"West","values":[50,70,90,null]}]}}"""
    }
    val charts = listOf(
        "chart-bar-sheet" to chart("Budget by month", """{"type":"bar","title":"Jan and Feb","sheet":"@SHEET@","x":"Item","series":["Jan","Feb"]}"""),
        "chart-bar-negative" to chart("Profit by region", inline("bar", "\"title\":\"Profit by region\",")),
        "chart-bar-stacked" to chart("Stacked", inline("bar", "\"stacked\":true,")),
        "chart-line" to chart("Line", inline("line", "")),
        "chart-area" to chart("Area stacked", inline("area", "\"stacked\":true,")),
        "chart-pie" to chart("Pie", """{"type":"pie","title":"Share","data":{"labels":["A","B","C","D","E","F","G","H","I","J"],
            "series":[{"name":"Votes","values":[30,20,15,10,8,6,4,3,2,2]}]}}"""),
        "chart-scatter" to chart("Scatter", """{"type":"scatter","data":{"labels":["1","2.5","4","7"],"series":[{"name":"A","values":[3,5,-2,8]},{"name":"B","values":[1,2,3,4]}]}}"""),
        "chart-large" to chart("Large", """{"type":"bar","data":{"labels":["2024","2025","2026"],"series":[{"name":"Revenue","values":[1e9,2.5e9,4.2e9]}]}}"""),
        "chart-empty" to chart("Empty", """{"type":"line","title":"Nothing yet","data":{"labels":["a","b"],"series":[{"name":"S","values":[null,null]}]}}"""),
    )
    val moved = add(Kind.SHEET, "Shrinking sheet", """{"columns":[{"name":"M"},{"name":"V"}],"rows":[["Jan","1"]]}""")
    val movedChart = add(Kind.CHART, "Data moved", """{"type":"bar","sheet":"$moved","x":"M","series":["V"]}""")
    store.save(moved, 1, """{"columns":[{"name":"M"}],"rows":[["Jan"]]}""", Author.YOU)
    val chartDeck = add(Kind.DECK, "Deck with a chart", """{"theme":"dark","slides":[{"id":"s1","layout":"chart","title":"Profit","chart":"${charts[1].second}"},
        {"id":"s2","layout":"chart","title":"From the sheet","chart":"${charts[0].second}"}]}""")
    return charts + listOf("chart-moved" to movedChart, "chart-deck" to chartDeck, "sheet" to sheet, "hostile-sheet" to hostileSheet, "flowchart" to flow, "architecture" to arch, "mindmap" to mind, "deck" to deck, "page" to page,
        "hostile" to hostile, "hostile-deck" to hostileDeck)
}

class FixturesTest : FunSpec({
    test("every fixture validates") {
        loadFixtures(ArtifactStore(Files.createTempDirectory("artifact-fixtures")))
    }

    // Hand check (plan Task 5 step 5): SOPHI_ARTIFACTS_SERVE=1 mvn -o -pl sophi-artifacts test
    // prints a URL per fixture and serves them until the build is stopped.
    test("serve fixtures for a hand check").config(enabled = System.getenv("SOPHI_ARTIFACTS_SERVE") != null) {
        val store = ArtifactStore(Files.createTempDirectory("artifact-fixtures"))
        val ids = loadFixtures(store)
        val h = ArtifactServer.ensure(store)
        ids.forEach { (name, id) -> println("FIXTURE $name ${h.url(id)}") }
        System.out.flush()
        Thread.sleep(Long.MAX_VALUE)
    }

    // Hand check (A6 Task 4): SOPHI_ARTIFACTS_EXPORT_DIR=<dir> mvn -o -pl sophi-artifacts test -Dtest=FixturesTest
    // writes the budget fixture as budget.xlsx and budget.csv, to open in Excel, Numbers and LibreOffice.
    test("write sheet exports for a hand check").config(enabled = System.getenv("SOPHI_ARTIFACTS_EXPORT_DIR") != null) {
        val dir = java.nio.file.Path.of(System.getenv("SOPHI_ARTIFACTS_EXPORT_DIR"))
        val sheet = Kinds.sheet((Kinds.check(Kind.SHEET, JsonPrimitive(fixture("budget.json"))) { false } as Checked.Ok).canonical)
        dev.sophi.artifacts.export.toXlsx(sheet, dir.resolve("budget.xlsx"))
        Files.write(dir.resolve("budget.csv"), dev.sophi.artifacts.export.toCsv(sheet))
    }
})
