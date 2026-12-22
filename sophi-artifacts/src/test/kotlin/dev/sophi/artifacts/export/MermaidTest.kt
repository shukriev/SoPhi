package dev.sophi.artifacts.export

import dev.sophi.artifacts.kinds.Diagram
import dev.sophi.artifacts.kinds.Edge
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.artifacts.kinds.Node
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

private fun res(path: String) = MermaidTest::class.java.getResourceAsStream("/artifacts/$path")!!.use { it.readBytes().decodeToString() }

/** A fixture as stored: checked and filled in, the way export reads it. */
private fun stored(name: String): Diagram {
    val c = Kinds.check(dev.sophi.artifacts.Kind.DIAGRAM, kotlinx.serialization.json.JsonPrimitive(res("fixtures/$name")), isDiagram = { false })
    return Kinds.diagram((c as dev.sophi.artifacts.kinds.Checked.Ok).canonical)
}

class MermaidTest : FunSpec({
    test("architecture becomes a flowchart with nested subgraphs") {
        toMermaid(stored("architecture.json")) shouldBe res("golden/architecture.mmd")
    }

    test("a mindmap becomes a Mermaid mindmap") {
        toMermaid(stored("mindmap.json")) shouldBe res("golden/mindmap.mmd")
    }

    test("shapes, quotes and ids Mermaid can't take") {
        val d = Diagram(
            type = "flowchart", direction = "TB",
            nodes = listOf(
                Node("a", "Box", shape = "box"), Node("b", "Round", shape = "round"), Node("c", "Is it \"ok\"?", shape = "diamond"),
                Node("d", "Store", shape = "cylinder"), Node("end", "End"), Node("dash-id", "Dash id"),
            ),
            edges = listOf(Edge("a", "b"), Edge("b", "c"), Edge("c", "d", "yes"), Edge("c", "end"), Edge("d", "dash-id")),
        )
        toMermaid(d) shouldBe res("golden/shapes.mmd")
    }

    test("a label can't break out of its line") {
        val d = Diagram(type = "flowchart", direction = "TB", nodes = listOf(Node("a", "one\ntwo]\"; click a call x()")))
        toMermaid(d) shouldContain "a[\"one two]#quot;; click a call x()\"]"
    }
})
