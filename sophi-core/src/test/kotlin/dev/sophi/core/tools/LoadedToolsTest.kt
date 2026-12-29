package dev.sophi.core.tools

import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class LoadedToolsTest : FunSpec({

    fun tool(n: String, isDeferred: Boolean = false) = object : Tool {
        override val name = n
        override val description = "d $n"
        override val parametersJson = "{}"
        override val deferred = isDeferred
        override suspend fun execute(argumentsJson: String) = "ok"
    }

    test("history loads tools from keywords, tool_search results and deferred calls, first-seen and distinct") {
        val r = ToolRegistry()
        listOf(tool("read_file"), tool("artifact_create"), tool("artifact_update", isDeferred = true)).forEach { r.register(it) }
        r.holdBack(listOf(ToolGroup("Artifacts", "charts", listOf("artifact_create"), listOf("chart"))))
        fun e(role: EntryRole, content: String, toolName: String? = null) =
            SessionEntry(id = content, role = role, content = content, timestamp = 0, metadata = toolName?.let { mapOf("toolName" to it) }.orEmpty())

        val history = listOf(
            e(EntryRole.USER, "make a chart"),
            e(EntryRole.TOOL_RESULT, "Found 2 tools. They are now callable:\n- artifact_update: d\n- read_file: d", "tool_search"),
            e(EntryRole.TOOL_RESULT, "done", "artifact_create"),
            e(EntryRole.TOOL_RESULT, "text", "read_file"),
            e(EntryRole.USER, "now a table"),
        )

        loadedInHistory(history, r) shouldBe listOf("artifact_create", "artifact_update")
    }

    test("in one round, a directly called tool comes before what a search in that round found, as at dispatch") {
        val r = ToolRegistry()
        listOf(tool("x", isDeferred = true), tool("y", isDeferred = true)).forEach { r.register(it) }
        fun e(content: String, toolName: String) =
            SessionEntry(id = content, role = EntryRole.TOOL_RESULT, content = content, timestamp = 0, metadata = mapOf("toolName" to toolName))
        loadedInHistory(listOf(e("Found 1 tool. It is now callable:\n- y: d", "tool_search"), e("ok", "x")), r) shouldBe listOf("x", "y")
    }
})
