package dev.sophi.artifacts.kinds

import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.core.test.Enabled
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.concurrent.TimeUnit

class ChartKindTest : FunSpec({
    val sales = """{"columns":[{"name":"Month"},{"name":"Revenue"},{"name":"Costs"}],
        "rows":[["Jan","100","=B2*0.5"],["Feb","-20","30"],["Mar","1e9","x"]]}"""
    val store = mapOf("art-00000001" to (Kind.SHEET to (Kinds.check(Kind.SHEET, Json.parseToJsonElement(sales)) { false } as Checked.Ok).canonical))
    fun chart(s: String) = Kinds.check(Kind.CHART, Json.parseToJsonElement(s), { store[it] }) { false }
    fun invalid(s: String, part: String) {
        val c = chart(s)
        c.shouldBeInstanceOf<Checked.Invalid>()
        c.problems.joinToString("\n") shouldContain part
    }
    val inline = """"data":{"labels":["a","b"],"series":[{"name":"S","values":[1,2]}]}"""

    test("an inline bar chart is ok") { chart("""{"type":"bar",$inline}""").shouldBeInstanceOf<Checked.Ok>() }
    test("a chart from a sheet is ok") {
        chart("""{"type":"line","sheet":"art-00000001","x":"Month","series":["Revenue","Costs"]}""").shouldBeInstanceOf<Checked.Ok>()
    }
    test("exactly one of sheet or data") {
        invalid("""{"type":"bar","sheet":"art-00000001","x":"Month","series":["Revenue"],$inline}""", "exactly one of \"sheet\" or \"data\"")
        invalid("""{"type":"bar"}""", "exactly one of \"sheet\" or \"data\"")
    }
    test("an unknown type") { invalid("""{"type":"donut",$inline}""", "type \"donut\" must be one of bar, line, area, pie, scatter") }
    test("a sheet that isn't there") {
        invalid("""{"type":"bar","sheet":"art-0000dead","x":"Month","series":["Revenue"]}""", "sheet \"art-0000dead\" not found")
    }
    test("columns must exist in the sheet") {
        invalid("""{"type":"bar","sheet":"art-00000001","x":"Month","series":["Profit"]}""", "column \"Profit\" is not in the sheet; its columns are Month, Revenue, Costs")
        invalid("""{"type":"bar","sheet":"art-00000001","series":["Revenue"]}""", "needs \"x\"")
        invalid("""{"type":"bar","sheet":"art-00000001","x":"Month"}""", "needs at least one series")
    }
    test("a pie takes one series") {
        invalid("""{"type":"pie","data":{"labels":["a"],"series":[{"name":"S","values":[1]},{"name":"T","values":[2]}]}}""", "a pie takes one series")
    }
    test("a scatter needs numeric x") {
        invalid("""{"type":"scatter",$inline}""", "a scatter needs numbers for x")
        invalid("""{"type":"scatter","sheet":"art-00000001","x":"Month","series":["Revenue"]}""", "a scatter needs numbers for x")
        chart("""{"type":"scatter","sheet":"art-00000001","x":"Revenue","series":["Costs"]}""").shouldBeInstanceOf<Checked.Ok>()
    }
    test("at most 8 series, and 3 on a scatter") {
        val nine = (1..9).joinToString(",") { """{"name":"s$it","values":[1]}""" }
        invalid("""{"type":"line","data":{"labels":["a"],"series":[$nine]}}""", "at most 8 series")
        val four = (1..4).joinToString(",") { """{"name":"s$it","values":[1]}""" }
        invalid("""{"type":"scatter","data":{"labels":["1"],"series":[$four]}}""", "a scatter takes at most 3 series")
    }
    test("at most 2,000 points") {
        val labels = (1..2001).joinToString(",") { "\"$it\"" }
        val values = (1..2001).joinToString(",")
        invalid("""{"type":"line","data":{"labels":[$labels],"series":[{"name":"S","values":[$values]}]}}""", "at most 2000 points")
    }
    test("each series has one value per label") {
        invalid("""{"type":"bar","data":{"labels":["a","b"],"series":[{"name":"S","values":[1]}]}}""", "series \"S\" has 1 values for 2 labels")
    }
    test("stacked is for bar and area") { invalid("""{"type":"line","stacked":true,$inline}""", "stacked is for bar and area") }

    test("data from a sheet uses the computed values; text is a gap") {
        val c = Kinds.chart((chart("""{"type":"line","sheet":"art-00000001","x":"Month","series":["Revenue","Costs"]}""") as Checked.Ok).canonical)
        Charts.data(c) { store[it]?.second?.let(Kinds::sheet) } shouldBe ChartData.Ok(
            listOf("Jan", "Feb", "Mar"),
            listOf(ChartData.Line("Revenue", listOf(100.0, -20.0, 1e9)), ChartData.Line("Costs", listOf(50.0, 30.0, null))),
        )
    }
    test("a removed column: the chart says its data moved") {
        val c = Kinds.chart((chart("""{"type":"bar","sheet":"art-00000001","x":"Month","series":["Costs"]}""") as Checked.Ok).canonical)
        val without = Sheet(listOf(Column("Month"), Column("Revenue")), listOf(listOf("Jan", "1")))
        Charts.data(c) { without } shouldBe ChartData.Moved("This chart's data moved: column \"Costs\" no longer exists")
        Charts.data(c) { null } shouldBe ChartData.Moved("This chart's data moved: sheet art-00000001 no longer exists")
    }

    test("a deck can show a chart") {
        val deck = """{"slides":[{"id":"s1","layout":"chart","title":"Sales","chart":"art-0000c0de"}]}"""
        val charts = mapOf("art-0000c0de" to (Kind.CHART to "{}"))
        Kinds.check(Kind.DECK, Json.parseToJsonElement(deck), { charts[it] }) { false }.shouldBeInstanceOf<Checked.Ok>()
        val c = Kinds.check(Kind.DECK, Json.parseToJsonElement(deck), { null }) { false }
        (c as Checked.Invalid).problems.single() shouldContain "chart \"art-0000c0de\" not found; create the chart first"
    }

    val node = runCatching {
        ProcessBuilder("node", "--version").redirectErrorStream(true).start().let { it.waitFor(20, TimeUnit.SECONDS) && it.exitValue() == 0 }
    }.getOrDefault(false)
    test("chart.js: axis ticks (negative, 1e9), tick labels, data from a sheet, data moved, no data").config(
        enabledOrReasonIf = { if (node) Enabled.enabled else Enabled.disabled("node is not on PATH, so chart.js was not checked") },
    ) {
        val p = ProcessBuilder("node", Path.of("src/test/js/chart.test.mjs").toAbsolutePath().toString(),
            Path.of("src/main/resources/artifacts/web").toAbsolutePath().toString()).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        p.waitFor(60, TimeUnit.SECONDS)
        if (p.exitValue() != 0) throw AssertionError("chart.js failed:\n$out")
    }
})
