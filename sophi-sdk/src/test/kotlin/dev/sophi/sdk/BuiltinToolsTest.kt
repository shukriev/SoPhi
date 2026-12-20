package dev.sophi.sdk

import dev.sophi.core.audit.AuditEntry
import dev.sophi.core.tools.isToolError
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class BuiltinToolsTest : FunSpec({
    test("buildBuiltinTools registers get_current_datetime") {
        val names = buildBuiltinTools(tempdir().toPath(), braveApiKey = null).map { it.name }
        names shouldContain "get_current_datetime"
    }

    test("buildBuiltinTools registers invoke_claude_code") {
        val names = buildBuiltinTools(tempdir().toPath(), braveApiKey = null).map { it.name }
        names shouldContain "invoke_claude_code"
    }

    test("buildBuiltinTools registers web_inspect, deferred until tool_search loads it") {
        buildBuiltinTools(tempdir().toPath(), braveApiKey = null).single { it.name == "web_inspect" }.deferred shouldBe true
    }

    test("buildBuiltinTools registers sqlite_show, deferred until tool_search loads it") {
        buildBuiltinTools(tempdir().toPath(), braveApiKey = null).single { it.name == "sqlite_show" }.deferred shouldBe true
    }

    test("buildBuiltinTools registers archive_list and archive_extract") {
        val names = buildBuiltinTools(tempdir().toPath(), braveApiKey = null).map { it.name }
        names shouldContain "archive_list"
        names shouldContain "archive_extract"
    }

    test("with background jobs, the terminal tools and lsp are registered, deferred; without, they are absent") {
        val devTools = listOf("terminal_start", "terminal_send", "terminal_read", "lsp")
        dev.sophi.core.tools.BashJobs(tempdir().toPath()).use { jobs ->
            val tools = buildBuiltinTools(tempdir().toPath(), braveApiKey = null, jobs = jobs).filter { it.name in devTools }
            tools.map { it.name }.sorted() shouldBe devTools.sorted()
            tools.all { it.deferred } shouldBe true
            tools.filterIsInstance<AutoCloseable>().forEach { it.close() }
        }
        buildBuiltinTools(tempdir().toPath(), braveApiKey = null).map { it.name }.filter { it in devTools } shouldBe emptyList()
    }

    test("decompose_goal is a session-bound tool, so it is absent from the static builtin set") {
        val names = buildBuiltinTools(tempdir().toPath(), braveApiKey = null).map { it.name }
        names.contains("decompose_goal") shouldBe false
    }
    test("every builtin tool reports LOCAL reach, even bash/fetch_url/web_search whose effects include NETWORK") {
        // Deliberate (see Reach KDoc): plan-first 'outside' mode would otherwise plan every bash call.
        dev.sophi.core.tools.BashJobs(tempdir().toPath()).use { jobs ->
            val tools = buildBuiltinTools(tempdir().toPath(), braveApiKey = "test-key", jobs = jobs)
            tools.map { it.name } shouldContain "web_search"
            tools.filter { it.reach("{}") != dev.sophi.core.tools.Reach.LOCAL }.map { it.name } shouldBe emptyList()
        }
    }

    test("every builtin tool with required arguments reports a call without them as failed") {
        // The loop only knows a call failed if the tool throws or returns an "Error: " result;
        // a tool that words its error any other way is logged as a success.
        val tools = buildBuiltinTools(tempdir().toPath(), braveApiKey = null)
            .filter { "required" in Json.parseToJsonElement(it.parametersJson).jsonObject }
        tools.size shouldBeGreaterThan 5
        val unflagged = tools.filterNot { tool ->
            runCatching { runBlocking { tool.execute("{}") } }.fold({ isToolError(it) }, { true })
        }
        unflagged.map { it.name } shouldBe emptyList()
    }

    test("builtinMcpServer audits each call to the given sink") {
        val entries = mutableListOf<AuditEntry>()
        val server = builtinMcpServer(setOf("get_current_datetime"), root = tempdir().toPath(), audit = { entries += it })
        val connection = mockk<ClientConnection> { every { sessionId } returns "c" }
        runBlocking {
            server.tools.getValue("get_current_datetime").handler.invoke(
                connection, CallToolRequest(CallToolRequestParams("get_current_datetime", JsonObject(emptyMap())))
            )
        }
        entries.single().tool shouldBe "get_current_datetime"
        entries.single().rule shouldBe "safe"
    }

    test("sandboxed, bash can't write outside the workspace; unsandboxed it can").config(enabled = dev.sophi.core.tools.SeatbeltSandbox.available) {
        val root = tempdir().toPath()
        val name = ".sophi-sdk-sandbox-test-${System.nanoTime()}"
        val target = java.nio.file.Path.of(System.getProperty("user.home"), name)
        fun bash(sandboxed: Boolean) = buildBuiltinTools(root, sandboxed = sandboxed).single { it.name == "bash" }
        try {
            runBlocking { bash(sandboxed = true).execute("""{"command":"touch \"${'$'}HOME/$name\""}""") }
            target.toFile().exists() shouldBe false
            runBlocking { bash(sandboxed = false).execute("""{"command":"touch \"${'$'}HOME/$name\""}""") }
            target.toFile().exists() shouldBe true
        } finally { target.toFile().delete() }
    }
})
