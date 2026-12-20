package dev.sophi.artifacts.kinds

import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.Enabled
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** The Kotlin engine against the golden file; the JS engine is run against the same file by node, when it's here. */
class FormulaTest : FunSpec({
    val golden = Json.parseToJsonElement(
        FormulaTest::class.java.getResourceAsStream("/artifacts/formula-golden.json")!!.use { it.readBytes().decodeToString() },
    ).jsonObject

    fun same(actual: CellValue, want: JsonElement): Boolean = when {
        want is JsonNull -> actual == CellValue.Empty
        want is JsonObject -> actual == CellValue.Err(want["err"]!!.jsonPrimitive.content)
        want is JsonPrimitive && want.isString -> actual == CellValue.Text(want.content)
        want is JsonPrimitive && want.booleanOrNull != null -> actual == CellValue.Bool(want.boolean)
        else -> actual is CellValue.Num && abs(actual.v - want.jsonPrimitive.doubleOrNull!!) <= 1e-9 * maxOf(1.0, abs(actual.v))
    }

    for (case in golden["cases"]!!.jsonArray.map { it.jsonObject }) {
        test("golden: ${case["name"]!!.jsonPrimitive.content}") {
            val rows = case["rows"]!!.jsonArray.map { r -> r.jsonArray.map { it.jsonPrimitive.content } }
            val names = case["columns"]?.jsonArray?.map { it.jsonPrimitive.content } ?: rows[0].indices.map { "c${it + 1}" }
            val values = Formula.evaluate(Sheet(names.map { Column(it) }, rows))
            for ((cell, want) in case["expect"]!!.jsonObject) {
                val (col, row) = cellAt(cell)!!
                val got = values[row - 2][col]
                if (!same(got, want)) throw AssertionError("$cell: got $got, want $want")
            }
        }
    }

    for (p in golden["parse"]!!.jsonArray.map { it.jsonObject }) {
        val f = p["formula"]!!.jsonPrimitive.content
        val ok = p["ok"]!!.jsonPrimitive.boolean
        test("golden parse: $f is ${if (ok) "valid" else "invalid"}") { (Formula.problem(f) == null) shouldBe ok }
    }

    for (n in golden["numbers"]!!.jsonArray.map { it.jsonObject }) {
        val text = n["text"]!!.jsonPrimitive.content
        val currency = n["currency"]!!.jsonPrimitive.boolean
        test("golden number: \"$text\" (currency $currency)") {
            canonicalNumber(text, currency) shouldBe (n["expect"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
    }

    test("a parse problem says what is wrong") {
        Formula.problem("=FOO(1)")!!.lowercase().contains("foo") shouldBe true
        Formula.problem("=ROUND(1)")!!.contains("ROUND") shouldBe true
    }

    test("a chain of 2,000 cells up the sheet stops at the depth limit instead of overflowing the stack") {
        val rows = (2..2001).map { r -> listOf(if (r == 2001) "1" else "=A${r + 1}+1") }
        val values = Formula.evaluate(Sheet(listOf(Column("n")), rows))
        values[0][0].shouldBeInstanceOf<CellValue.Err>().code shouldBe "#DEPTH"
        values[1999][0] shouldBe CellValue.Num(1.0)
    }

    test("a formula nested or chained too deep is a parse problem, not a stack overflow") {
        Formula.problem("=" + "(".repeat(20_000) + "1" + ")".repeat(20_000)).shouldNotBeNull()
        Formula.problem("=" + "-".repeat(40_000) + "1").shouldNotBeNull()
        Formula.problem("=1" + "+1".repeat(45_000)).shouldNotBeNull()
        Formula.problem("=" + "(".repeat(MAX_OPERATORS) + "1" + ")".repeat(MAX_OPERATORS)) shouldBe null
    }

    test("a chain of cells each as deep as allowed gives #DEPTH, not a stack overflow") {
        val n = MAX_OPERATORS / 2 // "(-" is two operators: each cell is as deep as one may be
        val rows = (2..601).map { r -> listOf(if (r == 601) "1" else "=" + "(-".repeat(n) + "A${r + 1}" + ")".repeat(n)) }
        Formula.problem(rows[0][0]) shouldBe null
        Formula.evaluate(Sheet(listOf(Column("n")), rows))[0][0].shouldBeInstanceOf<CellValue.Err>().code shouldBe "#DEPTH"
    }

    // CI on Linux and Windows has node; a machine without it skips this with the reason.
    val node = runCatching {
        ProcessBuilder("node", "--version").redirectErrorStream(true).start().let { it.waitFor(20, TimeUnit.SECONDS) && it.exitValue() == 0 }
    }.getOrDefault(false)
    test("the JS engine (formula.js) passes the same golden file").config(
        enabledOrReasonIf = { if (node) Enabled.enabled else Enabled.disabled("node is not on PATH, so formula.js was not checked against the golden file") },
    ) {
        val web = Path.of("src/main/resources/artifacts/web/formula.js").toAbsolutePath()
        val goldenFile = Path.of("src/test/resources/artifacts/formula-golden.json").toAbsolutePath()
        val runner = Path.of("src/test/js/formula.golden.mjs").toAbsolutePath()
        Files.exists(web) shouldBe true
        val p = ProcessBuilder("node", runner.toString(), web.toString(), goldenFile.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        p.waitFor(60, TimeUnit.SECONDS)
        if (p.exitValue() != 0) throw AssertionError("formula.js failed the golden file:\n$out")
    }
})
