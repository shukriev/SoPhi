package dev.sophi.artifacts.kinds

import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

class KindsTest : FunSpec({
    val none: (String) -> Boolean = { false }
    fun j(s: String): JsonElement = Json.parseToJsonElement(s)
    fun diagram(s: String) = Kinds.check(Kind.DIAGRAM, j(s), isDiagram = none)
    fun problems(c: Checked): List<String> = (c as Checked.Invalid).problems
    fun invalid(c: Checked, part: String) {
        c.shouldBeInstanceOf<Checked.Invalid>()
        c.problems.joinToString("\n") shouldContain part
    }

    val flow = """{"type":"flowchart","nodes":[{"id":"a","label":"Start"},{"id":"b","label":"Check","shape":"diamond"},
        {"id":"c","label":"End"}],"edges":[{"from":"a","to":"b"},{"from":"b","to":"c","label":"ok"}]}"""

    test("a valid 3-node flowchart is ok, with the default direction filled in") {
        val c = diagram(flow)
        c.shouldBeInstanceOf<Checked.Ok>()
        c.canonical shouldContain "\"direction\":\"TB\""
    }

    test("the same diagram as a JSON string gives the same canonical") {
        Kinds.check(Kind.DIAGRAM, JsonPrimitive(flow), isDiagram = none) shouldBe diagram(flow)
    }

    test("a mindmap defaults to LR") {
        val c = diagram("""{"type":"mindmap","nodes":[{"id":"r","label":"Root"},{"id":"k","label":"Kid"}],"edges":[{"from":"r","to":"k"}]}""")
        (c as Checked.Ok).canonical shouldContain "\"direction\":\"LR\""
    }

    test("broken JSON text is invalid, not a crash") {
        invalid(Kinds.check(Kind.DIAGRAM, JsonPrimitive("{nope"), isDiagram = none), "not valid JSON")
    }

    test("missing nodes is invalid") { invalid(diagram("""{"type":"flowchart"}"""), "nodes") }
    test("unknown type") { invalid(diagram("""{"type":"pie","nodes":[{"id":"a","label":"A"}]}"""), "type \"pie\"") }
    test("bad direction") { invalid(diagram("""{"type":"flowchart","direction":"RL","nodes":[{"id":"a","label":"A"}]}"""), "direction \"RL\"") }
    test("no nodes") { invalid(diagram("""{"type":"flowchart","nodes":[]}"""), "1 to 200 nodes") }
    test("too many nodes") {
        val nodes = (1..201).joinToString(",") { """{"id":"n$it","label":"N"}""" }
        invalid(diagram("""{"type":"flowchart","nodes":[$nodes]}"""), "1 to 200 nodes")
    }
    test("bad id") { invalid(diagram("""{"type":"flowchart","nodes":[{"id":"a b","label":"A"}]}"""), "node \"a b\": id") }
    test("duplicate id across nodes and groups") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"}],"groups":[{"id":"a","label":"G"}]}"""), "\"a\": id is used twice")
    }
    test("empty label") { invalid(diagram("""{"type":"flowchart","nodes":[{"id":"a","label":""}]}"""), "node \"a\": label") }
    test("long label") { invalid(diagram("""{"type":"flowchart","nodes":[{"id":"a","label":"${"x".repeat(201)}"}]}"""), "node \"a\": label") }
    test("bad shape") { invalid(diagram("""{"type":"flowchart","nodes":[{"id":"a","label":"A","shape":"star"}]}"""), "node \"a\": shape \"star\"") }
    test("unknown group") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"db","label":"DB","group":"backend"}]}"""), "node \"db\": group \"backend\" does not exist")
    }
    test("unknown parent") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"}],"groups":[{"id":"g","label":"G","parent":"zz"}]}"""), "group \"g\": parent \"zz\" does not exist")
    }
    test("group parent cycle") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"g1"}],
            "groups":[{"id":"g1","label":"G1","parent":"g2"},{"id":"g2","label":"G2","parent":"g1"}]}"""), "cycle")
    }
    test("unknown edge end") {
        invalid(diagram("""{"type":"flowchart","nodes":[{"id":"a","label":"A"}],"edges":[{"from":"a","to":"zz"}]}"""), "edge a -> zz: node \"zz\" does not exist")
    }
    test("mindmap with two roots") {
        invalid(diagram("""{"type":"mindmap","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B"}]}"""), "exactly one root")
    }
    test("mindmap node with two parents") {
        invalid(diagram("""{"type":"mindmap","nodes":[{"id":"r","label":"R"},{"id":"a","label":"A"},{"id":"b","label":"B"}],
            "edges":[{"from":"r","to":"a"},{"from":"r","to":"b"},{"from":"a","to":"b"}]}"""), "node \"b\": a mindmap node has one parent")
    }
    test("mindmap with groups") {
        invalid(diagram("""{"type":"mindmap","nodes":[{"id":"r","label":"R"}],"groups":[{"id":"g","label":"G"}]}"""), "no groups")
    }
    test("a blank, none, root or null group parent means a top-level group") {
        for (p in listOf("\"\"", "\" \"", "\"none\"", "\"None\"", "\"root\"", "null")) {
            val c = diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"g"}],"groups":[{"id":"g","label":"G","parent":$p}]}""")
            c.shouldBeInstanceOf<Checked.Ok>()
            c.canonical shouldBe diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"g"}],"groups":[{"id":"g","label":"G"}]}""").let { (it as Checked.Ok).canonical }
        }
    }
    test("an empty group is invalid and says to list its nodes") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"}],"groups":[{"id":"g","label":"G"}]}"""),
            "group \"g\" is empty: list its node ids in \"nodes\"")
    }
    test("a group may list its nodes instead; the canonical sets group on each node") {
        val listed = diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B"}],
            "edges":[{"from":"a","to":"b"}],"groups":[{"id":"g","label":"G","nodes":["a","b"]}]}""")
        listed shouldBe diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"g"},{"id":"b","label":"B","group":"g"}],
            "edges":[{"from":"a","to":"b"}],"groups":[{"id":"g","label":"G"}]}""")
        listed.shouldBeInstanceOf<Checked.Ok>()
    }
    test("a node listed in an outer and an inner group sits in the inner one") {
        val c = diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"}],
            "groups":[{"id":"outer","label":"O","nodes":["a"]},{"id":"kid","label":"K","parent":"outer","nodes":["a"]}]}""")
        (c as Checked.Ok).canonical shouldContain "\"group\":\"kid\""
    }
    test("a node listed in two unrelated groups is invalid") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B","group":"h"}],
            "groups":[{"id":"g","label":"G","nodes":["a"]},{"id":"h","label":"H","nodes":["a"]}]}"""), "node \"a\" is listed in two groups: g, h")
    }
    test("a group listing an unknown node is invalid") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"g"}],"groups":[{"id":"g","label":"G","nodes":["zz"]}]}"""),
            "group \"g\": node \"zz\" does not exist")
    }
    test("several nodes and no edges is invalid") {
        invalid(diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B"}]}"""), "no edges: connect the nodes")
    }
    test("a group holding only a child group is not empty") {
        diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"kid"}],
            "groups":[{"id":"outer","label":"O"},{"id":"kid","label":"K","parent":"outer"}]}""").shouldBeInstanceOf<Checked.Ok>()
    }
    test("a parent naming a real group called root is kept") {
        val c = diagram("""{"type":"architecture","nodes":[{"id":"a","label":"A","group":"g"}],
            "groups":[{"id":"root","label":"R"},{"id":"g","label":"G","parent":"root"}]}""")
        (c as Checked.Ok).canonical shouldContain "\"parent\":\"root\""
    }
    test("mindmap nodes must all hang off the root") {
        invalid(diagram("""{"type":"mindmap","nodes":[{"id":"r","label":"R"},{"id":"a","label":"A"},{"id":"b","label":"B"}],
            "edges":[{"from":"a","to":"b"},{"from":"b","to":"a"}]}"""), "node \"a\": not reachable from the root \"r\"")
    }
    test("30 bad nodes give exactly 10 problems") {
        val nodes = (1..30).joinToString(",") { """{"id":"n$it","label":""}""" }
        problems(diagram("""{"type":"flowchart","nodes":[$nodes]}""")) shouldHaveSize 10
    }

    // Deck
    fun deck(s: String, isDiagram: (String) -> Boolean = none) = Kinds.check(Kind.DECK, j(s), isDiagram = isDiagram)
    val goodDeck = """{"slides":[{"id":"s1","layout":"title","title":"Hi"},{"id":"s2","layout":"bullets","title":"T","bullets":["a"]},
        {"id":"s3","layout":"two-column","title":"T","left":["a"],"right":["b"]},{"id":"s4","layout":"diagram","diagram":"art-0000abcd"},
        {"id":"s5","layout":"quote","quote":"Q"}]}"""

    test("a valid deck with every layout is ok") {
        deck(goodDeck) { it == "art-0000abcd" }.shouldBeInstanceOf<Checked.Ok>()
    }
    test("a diagram slide with an unknown id") {
        val c = deck("""{"slides":[{"id":"s1","layout":"title","title":"Hi"},{"id":"s2","layout":"diagram","diagram":"art-12345678"}]}""")
        problems(c) shouldBe listOf(
            "slide \"s2\": diagram \"art-12345678\" not found; create the diagram first with artifact_create and use the id it returns"
        )
    }
    test("no slides") { invalid(deck("""{"slides":[]}"""), "1 to 60 slides") }
    test("duplicate slide ids") { invalid(deck("""{"slides":[{"id":"s1","layout":"quote","quote":"q"},{"id":"s1","layout":"quote","quote":"q"}]}"""), "slide \"s1\": id is used twice") }
    test("bad layout") { invalid(deck("""{"slides":[{"id":"s1","layout":"grid"}]}"""), "slide \"s1\": layout \"grid\"") }
    test("title needs a title") { invalid(deck("""{"slides":[{"id":"s1","layout":"title"}]}"""), "slide \"s1\": layout title needs \"title\"") }
    test("bullets need 1 to 12 bullets") {
        invalid(deck("""{"slides":[{"id":"s1","layout":"bullets","title":"T","bullets":[]}]}"""), "slide \"s1\": needs 1 to 12 bullets")
    }
    test("two-column needs left and right") { invalid(deck("""{"slides":[{"id":"s1","layout":"two-column","title":"T","left":["a"]}]}"""), "needs \"right\"") }
    test("quote needs a quote") { invalid(deck("""{"slides":[{"id":"s1","layout":"quote"}]}"""), "needs \"quote\"") }
    test("bad theme") { invalid(deck("""{"theme":"neon","slides":[{"id":"s1","layout":"quote","quote":"q"}]}"""), "theme \"neon\"") }

    // Sheet
    fun sheet(s: String) = Kinds.check(Kind.SHEET, j(s), isDiagram = none)
    test("a valid sheet is ok; numbers in local formats become canonical in number, currency and auto columns") {
        val c = sheet("""{"columns":[{"name":"Item","type":"text"},{"name":"Cost","type":"currency"},{"name":"Qty"},{"name":"Total","type":"number"}],
            "rows":[["1,5","€1.234,50","1 234","=B2*C2"]]}""")
        c.shouldBeInstanceOf<Checked.Ok>()
        Kinds.sheet(c.canonical) shouldBe Sheet(
            listOf(Column("Item", "text"), Column("Cost", "currency"), Column("Qty", "auto"), Column("Total", "number")),
            listOf(listOf("1,5", "1234.50", "1234", "=B2*C2")),
        )
    }
    test("numbers, true/false and null in rows are read as cell text") {
        val c = sheet("""{"columns":[{"name":"A"},{"name":"B"},{"name":"C"}],"rows":[[12.5,null,true]]}""")
        Kinds.sheet((c as Checked.Ok).canonical).rows shouldBe listOf(listOf("12.5", "", "TRUE"))
    }
    test("column names are unique and not empty") {
        val p = problems(sheet("""{"columns":[{"name":"Cost"},{"name":"cost"},{"name":" "}],"rows":[]}"""))
        p.joinToString("\n") shouldContain "column B: the name \"cost\" is used twice"
        p.joinToString("\n") shouldContain "column C needs a name"
    }
    test("a bad column type") { invalid(sheet("""{"columns":[{"name":"A","type":"money"}],"rows":[]}"""), "type \"money\"") }
    test("every row has one cell per column") {
        invalid(sheet("""{"columns":[{"name":"A"},{"name":"B"}],"rows":[["1"]]}"""), "row 2 has 1 cells; it needs 2")
    }
    test("a formula that doesn't parse names its cell") {
        invalid(sheet("""{"columns":[{"name":"A"},{"name":"B"}],"rows":[["1","=SUM(A2"]]}"""), "B2: SUM( is not closed")
        invalid(sheet("""{"columns":[{"name":"A"}],"rows":[["=MEDIAN(1)"]]}"""), "A2: unknown function MEDIAN")
    }
    test("a cell holding a piece of the JSON is refused, naming the cell and how to write the row") {
        for (bad in listOf("], [", "{", "]", "\"", "\",", "},{", "3], [4")) {
            val row = listOf("Mon", bad).joinToString(",") { Json.encodeToString(JsonPrimitive(it)) }
            val p = problems(sheet("""{"columns":[{"name":"Day"},{"name":"Hours"}],"rows":[[$row]]}""")).joinToString("\n")
            p shouldContain "B2: "
            p shouldContain "looks like a piece of the JSON"
            p shouldContain "[\"Mon\", \"3\"]"
        }
    }
    test("ordinary text with brackets, quotes or dashes is not a JSON piece") {
        val ok = listOf("[draft]", "{tbd}", "\"quoted\"", "-", "a, b", "", "Q1 [est.]", "=SUM(B2:B3)")
        val row = ok.joinToString(",") { Json.encodeToString(JsonPrimitive(it)) }
        val cols = ok.indices.joinToString(",") { """{"name":"c$it"}""" }
        sheet("""{"columns":[$cols],"rows":[[$row]]}""").shouldBeInstanceOf<Checked.Ok>()
    }
    test("a typed number in a total row or a computed column is refused for the model, asking for a formula") {
        fun sheet(s: String) = Kinds.check(Kind.SHEET, j(s), isDiagram = none, byModel = true)
        // A person typing a total in the browser is not refused.
        Kinds.check(Kind.SHEET, j("""{"columns":[{"name":"Item"},{"name":"Amount"}],"rows":[["Total","1400"]]}"""), isDiagram = none)
            .shouldBeInstanceOf<Checked.Ok>()
        val budget = sheet("""{"columns":[{"name":"Item"},{"name":"Amount","type":"number"}],
            "rows":[["Rent","1200"],["Fun","200"],["Total","1400"]]}""")
        invalid(budget, "B4: \"1400\" is worked out from other cells, so write it as a formula")
        val profit = sheet("""{"columns":[{"name":"Quarter"},{"name":"Revenue"},{"name":"Costs"},{"name":"Profit"}],
            "rows":[["Q1","50000","40000","10000"]]}""")
        invalid(profit, "D2: \"10000\" is worked out from other cells")
        for (label in listOf("Grand total", "AVERAGE", "Weekly Total", "Sum")) {
            val row = sheet("""{"columns":[{"name":"Day"},{"name":"km"}],"rows":[["Mon","5"],["$label","5"]]}""")
            invalid(row, "B3: ")
        }
    }
    test("formulas, given numbers and text in total rows and computed columns are fine") {
        fun sheet(s: String) = Kinds.check(Kind.SHEET, j(s), isDiagram = none, byModel = true)
        sheet("""{"columns":[{"name":"Item"},{"name":"Amount"},{"name":"Line total"}],
            "rows":[["Eggs","6","=B2*0.3"],["Total","=SUM(B2)","=SUM(C2)"],["Total cost","","n/a"]]}""")
            .shouldBeInstanceOf<Checked.Ok>()
        sheet("""{"columns":[{"name":"Team"},{"name":"Score"}],"rows":[["Totals United","3"],["Sumo club","1"]]}""")
            .shouldBeInstanceOf<Checked.Ok>()
    }
    test("a formula pointing past the sheet's columns or rows is refused for the model, naming what exists") {
        fun sheet(s: String) = Kinds.check(Kind.SHEET, j(s), isDiagram = none, byModel = true)
        val cols = """{"name":"Year"},{"name":"Rent"},{"name":"Buy"},{"name":"Diff"}"""
        invalid(sheet("""{"columns":[$cols],"rows":[["1","5","7","=E2-D2"]]}"""), "D2: =E2-D2 points at E2, but the sheet has columns A to D and rows 2 to 2")
        invalid(sheet("""{"columns":[$cols],"rows":[["1","5","7","=SUM(B2:B9)"]]}"""), "D2: =SUM(B2:B9) points at B9")
        sheet("""{"columns":[$cols],"rows":[["1","5","7","=C2-B2"],["2","6","8","=SUM(B2:C3)"]]}""").shouldBeInstanceOf<Checked.Ok>()
        // A person in the browser is not refused: the cell shows its value as usual.
        Kinds.check(Kind.SHEET, j("""{"columns":[$cols],"rows":[["1","5","7","=E2-D2"]]}"""), isDiagram = none)
            .shouldBeInstanceOf<Checked.Ok>()
    }
    test("a row that repeats the column names is refused for the model") {
        fun sheet(s: String) = Kinds.check(Kind.SHEET, j(s), isDiagram = none, byModel = true)
        val cols = """{"name":"Day"},{"name":"Temperature (°C)"}"""
        invalid(sheet("""{"columns":[$cols],"rows":[["day"," Temperature (°C) "],["Mon","3"]]}"""),
            "row 2 repeats the column names; row 1 is already the names, so start rows with the values")
        sheet("""{"columns":[$cols],"rows":[["Mon","3"],["Day",""]]}""").shouldBeInstanceOf<Checked.Ok>()
        Kinds.check(Kind.SHEET, j("""{"columns":[$cols],"rows":[["Day","Temperature (°C)"]]}"""), isDiagram = none)
            .shouldBeInstanceOf<Checked.Ok>()
    }
    test("a cycle is valid: it shows as #CYCLE, not as a refusal") {
        sheet("""{"columns":[{"name":"A"},{"name":"B"}],"rows":[["=B2","=A2"]]}""").shouldBeInstanceOf<Checked.Ok>()
    }
    test("at most 50 columns and 2,000 rows") {
        val cols = (1..51).joinToString(",") { """{"name":"c$it"}""" }
        invalid(sheet("""{"columns":[$cols],"rows":[]}"""), "1 to 50 columns")
        val rows = (1..2001).joinToString(",") { "[\"1\"]" }
        invalid(sheet("""{"columns":[{"name":"A"}],"rows":[$rows]}"""), "at most 2000 rows")
    }
    test("at most 100 KB of source") {
        val rows = (1..1500).joinToString(",") { "[\"${"x".repeat(80)}\"]" }
        invalid(sheet("""{"columns":[{"name":"A"}],"rows":[$rows]}"""), "100 KB")
    }

    // Page
    test("a page is ok and its canonical is the html") {
        Kinds.check(Kind.PAGE, JsonPrimitive("<h1>x</h1>"), isDiagram = none) shouldBe Checked.Ok("<h1>x</h1>")
    }
    test("an empty page is invalid") { invalid(Kinds.check(Kind.PAGE, JsonPrimitive(""), isDiagram = none), "empty") }
    test("a page over 512 KiB is invalid") { invalid(Kinds.check(Kind.PAGE, JsonPrimitive("x".repeat(512 * 1024 + 1)), isDiagram = none), "512 KiB") }
})
