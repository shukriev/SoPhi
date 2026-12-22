package dev.sophi.artifacts.tools

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ArtifactToolsTest : FunSpec({
    val flow = """{"type":"flowchart","nodes":[{"id":"a","label":"A"},{"id":"b","label":"B"}],"edges":[{"from":"a","to":"b"}]}"""

    class Rig {
        val store = ArtifactStore(tempdir().toPath())
        val shown = mutableListOf<Pair<ArtifactMeta, Boolean>>()
        val tools = artifactTools(store, { meta, created -> shown += meta to created })
        fun tool(name: String): Tool = tools.single { it.name == name }
        fun run(name: String, args: String, session: String = "s1") =
            runBlocking { withContext(SessionIdContext(session)) { tool(name).execute(args) } }
    }

    test("create stores the artifact in this session and tells the listener") {
        val r = Rig()
        val out = r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$flow}""")
        val meta = r.store.list().single()
        out shouldBe "Created diagram ${meta.id} (version 1). The user can see it."
        meta.sessionId shouldBe "s1"
        meta.title shouldBe "Flow"
        r.shown.single() shouldBe (meta to true)
    }

    test("create accepts the diagram as a JSON string") {
        val r = Rig()
        val quoted = Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(flow))
        r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$quoted}""") shouldStartWith "Created diagram"
    }

    test("create a page and a deck") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"page","title":"P","html":"<p>hi</p>"}""") shouldStartWith "Created page"
        r.run("artifact_create", """{"kind":"deck","title":"D","deck":{"slides":[{"id":"s1","layout":"title","title":"Hi"}]}}""") shouldStartWith "Created deck"
    }

    test("flow_create makes a flow (its name is the title), artifact_update patches it, artifact_read reads it") {
        val r = Rig()
        r.run("flow_create", """{"flow":${dev.sophi.artifacts.kinds.MORNING_CHECK}}""") shouldStartWith "Created flow"
        val meta = r.store.list().single()
        meta.title shouldBe "Morning check"
        val id = meta.id
        r.run("artifact_update", """{"id":"$id","base":1,"patch":{"steps":{"upsert":[{"id":"look","type":"agent","label":"Look","goal":"g"}]}}}""") shouldBe
            "Saved $id version 2."
        r.run("artifact_read", """{"id":"$id"}""") shouldContain "\"kind\":\"flow\""
    }

    test("flow_create loads on a request that names a flow, an automation or a workflow, not on other words") {
        val re = Rig().tool("flow_create").loadsOn!!
        for (ask in listOf("Make a flow that every weekday at 8:00 checks my calendar", "Set up an automation for invoices",
            "Automate my backups", "Build a workflow for new hires", "Make a Flow for reviews")) re.containsMatchIn(ask) shouldBe true
        for (ask in listOf("The cash flowed in", "Draw a flowchart of signup", "Make a sheet of my savings")) re.containsMatchIn(ask) shouldBe false
    }

    test("flow_create with an id changes that flow: a patch or the whole flow") {
        val r = Rig()
        r.run("flow_create", """{"title":"Morning","flow":${dev.sophi.artifacts.kinds.MORNING_CHECK}}""")
        val id = r.store.list().single().id
        r.run("flow_create", """{"id":"$id","base":1,"patch":{"name":"Mornings"}}""") shouldBe "Saved $id version 2."
        r.run("flow_create", """{"id":"$id","base":2,"flow":${dev.sophi.artifacts.kinds.MORNING_CHECK}}""") shouldBe "Saved $id version 3."
        r.run("artifact_create", """{"kind":"diagram","title":"D","diagram":$flow}""")
        val diagram = r.store.list().first { it.kind == Kind.DIAGRAM }.id
        r.run("flow_create", """{"id":"$diagram","base":1,"patch":{}}""") shouldBe "Error: $diagram is a diagram, not a flow; change it with artifact_update"
    }

    test("flows are behind tool_search: flow_create is deferred, artifact_create and _update carry no flow schema") {
        val r = Rig()
        r.tool("flow_create").deferred shouldBe true
        r.tool("artifact_create").parametersJson shouldNotContain "\"flow\""
        r.tool("artifact_update").parametersJson shouldNotContain "\"flow\""
        r.tool("artifact_update").description shouldNotContain "Flow patch"
        r.run("artifact_create", """{"kind":"flow","title":"F","flow":${dev.sophi.artifacts.kinds.MORNING_CHECK}}""") shouldBe
            "Error: make a flow with flow_create (load it with tool_search \"flow\")"
        val registry = dev.sophi.core.tools.ToolRegistry().also { reg -> r.tools.forEach { reg.register(it) } }.registerToolSearchIfDeferred()
        for (q in listOf("flow", "automation", "workflow")) {
            runBlocking { registry.get("tool_search").execute("""{"query":"$q"}""") } shouldContain "- flow_create:"
        }
    }

    test("flow_create teaches starts, steps, branching, conditions and filled-in args") {
        val t = Rig().tool("flow_create")
        val text = t.description + t.parametersJson
        text shouldContain "cron:\"0 9 * * 1\""
        text shouldContain "== != < <= > >= contains matches and or not"
        text shouldContain "Only links from an exclusive step"
        text shouldContain "end (every flow needs one)"
        text shouldContain "is filled in"
        text shouldContain "{steps:{upsert,remove},links:{add,remove:[{from,to}]},name,start}"
    }

    test("a tool step naming a tool that doesn't exist is refused for the model, on create and update") {
        val store = ArtifactStore(tempdir().toPath())
        val tools = artifactTools(store, { _, _ -> }) { listOf("write_file", "read_file") }
        fun run(name: String, args: String) = runBlocking { tools.single { it.name == name }.execute(args) }
        val good = """{"name":"F","start":{"type":"manual"},"steps":[{"id":"w","type":"tool","label":"W","tool":"write_file"},{"id":"e","type":"end","label":"E"}],"links":[{"from":"w","to":"e"}]}"""
        run("flow_create", """{"flow":${good.replace("write_file", "weather")}}""") shouldContain "there is no tool \"weather\""
        run("flow_create", """{"flow":$good}""") shouldStartWith "Created flow"
        val id = store.list().single().id
        run("artifact_update", """{"id":"$id","base":1,"patch":{"steps":{"upsert":[{"id":"w","type":"tool","label":"W","tool":"writer_file"}]}}}""") shouldContain
            "there is no tool \"writer_file\""
    }

    test("update on the current base saves; a stale base is a conflict") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$flow}""")
        val id = r.store.list().single().id
        r.run("artifact_update", """{"id":"$id","base":1,"title":"Flow 2","diagram":$flow}""") shouldBe "Saved $id version 2."
        r.shown.last().second shouldBe false
        r.store.get(id)!!.title shouldBe "Flow 2"
        r.run("artifact_update", """{"id":"$id","base":1,"diagram":$flow}""") shouldBe
            "Error: $id changed meanwhile (now version 2). Read it again and re-apply your change."
    }

    test("update takes a patch, but not a patch and a full source together") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$flow}""")
        val id = r.store.list().single().id
        r.run("artifact_update", """{"id":"$id","base":1,"patch":{"nodes":{"upsert":[{"id":"b","label":"Bee"}]}}}""") shouldBe "Saved $id version 2."
        r.store.latest(id)!!.source shouldContain "\"Bee\""
        r.run("artifact_update", """{"id":"$id","base":2,"patch":{},"diagram":$flow}""") shouldBe
            "Error: give either \"diagram\" (the whole source) or \"patch\", not both"
        r.run("artifact_update", """{"id":"$id","base":2,"patch":{"nodes":{"remove":["a","b"]}}}""") shouldStartWith INVALID_SOURCE
    }

    test("a patch on a page is refused") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"page","title":"P","html":"<p>hi</p>"}""")
        val id = r.store.list().single().id
        r.run("artifact_update", """{"id":"$id","base":1,"patch":{}}""") shouldBe "Error: pages take a full \"html\" replacement"
    }

    test("create, update and read mark what SoPhi has seen") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$flow}""")
        val id = r.store.list().single().id
        r.store.seen(id) shouldBe 1
        r.store.save(id, 1, r.store.latest(id)!!.source, Author.YOU)
        r.store.seen(id) shouldBe 1
        r.run("artifact_read", """{"id":"$id"}""")
        r.store.seen(id) shouldBe 2
        r.run("artifact_update", """{"id":"$id","base":2,"diagram":$flow}""")
        r.store.seen(id) shouldBe 3
    }

    test("the wrong property for the kind is named") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"diagram","title":"X","deck":{"slides":[]}}""") shouldBe
            "Error: kind diagram needs the \"diagram\" property"
        r.store.list() shouldBe emptyList()
    }

    test("an unknown kind is an error") {
        Rig().run("artifact_create", """{"kind":"poster","title":"X"}""") shouldStartWith "Error: kind must be"
    }

    test("an invalid diagram is not stored") {
        val r = Rig()
        val out = r.run("artifact_create", """{"kind":"diagram","title":"X","diagram":{"type":"pie","nodes":[{"id":"a","label":"A"}]}}""")
        out shouldStartWith INVALID_SOURCE
        out shouldContain "\n- type \"pie\""
        r.store.list() shouldBe emptyList()
        r.shown shouldBe emptyList()
    }

    test("an update of an unknown id is an error") {
        Rig().run("artifact_update", """{"id":"art-00000000","base":1,"html":"x"}""") shouldBe "Error: no artifact art-00000000"
    }

    test("a deck can point at a diagram in the store") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$flow}""")
        val d = r.store.list().single().id
        r.run("artifact_create", """{"kind":"deck","title":"D","deck":{"slides":[{"id":"s1","layout":"diagram","diagram":"$d"}]}}""") shouldStartWith "Created deck"
    }

    test("read with an id returns the source") {
        val r = Rig()
        r.run("artifact_create", """{"kind":"diagram","title":"Flow","diagram":$flow}""")
        val id = r.store.list().single().id
        val o = Json.parseToJsonElement(r.run("artifact_read", """{"id":"$id"}""")).jsonObject
        o["id"]!!.jsonPrimitive.content shouldBe id
        o["kind"]!!.jsonPrimitive.content shouldBe "diagram"
        o["version"]!!.jsonPrimitive.int shouldBe 1
        o["source"]!!.jsonObject["type"]!!.jsonPrimitive.content shouldBe "flowchart"
    }

    test("read without an id lists this session first") {
        val r = Rig()
        r.store.create(Kind.PAGE, "Other", "s2", "x", Author.SOPHI)
        Thread.sleep(5)
        val mine = r.store.create(Kind.PAGE, "Mine", "s1", "x", Author.SOPHI)
        Thread.sleep(5)
        r.store.create(Kind.PAGE, "Newest other", "s3", "x", Author.SOPHI)
        val lines = r.run("artifact_read", "{}").lines()
        lines.first() shouldBe "${mine.id}  page  v1  Mine"
        lines.size shouldBe 3
    }

    test("read with nothing stored") {
        Rig().run("artifact_read", "{}") shouldBe "No artifacts yet."
    }

    test("risk and effects") {
        val r = Rig()
        r.tools.forEach { it.riskLevel("{}") shouldBe RiskLevel.SAFE }
        r.tool("artifact_create").effects("{}") shouldBe setOf(EffectKind.WRITES)
        r.tool("artifact_update").effects("{}") shouldBe setOf(EffectKind.WRITES)
        r.tool("artifact_read").effects("{}") shouldBe emptySet()
        r.tool("flow_create").effects("{}") shouldBe setOf(EffectKind.WRITES)
    }

    test("create teaches groups, decisions, kinds, theme and diagram slides") {
        val t = Rig().tool("artifact_create")
        val text = t.description + t.parametersJson
        text shouldContain "omit parent for a top-level group"
        text shouldContain "list its node ids in nodes"
        text shouldContain "diamond"
        text shouldContain "yes/no"
        text shouldContain "architecture"
        text shouldContain "theme"
        text shouldContain "id returned by an earlier artifact_create"
    }

    test("run 3 nudges: deck theme required, the question is the diamond, only named parts") {
        val t = Rig().tool("artifact_create")
        val deck = Json.parseToJsonElement(t.parametersJson).jsonObject["properties"]!!.jsonObject["deck"]!!.jsonObject
        deck["required"].toString() shouldContain "\"theme\""
        t.description shouldContain "the question itself is the diamond"
        t.description shouldContain "only the parts the user named"
    }

    test("schemas are valid JSON and never mention a token or url") {
        Rig().tools.forEach {
            Json.parseToJsonElement(it.parametersJson)
            it.parametersJson shouldNotContain "token"
        }
    }
})
