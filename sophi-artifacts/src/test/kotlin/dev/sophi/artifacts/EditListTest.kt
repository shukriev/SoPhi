package dev.sophi.artifacts

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe

class EditListTest : FunSpec({
    val arch = """{"type":"architecture","nodes":[{"id":"web","label":"Web"},{"id":"auth","label":"Auth"},{"id":"db","label":"DB"},
        {"id":"q","label":"Queue","group":"back"}],
        "edges":[{"from":"web","to":"auth"},{"from":"web","to":"db"}],"groups":[{"id":"back","label":"Backend"},{"id":"old","label":"Old"}]}"""
    // The spec's example: Auth moved into Backend, Web → DB deleted, plus one of everything else.
    val edited = """{"type":"mindmap","nodes":[{"id":"web","label":"Website"},{"id":"auth","label":"Auth","group":"back"},{"id":"db","label":"DB"},
        {"id":"q","label":"Queue"},{"id":"cache","label":"Cache"}],
        "edges":[{"from":"web","to":"auth"},{"from":"auth","to":"cache"}],"groups":[{"id":"back","label":"Backend"},{"id":"new","label":"Ops"}]}"""

    val diagram = EditList.describe(Kind.DIAGRAM, arch, edited)

    test("diagram wording") {
        diagram shouldContain "changed the diagram type to mindmap"
        diagram shouldContain "added box \"Cache\""
        diagram shouldContain "renamed \"Web\" to \"Website\""
        diagram shouldContain "moved \"Auth\" into \"Backend\""
        diagram shouldContain "moved \"Queue\" out of \"Backend\""
        diagram shouldContain "connected \"Auth\" → \"Cache\""
        diagram shouldContain "removed the arrow \"Website\" → \"DB\""
        diagram shouldContain "added group \"Ops\""
        diagram shouldContain "removed group \"Old\""
        diagram.size shouldBe 9
    }

    test("a removed box") {
        EditList.describe(Kind.DIAGRAM, arch, arch.replace("""{"id":"db","label":"DB"},""", "").replace(""",{"from":"web","to":"db"}""", "")) shouldBe
            listOf("removed box \"DB\"")
    }

    val deck = """{"theme":"light","slides":[{"id":"a","layout":"title","title":"Intro"},
        {"id":"b","layout":"bullets","title":"Plan","bullets":["x"],"notes":"n"},{"id":"c","layout":"bullets","title":"Costs","bullets":["y"]},
        {"id":"d","layout":"title","title":"Bye"}]}"""

    test("deck wording") {
        val after = """{"theme":"dark","slides":[{"id":"b","layout":"bullets","title":"Plan","bullets":["x","z"],"notes":"m"},
            {"id":"c","layout":"bullets","title":"Money","bullets":["y"]},{"id":"a","layout":"title","title":"Intro"},
            {"id":"e","layout":"title","title":"New"}]}"""
        EditList.describe(Kind.DECK, deck, after) shouldBe listOf(
            "changed the theme to dark",
            "removed slide \"Bye\"",
            "added slide 4 \"New\"",
            "moved slide \"Intro\" from 1 to 3",
            "changed the bullets on slide 1 \"Plan\"",
            "changed the notes on slide 1",
            "changed the title of slide 2 to \"Money\"",
        )
    }

    test("past 30 lines the rest are counted") {
        val nodes = (1..40).joinToString(",") { """{"id":"n$it","label":"N$it"}""" }
        val renamed = (1..40).joinToString(",") { """{"id":"n$it","label":"M$it"}""" }
        val lines = EditList.describe(Kind.DIAGRAM, """{"type":"mindmap","nodes":[$nodes]}""", """{"type":"mindmap","nodes":[$renamed]}""")
        lines.size shouldBe 31
        lines.last() shouldBe "…and 10 more changes"
    }

    test("pages and unreadable sources say they changed") {
        EditList.describe(Kind.PAGE, "<p>a</p>", "<p>b</p>") shouldBe listOf("changed the page")
        EditList.describe(Kind.DIAGRAM, "{", "{}") shouldBe listOf("changed the diagram")
    }
})
