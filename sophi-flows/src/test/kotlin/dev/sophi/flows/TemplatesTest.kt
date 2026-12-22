package dev.sophi.flows

import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Kinds
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class TemplatesTest : FunSpec({
    test("the four templates are listed") {
        FlowTemplates.names() shouldBe listOf("invoices-to-sheet", "issue-worker", "morning-check", "watch-and-summarise")
    }
    test("every template is a valid flow") {
        for (name in FlowTemplates.names()) {
            withClue(name) { Kinds.check(Kind.FLOW, Json.parseToJsonElement(FlowTemplates.get(name)!!), isDiagram = { false }).shouldBeInstanceOf<Checked.Ok>() }
        }
    }
    test("an unknown template is null") { FlowTemplates.get("nope") shouldBe null }
    test("params lists a template's placeholders once each, in order") {
        FlowTemplates.paramsIn("{{b}} {{a}} {{b}}") shouldBe listOf("b", "a")
        FlowTemplates.params("morning-check") shouldBe emptyList()
    }
    test("fill puts each value in, JSON-escaped, so a Windows path stays valid") {
        val text = FlowTemplates.fill("""{"goal":"work in {{folder}} on {{repo}}"}""", mapOf("repo" to "o/r", "folder" to "C:\\code\\r"))
        Json.parseToJsonElement(text).jsonObject["goal"]!!.jsonPrimitive.content shouldBe "work in C:\\code\\r on o/r"
    }
    test("fill names every value that is missing") {
        shouldThrow<IllegalArgumentException> { FlowTemplates.fill("{{a}} {{b}} {{a}}", mapOf("b" to "x")) }.message shouldBe "missing: a"
    }
    test("fill refuses values a shell would read as code") {
        for (bad in listOf("a\"b", "a'b", "a`b", "\$(x)", "a\nb", "x".repeat(201))) {
            withClue(bad) { shouldThrow<IllegalArgumentException> { FlowTemplates.fill("{{a}}", mapOf("a" to bad)) } }
        }
    }
})
