package dev.sophi.sdk

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole

/** Metadata of one [StructuredCall.call]. Deliberately holds no prompt or response text. */
public data class StructuredCallRecord(
    val model: String,
    val inputTokens: Int,
    val outputTokens: Int,
    val latencyMs: Long,
    val attempts: Int,
    val valid: Boolean,
)

public fun interface StructuredAudit {
    public fun record(r: StructuredCallRecord)
}

/**
 * The model's answer still did not match the schema after the retry. [lastOutput] is its final answer:
 * raw model text, so it must never be logged. The exception message holds no model text.
 */
public class StructuredOutputException(message: String, public val lastOutput: String) : RuntimeException(message)

/**
 * One-shot, schema-validated JSON completion straight against an [LLMProvider]: no session, no
 * transcript, no files. One retry with the validator's errors if the first answer does not match.
 */
public class StructuredCall @JvmOverloads constructor(
    private val provider: LLMProvider,
    private val model: String,
    private val audit: StructuredAudit = StructuredAudit {},
    private val temperature: Double = 0.2,
    private val maxTokens: Int = 4096,
) {
    /** Returns schema-valid JSON text, or throws [StructuredOutputException]. */
    public suspend fun call(system: String, user: String, schemaJson: String): String {
        val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaJson)
        val started = System.nanoTime()
        val messages = mutableListOf(Message(MessageRole.USER, user))
        var inTokens = 0
        var outTokens = 0
        var last = ""
        var errors = ""
        for (attempt in 1..MAX_ATTEMPTS) {
            val response = provider.complete(
                CompletionRequest(messages.toList(), model, maxTokens, temperature, systemPrompt = system),
            )
            errors = when (response) {
                is LLMResponse.Text -> {
                    inTokens += response.usage.inputTokens
                    outTokens += response.usage.outputTokens
                    last = stripFence(response.content)
                    validate(schema, last)
                }
                is LLMResponse.Error -> {
                    last = ""
                    // type name only: the message may echo request or model text
                    "the provider returned an error (${(response.cause ?: response)::class.java.simpleName})"
                }
                else -> {
                    last = ""
                    "the answer was not a plain text response"
                }
            }
            if (errors.isEmpty()) {
                finish(inTokens, outTokens, started, attempt, true)
                return last
            }
            if (attempt < MAX_ATTEMPTS) {
                if (last.isNotBlank()) messages += Message(MessageRole.ASSISTANT, last)
                messages += Message(
                    MessageRole.USER,
                    "Your previous answer did not match the JSON schema: $errors. Answer again with JSON only.",
                )
            } else {
                finish(inTokens, outTokens, started, attempt, false)
            }
        }
        throw StructuredOutputException("Model output did not match the schema: $errors", last)
    }

    private fun finish(inTokens: Int, outTokens: Int, started: Long, attempts: Int, valid: Boolean) =
        audit.record(
            StructuredCallRecord(model, inTokens, outTokens, (System.nanoTime() - started) / 1_000_000, attempts, valid),
        )

    private fun validate(schema: com.networknt.schema.JsonSchema, text: String): String {
        val node = try {
            mapper.readTree(text) ?: return "empty answer"
        } catch (e: com.fasterxml.jackson.core.JsonProcessingException) {
            // location only: Jackson's message can quote a token of the model's output
            return "not valid JSON (line ${e.location?.lineNr}, column ${e.location?.columnNr})"
        } catch (e: Exception) {
            return "not valid JSON"
        }
        return schema.validate(node).joinToString("; ") { it.message }
    }

    private fun stripFence(text: String): String {
        val t = text.trim()
        if (!t.startsWith("```")) return t
        return t.removePrefix("```").substringAfter('\n', "").removeSuffix("```").trim()
    }

    private companion object {
        const val MAX_ATTEMPTS = 2
        val mapper = ObjectMapper()
    }
}
