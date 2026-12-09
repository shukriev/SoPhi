package dev.sophi.core.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.TokenUsage
import kotlin.coroutines.cancellation.CancellationException

enum class CompactionMode {
    GENERIC, ELIDE, STRUCTURED;

    val elides: Boolean get() = this != GENERIC
}

private const val GENERIC_PROMPT = "Summarise the following steps of an agent's work concisely, preserving key " +
    "facts, findings and decisions. Do not invent anything."

private const val STRUCTURED_PROMPT = """You are compacting an agent's working session so it can continue without the full history.
Write exactly these four sections, with these headings, using only facts in the transcript:
## Goal
## Decisions & findings
## Errors & attempts
## Open items
Be specific (names, paths, values). Do not list files or commands; they are added separately."""

private const val NOT_STATED = "(not stated)"

/** SOPHI_COMPACTION unset: RuntimeBuilder's default, and ContextCompactor's. */
internal val DEFAULT_COMPACTION_MODE = CompactionMode.STRUCTURED

/** ContextCompactor's default window; with [DEFAULT_COMPACTION_MODE] it sets the compactor's output budget. */
internal const val COMPACTOR_WINDOW_TOKENS = 32_000

/**
 * The window of a default CLI runtime: ProviderOptions.kt (`--context-window-tokens`, "else 8192" for openai-compat,
 * the local-model case). The mid-turn summariser's budget follows the runtime's window, so this pins it. It lives
 * in sophi-cli, which sophi-core cannot reference, so the value is repeated here.
 */
internal const val LOOP_WINDOW_TOKENS = 8192

/** The one LLM call of a compaction. STRUCTURED text is assembled by code: LLM prose plus exact WorkingSet sections. */
class Summariser(
    private val provider: LLMProvider,
    val mode: CompactionMode = CompactionMode.STRUCTURED,
    private val windowTokens: Int,
    /** The System-1 judgment tag (ADR-042) of this call site: COMPACTOR across turns, LOOP_SUMMARISE mid-turn. */
    private val judgment: String? = null
) {
    val budgetTokens: Int = summaryBudget(mode, windowTokens)

    suspend fun summarise(
        transcript: String,
        workingSet: WorkingSet,
        model: String,
        onUsage: (TokenUsage) -> Unit = {}
    ): String {
        val structured = mode == CompactionMode.STRUCTURED
        val request = summaryRequest(transcript, mode, budgetTokens, model, judgment)
        val text = try {
            (provider.complete(request) as? LLMResponse.Text)?.also { runCatching { onUsage(it.usage) } }?.content?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        // A failed summarisation must not abort the turn: degrade to the truncated transcript.
        val body = text ?: transcript.lines().joinToString("; ") { it.take(80) }.take(budgetTokens * 4)
        return if (structured) assembleSummary(body, workingSet, fromLlm = text != null) else body
    }
}

internal fun summaryBudget(mode: CompactionMode, windowTokens: Int): Int =
    if (mode == CompactionMode.STRUCTURED) (windowTokens * 0.03).toInt().coerceIn(400, 2_000) else 512

/** The request of one compaction call; [Summariser] sends it and the System-1 specs render it. */
internal fun summaryRequest(transcript: String, mode: CompactionMode, budgetTokens: Int, model: String, judgment: String?) = CompletionRequest(
    messages = listOf(
        Message(MessageRole.SYSTEM, if (mode == CompactionMode.STRUCTURED) STRUCTURED_PROMPT else GENERIC_PROMPT),
        Message(MessageRole.USER, transcript)
    ),
    model = model,
    maxTokens = budgetTokens,
    temperature = 0.3,
    reasoningEffort = "none",
    judgment = judgment
)

/** The transcript the mid-turn summariser is given: an earlier summary first, then one line per message with its tool calls. */
internal fun loopTranscript(previousSummary: String?, messages: List<Message>): String =
    (previousSummary?.let { "PREVIOUS SUMMARY:\n$it\n" } ?: "") + messages.joinToString("\n") { message ->
        val calls = message.toolCalls?.joinToString(", ") { "${it.name}(${it.argumentsJson})" }
        "${message.role.name}: ${message.content}" + (calls?.let { " [tool calls: $it]" } ?: "")
    }

/** A null [ws] leaves out the sections code adds (files, commands, the WorkingSet's errors): the model's own part. */
internal fun assembleSummary(body: String, ws: WorkingSet?, fromLlm: Boolean): String {
    val sections = if (fromLlm) parseSections(body) else mapOf("Goal" to body)
    fun llm(name: String) = sections[name]?.takeIf { it.isNotBlank() } ?: NOT_STATED
    val errors = listOfNotNull(sections["Errors & attempts"]?.takeIf { it.isNotBlank() }, ws?.errorsSection()?.takeIf { it != "(none)" })
        .joinToString("\n").ifEmpty { NOT_STATED }
    return listOfNotNull(
        "Goal" to llm("Goal"),
        "Decisions & findings" to llm("Decisions & findings"),
        ws?.let { "Files touched" to it.filesSection() },
        ws?.let { "Commands & outcomes" to it.commandsSection() },
        "Errors & attempts" to errors,
        "Open items" to llm("Open items")
    ).joinToString("\n\n") { (h, t) -> "## $h\n$t" }
}

private val headingRe = Regex("""^#{2,3}\s*\**\s*(.+?)\s*\**\s*:?\s*$""")
private val known = listOf("Goal", "Decisions & findings", "Errors & attempts", "Open items")

/** Lenient split on `##`/`###` headings, case-insensitive; duplicates are joined, anything unmatched lands under Goal. */
private fun parseSections(text: String): Map<String, String> {
    val out = linkedMapOf<String, StringBuilder>()
    var cur = "Goal"
    for (line in text.lines()) {
        val name = headingRe.find(line.trim())?.groupValues?.get(1)?.let { h -> known.firstOrNull { it.equals(h, true) } }
        if (name != null) cur = name else {
            if (headingRe.matches(line.trim())) cur = "Goal"
            out.getOrPut(cur) { StringBuilder() }.append(line).append('\n')
        }
    }
    return out.mapValues { it.value.toString().trim() }
}
