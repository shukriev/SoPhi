package dev.sophi.context.tools

import dev.sophi.context.KnowledgeBase
import dev.sophi.context.Passage
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Which knowledge stores a session may search (CLI: the --kb stores; companion: the Mode's). */
typealias StoresOf = (sessionId: String?) -> List<String>

const val KB_NOT_READY = "knowledge index not ready — try again in a moment"
const val KB_NONE_ATTACHED = "No knowledge store is attached to this session — start it with --kb <store>."

/** `[n] <file>, page N` then the passage, indented; the same text for the tool and `sophi kb search`. */
fun formatPassages(passages: List<Passage>): String =
    passages.withIndex().joinToString("\n") { (i, p) -> "[${i + 1}] ${p.cite()}\n    ${p.text}" }

fun noPassages(stores: List<String>, query: String) = "No passages in ${stores.joinToString(", ")} match \"$query\"."

@Serializable private data class KbArgs(val query: String = "", val limit: Int = 6)
private val json = Json { ignoreUnknownKeys = true }

fun searchKnowledgeTool(kb: KnowledgeBase, waitMillis: Long = 3_000, stores: StoresOf): Tool = object : Tool {
    override val name = "search_knowledge"
    override val description = "Search the documents in this session's knowledge stores (PDF, Word, Excel, PowerPoint, text). " +
        "Returns passages with the file and page (or slide, sheet, lines): cite them in your answer."
    override val parametersJson = """{"type":"object","properties":{"query":{"type":"string","description":"What you're looking for, in words"},"limit":{"type":"integer","description":"Max passages (default 6, max 20)"}},"required":["query"]}"""
    override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE

    override suspend fun execute(argumentsJson: String): String = try {
        val args = json.decodeFromString<KbArgs>(argumentsJson)
        val attached = stores(currentCoroutineContext()[SessionIdContext]?.sessionId)
        when {
            !kb.ready -> KB_NOT_READY
            attached.isEmpty() -> KB_NONE_ATTACHED
            else -> withContext(Dispatchers.IO) { kb.search(attached, args.query, args.limit.coerceIn(1, 20), waitMillis) }
                ?.let { if (it.isEmpty()) noPassages(attached, args.query) else formatPassages(it) } ?: KB_NOT_READY
        }
    } catch (e: kotlinx.serialization.SerializationException) { "invalid arguments" } catch (e: Exception) { "search_knowledge failed: ${e.javaClass.simpleName}" }
}
