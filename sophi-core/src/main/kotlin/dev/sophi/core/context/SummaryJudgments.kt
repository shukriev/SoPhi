package dev.sophi.core.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.system1.JudgmentSpec
import dev.sophi.ai.system1.Judgments
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class SummaryMessage(val role: String, val content: String)

@Serializable
internal data class SummaryInput(val messages: List<SummaryMessage>)

private val lenientJson = Json { ignoreUnknownKeys = true }

// Production defaults as RuntimeBuilder wires them: SOPHI_COMPACTION unset = STRUCTURED, and ContextCompactor's
// 32k window. The window only sets the output budget (3% of it, clamped), so evaluation pins one value.
private val specMode = CompactionMode.STRUCTURED
private const val SPEC_WINDOW_TOKENS = 32_000

private class SummaryJudgment(override val name: String) : JudgmentSpec {
    // The transcript is "ROLE: content" lines, as ContextCompactor and AgentLoop both build it.
    override fun render(inputJson: String, model: String): CompletionRequest {
        val transcript = lenientJson.decodeFromString(SummaryInput.serializer(), inputJson).messages
            .joinToString("\n") { "${it.role.uppercase()}: ${it.content}" }
        return summaryRequest(transcript, specMode, summaryBudget(specMode, SPEC_WINDOW_TOKENS), model, name)
    }

    // A blank reply makes Summariser fall back to the truncated transcript: no LLM summary. Otherwise the kept text
    // is the STRUCTURED assembly; the WorkingSet sections come from code, not the model, so they are empty here.
    override fun parse(reply: String): String? = reply.takeIf { it.isNotBlank() }?.let {
        val summary = assembleSummary(it, WorkingSet(emptyList(), emptyList(), emptyList(), emptyList()), fromLlm = true)
        JsonObject(mapOf("summary" to JsonPrimitive(summary))).toString()
    }
}

/** The cross-turn compaction judgment (ADR-042 addendum). */
object CompactorJudgment : JudgmentSpec by SummaryJudgment(Judgments.COMPACTOR)

/** The mid-turn summarise judgment (ADR-042 addendum). */
object LoopSummariseJudgment : JudgmentSpec by SummaryJudgment(Judgments.LOOP_SUMMARISE)
