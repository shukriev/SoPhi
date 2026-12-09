package dev.sophi.core.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.ToolCall
import dev.sophi.ai.system1.JudgmentSpec
import dev.sophi.ai.system1.Judgments
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class SummaryToolCall(val name: String, val arguments: String = "{}")

@Serializable
internal data class SummaryMessage(val role: String, val content: String, val toolCalls: List<SummaryToolCall>? = null)

/** [previousSummary] and message [SummaryMessage.toolCalls] only matter to the mid-turn summariser. */
@Serializable
internal data class SummaryInput(val messages: List<SummaryMessage>, val previousSummary: String? = null)

private val lenientJson = Json { ignoreUnknownKeys = true }

private fun parseInput(inputJson: String) = lenientJson.decodeFromString(SummaryInput.serializer(), inputJson)

/**
 * A blank reply makes Summariser fall back to the truncated transcript: no LLM summary, so null. Otherwise the
 * canonical output is the model's sections placed as production places them (STRUCTURED), without the sections
 * code adds from the WorkingSet; those are not the model's to get right.
 */
private fun parseSummary(reply: String): String? = reply.takeIf { it.isNotBlank() }?.let {
    JsonObject(mapOf("summary" to JsonPrimitive(assembleSummary(it, ws = null, fromLlm = true)))).toString()
}

/**
 * The cross-turn compaction judgment (ADR-042 addendum). Renders as ContextCompactor's default does: STRUCTURED,
 * a [COMPACTOR_WINDOW_TOKENS] window, and its "ROLE: content" transcript.
 */
object CompactorJudgment : JudgmentSpec {
    override val name = Judgments.COMPACTOR

    override fun render(inputJson: String, model: String): CompletionRequest {
        val transcript = parseInput(inputJson).messages.joinToString("\n") { "${it.role.uppercase()}: ${it.content}" }
        return summaryRequest(
            transcript, DEFAULT_COMPACTION_MODE, summaryBudget(DEFAULT_COMPACTION_MODE, COMPACTOR_WINDOW_TOKENS), model, name
        )
    }

    override fun parse(reply: String) = parseSummary(reply)
}

/**
 * The mid-turn summarise judgment (ADR-042 addendum). The transcript is AgentLoop's own ([loopTranscript]: previous
 * summary, tool calls). Mode and window are a default runtime's: STRUCTURED (RuntimeBuilder's SOPHI_COMPACTION
 * default) and [LOOP_WINDOW_TOKENS] (ProviderOptions's default window).
 */
object LoopSummariseJudgment : JudgmentSpec {
    override val name = Judgments.LOOP_SUMMARISE

    override fun render(inputJson: String, model: String): CompletionRequest {
        val input = parseInput(inputJson)
        val messages = input.messages.map { m ->
            Message(
                MessageRole.valueOf(m.role.uppercase()), m.content,
                toolCalls = m.toolCalls?.map { ToolCall("", it.name, it.arguments) }
            )
        }
        return summaryRequest(
            loopTranscript(input.previousSummary, messages), DEFAULT_COMPACTION_MODE,
            summaryBudget(DEFAULT_COMPACTION_MODE, LOOP_WINDOW_TOKENS), model, name
        )
    }

    override fun parse(reply: String) = parseSummary(reply)
}
