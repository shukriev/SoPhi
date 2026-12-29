package dev.sophi.core.agent

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolGroup
import dev.sophi.core.tools.ToolRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk

class AgentLoopStickyToolsTest : FunSpec({
    val config = AgentConfig(model = "test-model", systemPrompt = "You are helpful.")
    val artifacts = listOf("artifact_create", "artifact_read", "artifact_update")
    val createSchema = """{"type": "object", "properties": {"title": {"type": "string"}}, "required": ["title"]}"""

    fun tool(n: String, schema: String = "{}", run: suspend (String) -> String = { "ok" }) = object : Tool {
        override val name = n
        override val description = "d $n"
        override val parametersJson = schema
        override suspend fun execute(argumentsJson: String) = run(argumentsJson)
    }

    fun provider(captured: MutableList<CompletionRequest>, rounds: List<LLMResponse>) = mockk<LLMProvider>().also { p ->
        every { p.stream(any()) } answers {
            captured.add(firstArg())
            rounds[(captured.size - 1).coerceAtMost(rounds.size - 1)].toStreamFlow()
        }
    }
    val sm = mockk<SessionManager>().also { every { it.save(any()) } just Runs }
    fun use(id: String, name: String, args: String) = LLMResponse.ToolUse(listOf(ToolCall(id, name, args)), TokenUsage(1, 0))
    fun text(t: String) = LLMResponse.Text(t, TokenUsage(1, 1))

    fun registry(extra: List<Tool> = emptyList()) = ToolRegistry().also { r ->
        r.register(tool("read_file"))
        r.register(tool("artifact_create", createSchema) { if ("title" in it) "made" else "Error: title is required" })
        r.register(tool("artifact_read"))
        r.register(tool("artifact_update"))
        extra.forEach { r.register(it) }
        r.holdBack(listOf(ToolGroup("Artifacts", "charts and tables", artifacts, listOf("chart"))))
        r.registerToolSearchIfDeferred()
    }

    test("tools loaded by tool_search stay for the next turn, in load order, and a nested loop inherits them") {
        val nestedCaptured = mutableListOf<CompletionRequest>()
        val spawn = tool("spawn") {
            AgentLoop(provider(nestedCaptured, listOf(text("sub done"))), registry(), sm, contextWindowTokens = 100_000)
                .turn(AgentSession(id = "sub"), "do it", config).tip!!.content
        }
        val captured = mutableListOf<CompletionRequest>()
        val loop = AgentLoop(
            provider(captured, listOf(use("c1", "tool_search", """{"query":"chart"}"""), text("Want one?"), use("c2", "spawn", "{}"), text("done"))),
            registry(listOf(spawn)), sm, contextWindowTokens = 100_000,
        )

        val session = loop.turn(AgentSession(id = "s"), "show my sales", config)
        captured[0].tools.map { it.name }.any { it in artifacts } shouldBe false
        val loaded = captured[1].tools.map { it.name }.takeLast(3)
        loaded.toSet() shouldBe artifacts.toSet()

        loop.turn(session, "yes", config)
        captured[2].tools.map { it.name }.takeLast(3) shouldBe loaded
        nestedCaptured[0].tools.map { it.name }.takeLast(3) shouldBe loaded
    }

    test("a deferred tool called directly stays in the same place as live, also when the same round searches") {
        val r = registry(listOf(tool("srv__weather").let { t -> object : Tool by t { override val deferred = true } }))
        val captured = mutableListOf<CompletionRequest>()
        val loop = AgentLoop(
            provider(captured, listOf(
                LLMResponse.ToolUse(listOf(ToolCall("c1", "tool_search", """{"query":"chart"}"""), ToolCall("c2", "srv__weather", "{}")), TokenUsage(1, 0)),
                text("done"), text("ok"),
            )),
            r, sm, contextWindowTokens = 100_000,
        )
        val session = loop.turn(AgentSession(id = "s"), "hi", config)
        loop.turn(session, "yes", config)
        captured[2].tools.map { it.name } shouldBe captured[1].tools.map { it.name }
        captured[1].tools.map { it.name }.takeLast(4).first() shouldBe "srv__weather"
    }

    test("a direct call, then a search in a later round: next turn's tool list matches the last round's") {
        val r = registry(listOf(tool("srv__weather").let { t -> object : Tool by t { override val deferred = true } }))
        val captured = mutableListOf<CompletionRequest>()
        val loop = AgentLoop(
            provider(captured, listOf(use("c1", "srv__weather", "{}"), use("c2", "tool_search", """{"query":"chart"}"""), text("done"), text("ok"))),
            r, sm, contextWindowTokens = 100_000,
        )
        val session = loop.turn(AgentSession(id = "s"), "hi", config)
        loop.turn(session, "yes", config)
        captured[3].tools.map { it.name } shouldBe captured[2].tools.map { it.name }
        captured[2].tools.map { it.name }.takeLast(4).first() shouldBe "srv__weather"
    }

    test("preloadTools are in the first round") {
        val captured = mutableListOf<CompletionRequest>()
        val loop = AgentLoop(provider(captured, listOf(text("ok"))), registry(), sm, contextWindowTokens = 100_000, preloadTools = listOf("artifact_read"))
        loop.turn(AgentSession(id = "s"), "hi", config)
        captured[0].tools.map { it.name }.last() shouldBe "artifact_read"
    }

    test("a deferred tool called with bad arguments gets its parameters back") {
        val captured = mutableListOf<CompletionRequest>()
        val loop = AgentLoop(
            provider(captured, listOf(use("c1", "artifact_create", "{}"), use("c2", "artifact_create", "[1]"), use("c3", "read_file", "[1]"), text("ok"))),
            registry(), sm, contextWindowTokens = 100_000,
        )
        loop.turn(AgentSession(id = "s"), "hi", config)
        val compact = """{"type":"object","properties":{"title":{"type":"string"}},"required":["title"]}"""
        captured[1].messages.last().content shouldEndWith "Error: title is required\nParameters: $compact"
        captured[2].messages.last().content shouldEndWith "\nParameters: $compact"
        captured[3].messages.last().content.contains("Parameters:") shouldBe false
        captured[1].tools.map { it.name } shouldContain "tool_search"
    }
})
