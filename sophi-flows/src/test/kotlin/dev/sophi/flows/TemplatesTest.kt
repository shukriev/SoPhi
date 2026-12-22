package dev.sophi.flows

import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Kinds
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json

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
})
