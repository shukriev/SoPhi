package dev.sophi.core.tools

import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val FOUND_LINE = Regex("""^- (\S+):""", RegexOption.MULTILINE)
private val FOUND_HEADER = Regex("""^Found \d+ tools?: (.+?)\. (?:It is|They are) now callable:""")
private val lenient = Json { ignoreUnknownKeys = true }

/**
 * The deferred tools this chat has already loaded, first-seen order: a user message's keywords
 * ([ToolRegistry.loadedBy]), the tools a tool_search result listed, and deferred tools that were called.
 * Rebuilt from history each turn, so a loaded tool stays for the chat without any stored state.
 */
fun loadedInHistory(entries: List<SessionEntry>, registry: ToolRegistry): List<String> {
    val names = LinkedHashSet<String>()
    // One round's results: the loop adds directly called tools at dispatch, before any search in that round finds more.
    val found = mutableListOf<String>()
    for (e in entries) {
        if (e.role != EntryRole.TOOL_RESULT) { names += found; found.clear() }
        when (e.role) {
            EntryRole.USER -> names += registry.loadedBy(e.content)
            EntryRole.TOOL_RESULT -> {
                val tool = e.metadata["toolName"] ?: continue
                if (tool == TOOL_SEARCH_NAME) foundNames(e.content).filterTo(found, registry::isDeferred)
                else if (registry.isDeferred(tool)) names += tool
            }
            else -> {}
        }
    }
    return (names + found).toList()
}

/** Names from the header line; older results (no names there) fall back to their `- name:` lines. */
private fun foundNames(content: String): List<String> =
    FOUND_HEADER.find(content)?.groupValues?.get(1)?.split(", ")
        ?: FOUND_LINE.findAll(content).map { it.groupValues[1] }.toList()

/**
 * `"\nParameters: <schema>"` when [argumentsJson] isn't a JSON object or lacks a field [tool]'s schema
 * requires, so a model that called a deferred tool from memory sees how to call it; null otherwise.
 */
internal fun parametersHelp(tool: Tool, argumentsJson: String): String? {
    val schema = runCatching { lenient.parseToJsonElement(tool.parametersJson).jsonObject }.getOrNull() ?: return null
    val args = runCatching { lenient.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject }.getOrNull()
    val required = runCatching { schema["required"]?.jsonArray?.map { it.jsonPrimitive.content } }.getOrNull().orEmpty()
    return if (args == null || required.any { it !in args }) "\nParameters: $schema" else null
}
