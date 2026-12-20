package dev.sophi.artifacts.kinds

import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json

class PatchTest : FunSpec({
    val arch = """{"type":"architecture","direction":"TB","nodes":[
        {"id":"web","label":"Web","group":"front"},{"id":"auth","label":"Auth","group":"back"},{"id":"db","label":"DB"}],
        "edges":[{"from":"web","to":"auth"},{"from":"auth","to":"db"},{"from":"web","to":"db"}],
        "groups":[{"id":"cloud","label":"Cloud"},{"id":"back","label":"Backend","parent":"cloud"},{"id":"front","label":"Front"}]}"""
    val deck = """{"theme":"light","slides":[{"id":"a","layout":"title","title":"A"},{"id":"b","layout":"title","title":"B"}]}"""

    fun diagram(patch: String) = Kinds.diagram(Patches.apply(Kind.DIAGRAM, arch, Json.parseToJsonElement(patch)).getOrThrow())
    fun deck(patch: String) = Kinds.deck(Patches.apply(Kind.DECK, deck, Json.parseToJsonElement(patch)).getOrThrow())

    test("an upsert renames a node and appends a new one") {
        val d = diagram("""{"nodes":{"upsert":[{"id":"auth","label":"Login","group":"back"},{"id":"q","label":"Queue"}]}}""")
        d.nodes.first { it.id == "auth" }.label shouldBe "Login"
        d.nodes.map { it.id } shouldBe listOf("web", "auth", "db", "q")
    }

    test("removing a node drops its edges") {
        val d = diagram("""{"nodes":{"remove":["auth"]}}""")
        d.nodes.map { it.id } shouldBe listOf("web", "db")
        d.edges shouldBe listOf(Edge("web", "db"))
    }

    test("removing a group moves its nodes and groups to its parent") {
        diagram("""{"groups":{"remove":["back"]}}""").nodes.first { it.id == "auth" }.group shouldBe "cloud"
        val d = diagram("""{"groups":{"remove":["cloud"]}}""")
        d.groups.first { it.id == "back" }.parent shouldBe null
        d.nodes.first { it.id == "auth" }.group shouldBe "back"
    }

    test("edges are added and removed by from and to") {
        val d = diagram("""{"edges":{"add":[{"from":"db","to":"web","label":"sync"}],"remove":[{"from":"web","to":"db"}]}}""")
        d.edges shouldBe listOf(Edge("web", "auth"), Edge("auth", "db"), Edge("db", "web", "sync"))
    }

    test("type and direction are set") {
        val d = diagram("""{"type":"flowchart","direction":"LR"}""")
        d.type shouldBe "flowchart"
        d.direction shouldBe "LR"
    }

    test("deck slides upsert, remove and reorder") {
        val k = deck("""{"theme":"dark","slides":{"upsert":[{"id":"c","layout":"title","title":"C"}]},"order":["c","b","a"]}""")
        k.theme shouldBe "dark"
        k.slides.map { it.id } shouldBe listOf("c", "b", "a")
        deck("""{"slides":{"remove":["a"]}}""").slides.map { it.id } shouldBe listOf("b")
    }

    test("a deck order with a missing id is an error") {
        Patches.apply(Kind.DECK, deck, Json.parseToJsonElement("""{"order":["b"]}""")).exceptionOrNull()!!.message shouldBe
            "order must list every slide id once: missing a"
        Patches.apply(Kind.DECK, deck, Json.parseToJsonElement("""{"order":["a","b","b"]}""")).exceptionOrNull()!!.message shouldBe
            "order must list every slide id once: b is listed twice"
    }

    test("a patch on a page gives the exact error") {
        Patches.apply(Kind.PAGE, "<p>x</p>", Json.parseToJsonElement("{}")).exceptionOrNull()!!.message shouldBe
            "pages take a full \"html\" replacement"
    }

    test("a patch that isn't a patch says so") {
        Patches.apply(Kind.DIAGRAM, arch, Json.parseToJsonElement("""{"nodes":[1]}""")).isFailure shouldBe true
    }
})
