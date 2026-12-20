package dev.sophi.artifacts.kinds

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ExprTest : FunSpec({
    fun t(text: String, vars: Map<String, String> = emptyMap()) = Expr.eval(Expr.parse(text).getOrThrow(), vars)
    fun error(text: String) = Expr.parse(text).exceptionOrNull()!!.message!!
    val v = mapOf("check.result" to "3 late invoices", "n.result" to "12", "ask.answer" to "Yes")

    test("== and != compare strings") {
        t("\${ask.answer} == \"Yes\"", v) shouldBe true
        t("\${ask.answer} != \"Yes\"", v) shouldBe false
    }
    test("numbers compare as numbers when both sides are numbers") {
        t("\${n.result} > 9", v) shouldBe true // "12" > "9" as strings would be false
        t("\${n.result} >= 12", v) shouldBe true
        t("\${n.result} < 12.5", v) shouldBe true
        t("\${n.result} <= 11", v) shouldBe false
        t("\${n.result} == 12.0", v) shouldBe true
    }
    test("otherwise they compare as strings") { t("\"apple\" < \"banana\"") shouldBe true }
    test("contains and matches") {
        t("\${check.result} contains \"late\"", v) shouldBe true
        t("\${check.result} matches \"^[0-9]+ late\"", v) shouldBe true
        t("\${check.result} matches \"^late\"", v) shouldBe false
    }
    test("and, or, not and parentheses") {
        t("\"a\" == \"a\" and \"b\" == \"c\"") shouldBe false
        t("\"a\" == \"a\" or \"b\" == \"c\"") shouldBe true
        t("not \"a\" == \"b\"") shouldBe true
        t("not (\"a\" == \"a\" or \"b\" == \"b\")") shouldBe false
    }
    test("precedence: not binds tightest, then and, then or") {
        // (not a) and b or c, with bare values true when non-empty and not false/no/0
        t("not \${a.result} and \${b.result} or \${c.result}", mapOf("a.result" to "", "b.result" to "yes", "c.result" to "")) shouldBe true
        t("not \${a.result} and \${b.result} or \${c.result}", mapOf("a.result" to "x", "b.result" to "yes", "c.result" to "")) shouldBe false
        t("not \${a.result} and \${b.result} or \${c.result}", mapOf("a.result" to "x", "b.result" to "", "c.result" to "1")) shouldBe true
    }
    test("a missing variable is empty") {
        t("\${gone.result} == \"\"") shouldBe true
        t("\${gone.result}") shouldBe false
    }
    test("a catastrophic regex gives false within the timeout") {
        val long = "a".repeat(40) + "!"
        val started = System.nanoTime()
        t("\${x.result} matches \"(a+)+\$\"", mapOf("x.result" to long)) shouldBe false
        (System.nanoTime() - started) / 1_000_000 shouldBeLessThan 1000L
    }
    test("parse errors name the column") {
        error("\${a.result} ==") shouldContain "column 15"
        error("\"open") shouldContain "column 1"
        error("\${a.size} == 1") shouldContain "column 1"
        error("(\"a\" == \"a\"") shouldContain "column 12"
    }
    test("non-ASCII letters and digits are a parse error, not a crash") {
        error("é == \"x\"") shouldContain "column 1"
        error("\"x\" == ٣") shouldContain "column 8"
        error("-٣ == 1") shouldContain "column 1"
    }
    test("over 500 characters is refused") { error("\"" + "x".repeat(500) + "\"") shouldContain "500" }
    test("the variables a condition reads") {
        Expr.vars(Expr.parse("\${a.result} == \"x\" or \${b.answer} contains \"y\"").getOrThrow()) shouldBe setOf("a", "b")
    }
})
