package dev.sophi.context

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.system1.JudgmentSpec
import dev.sophi.ai.system1.Judgments
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class FileSummaryInput(val path: String, val content: String)

private val lenientJson = Json { ignoreUnknownKeys = true }

/** The file-summary judgment for retrieval (ADR-042 addendum): [FileSummariser]'s request and cleanup. */
object ContextSummaryJudgment : JudgmentSpec {
    override val name = Judgments.CONTEXT_SUMMARY

    override fun render(inputJson: String, model: String): CompletionRequest {
        val input = lenientJson.decodeFromString(FileSummaryInput.serializer(), inputJson)
        return fileSummaryRequest(input.path, input.content, model)
    }

    override fun parse(reply: String): String? = keptFileSummary(reply)?.let { JsonObject(mapOf("summary" to JsonPrimitive(it))).toString() }
}
