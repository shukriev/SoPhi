package dev.sophi.core.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

const val TOOL_SEARCH_NAME = "tool_search"

private const val DEFAULT_MAX_RESULTS = 5
private const val MAX_RESULTS_LIMIT = 20

/**
 * Collects, for one turn, the deferred tools the model has loaded through [ToolSearchTool], so
 * the agent loop can send their schemas on the next request. Installed where a turn is launched
 * and read from the coroutine context, so two turns never share activations. Without it
 * (outside a turn) a search still answers; it just activates nothing.
 */
class ActivatedTools : AbstractCoroutineContextElement(ActivatedTools) {
    // Insertion-ordered: loaded tools are sent in load order. Iterate under synchronized(names).
    val names: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())

    companion object Key : CoroutineContext.Key<ActivatedTools>
}

class ToolSearchTool(private val registry: ToolRegistry) : Tool {

    override val name = TOOL_SEARCH_NAME
    override val description: String
        get() {
            val groups = registry.groups()
            val grouped = groups.flatMap { it.tools }.toSet()
            val other = registry.deferredNames().filter { it !in grouped }
            val lines = groups.map { "- ${it.name}: ${it.about} (${it.tools.joinToString(", ")})" } +
                listOfNotNull(other.takeIf { it.isNotEmpty() }?.let { "- Other: ${it.joinToString(", ")}" })
            return "Load more tools. Call it with a few words for what you need (e.g. \"chart\", \"edit a file\"); " +
                "the tools found stay available in this chat. Not loaded yet:\n" + lines.joinToString("\n")
        }
    override val parametersJson = """
        {"type":"object","properties":{"query":{"type":"string","description":"Words describing the tool you need"},"max_results":{"type":"integer","description":"Maximum number of tools to load (default 5, max 20)"}},"required":["query"]}
    """.trimIndent()

    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun execute(argumentsJson: String): String {
        val args = runCatching { json.parseToJsonElement(argumentsJson).jsonObject }.getOrNull()
        val query = args?.get("query")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val limit = (args?.get("max_results")?.jsonPrimitive?.runCatching { int }?.getOrNull() ?: DEFAULT_MAX_RESULTS)
            .coerceIn(1, MAX_RESULTS_LIMIT)
        val deferred = registry.deferredNames().mapNotNull { registry.getOrNull(it) }
        val q = searchWords(query)
        val exact = deferred.firstOrNull { it.name == query.lowercase() }
        val matches = if (exact != null) listOf(exact) else deferred
            .map { tool ->
                val nameWords = tool.name.split('_').filter { it.isNotEmpty() }.map { stem(it.lowercase()) }.toSet()
                val groupWords = registry.groupOf(tool.name)?.keywords.orEmpty().map { stem(it.lowercase()) }.toSet()
                val descWords = searchWords(tool.description)
                tool to q.sumOf { (if (it in nameWords) 3 else 0) + (if (it in groupWords) 3 else 0) + (if (it in descWords) 1 else 0) }
            }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Tool, Int>> { it.second }.thenBy { it.first.name })
            .take(limit)
            .map { it.first }

        if (matches.isEmpty()) {
            val hint = registry.groups().joinToString("; ") { "${it.name}: ${it.about}" }
                .ifEmpty { registry.deferredNames().joinToString(", ") }
            return "No tool matches \"$query\". Try a word from: $hint"
        }
        coroutineContext[ActivatedTools]?.names?.addAll(matches.map { it.name })
        // Every name rides on the header: a result cut by the limiter still tells loadedInHistory what was found.
        val found = matches.joinToString(", ") { it.name }
        val header = if (matches.size == 1) "Found 1 tool: $found. It is now callable:"
        else "Found ${matches.size} tools: $found. They are now callable:"
        return (listOf(header) + matches.map { "- ${it.name}: ${it.description}" }).joinToString("\n")
    }
}
