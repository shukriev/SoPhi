package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.AgentLoop
import dev.sophi.core.reports.ReportRun
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.reports.TurnEvidence
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.FileReadTool
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.ToolRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldStartWith
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

private fun call(id: String, name: String, args: String) = SessionEntry(
    "a$id", null, EntryRole.ASSISTANT, "", 0L,
    mapOf("toolCalls" to """[{"id":"$id","name":"$name","argumentsJson":${JsonPrimitive(args)}}]"""),
)

private fun result(id: String, name: String, text: String) =
    SessionEntry("r$id", null, EntryRole.TOOL_RESULT, text, 0L, mapOf("toolCallId" to id, "toolName" to name))

class SaveReportToolTest : FunSpec({
    val home = Path.of("/home/tester")
    lateinit var dir: Path
    lateinit var store: ReportStore
    lateinit var tool: SaveReportTool

    beforeEach {
        dir = tempdir().toPath()
        store = ReportStore(dir)
        tool = SaveReportTool(store, { "qwen3-8b" }, home)
    }

    fun args(title: String = "Retry policy", body: String = "Retries are capped [1].", sources: String = """[{"n":1,"ref":"docs/a.md"}]""") =
        """{"title":${JsonPrimitive(title)},"body":${JsonPrimitive(body)},"sources":$sources}"""

    val readA = listOf(call("c1", "read_file", """{"path":"docs/a.md"}"""), result("c1", "read_file", "max 5 retries"))
    val readAB = readA + listOf(call("c2", "read_file", """{"path":"docs/b.md"}"""), result("c2", "read_file", "backoff"))

    fun exec(ctx: kotlin.coroutines.CoroutineContext, json: String): String = runBlocking { withContext(ctx) { tool.execute(json) } }

    test("is SAFE and named save_report") {
        tool.name shouldBe "save_report"
        tool.riskLevel("{}") shouldBe RiskLevel.SAFE
    }

    test("refuses with every problem listed and writes nothing") {
        val out = exec(TurnEvidence { emptyList() }, args(body = "a [1] [3]", sources = """[{"n":1,"ref":"https://x.io"}]"""))
        out shouldBe "Error: not saved. Fix and call save_report again:\n- [3] has no source\n" +
            "- https://x.io was never fetched in this session: fetch it with fetch_url, or remove it"
        store.list() shouldBe emptyList()
    }

    test("no TurnEvidence: anything with sources is refused") {
        val out = runBlocking { tool.execute(args()) }
        out shouldBe "Error: not saved. Fix and call save_report again:\n" +
            "- docs/a.md was never read in this session: read it with read_file, or remove it"
        store.list() shouldBe emptyList()
    }

    test("success line names the id, source count and path with home as ~; kind research, session from SessionIdContext") {
        val homeTool = SaveReportTool(store, { "qwen3-8b" }, dir.parent)
        val out = runBlocking { withContext(SessionIdContext("s1") + TurnEvidence { readA }) { homeTool.execute(args()) } }
        out shouldMatch Regex("""Saved report \d{4}-\d\d-\d\d-retry-policy \(1 source\): ~/${Regex.escape(dir.fileName.toString())}/\d{4}-\d\d-\d\d-retry-policy\.md""")
        store.list().single().let {
            it.kind shouldBe "research"; it.sessionId shouldBe "s1"; it.verified shouldBe true
            it.model shouldBe "qwen3-8b"; it.taskId shouldBe null
        }
    }

    test("two sources are counted in the plural") {
        val out = exec(TurnEvidence { readAB }, args(body = "x [1] y [2]", sources = """[{"n":1,"ref":"docs/a.md"},{"n":2,"ref":"docs/b.md"}]"""))
        out shouldMatch Regex("""Saved report \S+ \(2 sources\): .+\.md""")
    }

    test("with ReportRun in context: kind schedule and task set") {
        exec(TurnEvidence { readA } + ReportRun("task_1"), args()) shouldStartWith "Saved report "
        store.list().single().let { it.kind shouldBe "schedule"; it.taskId shouldBe "task_1" }
    }

    test("a memory: source saves, but the report is not verified") {
        val out = exec(TurnEvidence { emptyList() }, args(sources = """[{"n":1,"ref":"memory:retries are capped"}]"""))
        out shouldStartWith "Saved report "
        store.list().single().verified shouldBe false
    }

    test("a report with no sources saves, but is not verified") {
        exec(TurnEvidence { emptyList() }, args(body = "Plan: standup at 9, then review.", sources = "[]")) shouldStartWith "Saved report "
        store.list().single().verified shouldBe false
    }

    test("the model is read when the report is saved, so a /model switch shows in the next report") {
        var current = "qwen3-8b"
        val t = SaveReportTool(store, { current }, home)
        runBlocking { withContext(TurnEvidence { readA }) { t.execute(args(title = "First")) } } shouldStartWith "Saved report "
        current = "gemma-4"
        runBlocking { withContext(TurnEvidence { readA }) { t.execute(args(title = "Second")) } } shouldStartWith "Saved report "
        store.list().associate { it.title to it.model } shouldBe mapOf("First" to "qwen3-8b", "Second" to "gemma-4")
    }

    test("sources as a JSON-encoded string are accepted") {
        val encoded = JsonPrimitive("""[{"n":1,"ref":"docs/a.md"}]""").toString()
        exec(TurnEvidence { readA }, args(sources = encoded)) shouldStartWith "Saved report "
        store.list().single().sources.map { it.n to it.ref } shouldBe listOf(1 to "docs/a.md")
    }

    test("sources as bare strings are numbered 1, 2, and a read one saves verified") {
        val out = exec(TurnEvidence { readAB }, args(body = "x [1] y [2]", sources = """["docs/a.md","docs/b.md"]"""))
        out shouldStartWith "Saved report "
        store.list().single().let { r ->
            r.sources.map { it.n to it.ref } shouldBe listOf(1 to "docs/a.md", 2 to "docs/b.md")
            r.verified shouldBe true
        }
    }

    test("a bare string source that was never read is refused") {
        exec(TurnEvidence { emptyList() }, args(sources = """["https://a"]""")) shouldBe
            "Error: not saved. Fix and call save_report again:\n- https://a was never fetched in this session: fetch it with fetch_url, or remove it"
    }

    test("a blank ref is refused with what to put there") {
        exec(TurnEvidence { emptyList() }, args(sources = """[{"n":1,"ref":" "}]""")) shouldBe
            "Error: not saved. Fix and call save_report again:\n- source 1 has no ref: give a URL, a file path, session:<id> or memory:<text>"
    }

    test("blank title is refused with what to do") {
        exec(TurnEvidence { readA }, args(title = "  ")) shouldBe "Error: title is empty: give the report a short title"
        store.list() shouldBe emptyList()
    }

    test("blank body, or a body that is only a Sources section, is refused with what to do") {
        val msg = "Error: body is empty: write the answer in markdown, citing sources as [1], [2]"
        exec(TurnEvidence { readA }, args(body = "")) shouldBe msg
        exec(TurnEvidence { readA }, args(body = "## Sources\n1. docs/a.md")) shouldBe msg
        store.list() shouldBe emptyList()
    }

    val notSaved = "Error: not saved. Fix and call save_report again:\n"
    fun badSource(pos: Int) = """Error: source $pos needs "n" (a whole number) and "ref" (a URL, a file path, session:<id> or memory:<text>)"""

    test("null title or body counts as empty") {
        exec(TurnEvidence { readA }, """{"title":null,"body":"b [1]","sources":[]}""") shouldBe "Error: title is empty: give the report a short title"
        exec(TurnEvidence { readA }, """{"title":"t","body":null,"sources":[]}""") shouldBe "Error: body is empty: write the answer in markdown, citing sources as [1], [2]"
    }

    test("a source with a missing n, a string n, a missing ref, or a bare number names its position") {
        exec(TurnEvidence { readA }, args(sources = """[{"n":1,"ref":"docs/a.md"},{"ref":"docs/b.md"}]""")) shouldBe badSource(2)
        exec(TurnEvidence { readA }, args(sources = """[{"n":"one","ref":"docs/a.md"}]""")) shouldBe badSource(1)
        exec(TurnEvidence { readA }, args(sources = """[{"n":1}]""")) shouldBe badSource(1)
        exec(TurnEvidence { readA }, args(sources = """[1,2]""")) shouldBe badSource(1)
        store.list() shouldBe emptyList()
    }

    test("n as a string of digits or an integral number is accepted") {
        exec(TurnEvidence { readA }, args(sources = """[{"n":"1","ref":"docs/a.md"}]""")) shouldStartWith "Saved report "
        exec(TurnEvidence { readAB }, args(body = "x [1] y [2]", sources = """[{"n":1.0,"ref":"docs/a.md"},{"n":" 2 ","ref":"docs/b.md"}]""")) shouldStartWith "Saved report "
        store.list().flatMap { r -> r.sources.map { it.n } }.sorted() shouldBe listOf(1, 1, 2)
    }

    test("n that is not a positive whole number names its position") {
        for (n in listOf("\"one\"", "1.5", "-1", "0", "\"0\"", "\"-1\"", "\"\u0661\"", "true")) {
            exec(TurnEvidence { readA }, args(sources = """[{"n":$n,"ref":"docs/a.md"}]""")) shouldBe badSource(1)
        }
        store.list() shouldBe emptyList()
    }

    test("a bare string numbered by position that collides with an explicit n is refused") {
        exec(TurnEvidence { readAB }, args(body = "x [2]", sources = """[{"n":2,"ref":"docs/a.md"},"docs/b.md"]""")) shouldBe
            notSaved + "- source number 2 is used twice: give each source its own number"
        store.list() shouldBe emptyList()
    }

    test("unparseable arguments get the shape to send") {
        val msg = """Error: arguments must be {"title": "...", "body": "...", "sources": [{"n": 1, "ref": "https://..."}]}"""
        runBlocking { tool.execute("not json") } shouldBe msg
        runBlocking { tool.execute("""{"title":"t","body":"b"}""") } shouldBe msg
        runBlocking { tool.execute("""{"title":"t","body":"b","sources":"nope"}""") } shouldBe msg
    }

    test("plan-first: a fetch held as a plan step can't be cited (AgentLoop end to end)") {
        val fetch = object : dev.sophi.core.tools.Tool {
            override val name = "fetch_url"
            override val description = "fetch"
            override val parametersJson = """{"type":"object","properties":{"url":{"type":"string"}}}"""
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "HTTP 200 https://x.io\n\nreal page"
        }
        val provider = mockk<LLMProvider>()
        val sm = mockk<SessionManager>()
        every { sm.save(any()) } just Runs
        fun use(id: String, name: String, a: String) = LLMResponse.ToolUse(listOf(ToolCall(id, name, a)), TokenUsage(1, 0))
        val rounds = listOf(
            use("1", "fetch_url", """{"url":"https://x.io"}"""),
            use("2", "save_report", args(body = "X is fine [1].", sources = """[{"n":1,"ref":"https://x.io"}]""")),
            LLMResponse.Text("done", TokenUsage(1, 1)),
        )
        var n = 0
        every { provider.stream(any()) } answers { rounds[n++.coerceAtMost(rounds.size - 1)].toStreamFlow() }
        val loop = AgentLoop(provider, ToolRegistry().register(fetch).register(tool), sm, contextWindowTokens = 100_000)
        val recorder = dev.sophi.core.dryrun.PlanRecorder(dev.sophi.core.dryrun.PlanFirst.EVERY)
        val session = withContext(recorder) { loop.turn(AgentSession("s"), "go", AgentConfig(model = "m", systemPrompt = "s")) {} }
        recorder.steps.single().tool shouldBe "fetch_url"
        store.list() shouldBe emptyList()
        session.entries.last { it.role == EntryRole.TOOL_RESULT }.content shouldBe
            "Error: not saved. Fix and call save_report again:\n- https://x.io was never fetched in this session: fetch it with fetch_url, or remove it"
    }

    test("read_file then save_report in one turn saves a verified report (AgentLoop end to end)") {
        val root = tempdir().toPath()
        Files.createDirectories(root.resolve("docs"))
        Files.writeString(root.resolve("docs/a.md"), "max 5 retries")
        Files.writeString(root.resolve("docs/b.md"), "exponential backoff")
        val provider = mockk<LLMProvider>()
        val sm = mockk<SessionManager>()
        every { sm.save(any()) } just Runs
        fun use(id: String, name: String, a: String) = LLMResponse.ToolUse(listOf(ToolCall(id, name, a)), TokenUsage(1, 0))
        val rounds = listOf(
            use("1", "read_file", """{"path":"docs/a.md"}"""),
            use("2", "read_file", """{"path":"docs/b.md"}"""),
            use("3", "save_report", args(body = "Capped at 5 [1], with backoff [2].", sources = """[{"n":1,"ref":"docs/a.md"},{"n":2,"ref":"docs/b.md"}]""")),
            LLMResponse.Text("done", TokenUsage(1, 1)),
        )
        var n = 0
        every { provider.stream(any()) } answers { rounds[n++.coerceAtMost(rounds.size - 1)].toStreamFlow() }
        val loop = AgentLoop(provider, ToolRegistry().register(FileReadTool(root)).register(tool), sm, contextWindowTokens = 100_000)
        val session = loop.turn(AgentSession("s"), "go", AgentConfig(model = "m", systemPrompt = "s")) {}
        store.list().single().verified shouldBe true
        // no SessionIdContext here (as over RPC or an SDK host): the session id comes from the turn
        store.list().single().sessionId shouldBe "s"
        session.entries.last { it.role == EntryRole.TOOL_RESULT }.content shouldStartWith "Saved report "
    }
})
