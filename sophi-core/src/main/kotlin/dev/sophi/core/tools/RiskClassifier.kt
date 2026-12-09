package dev.sophi.core.tools

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val DEFAULT_CLASSIFIER_MAX_TOKENS = 512
private const val DEFAULT_CLASSIFIER_TIMEOUT_SECONDS = 30L

fun interface RiskClassifier {
    suspend fun classify(
        toolName: String,
        toolDescription: String,
        tier: RiskLevel,
        argumentsJson: String
    ): RuleVerdict

    companion object {
        /** God mode: skips the LLM entirely, trusting only the tool's own ruleVerdict() rules. */
        val ALWAYS_LOW_RISK: RiskClassifier = RiskClassifier { _, _, _, _ -> RuleVerdict.LOW_RISK }
    }
}

/**
 * Fallback classifier for auto mode: a single non-streaming completion, not part of the main
 * conversation. Any failure (timeout, provider error, unparseable response) fails safe to
 * HIGH_RISK rather than guessing — the caller then falls back to a human prompt.
 */
class LlmRiskClassifier(
    private val provider: LLMProvider,
    private val model: String,
    private val maxTokens: Int = DEFAULT_CLASSIFIER_MAX_TOKENS,
    private val timeout: Duration = DEFAULT_CLASSIFIER_TIMEOUT_SECONDS.seconds
) : RiskClassifier {

    override suspend fun classify(
        toolName: String,
        toolDescription: String,
        tier: RiskLevel,
        argumentsJson: String
    ): RuleVerdict = runCatching {
        withTimeout(timeout) {
            val request = riskRequest(toolName, toolDescription, tier, argumentsJson, model, maxTokens)
            when (val response = provider.complete(request)) {
                is LLMResponse.Text -> parseRiskVerdict(response.content)
                else -> RuleVerdict.HIGH_RISK
            }
        }
    }.getOrElse { RuleVerdict.HIGH_RISK }
}
