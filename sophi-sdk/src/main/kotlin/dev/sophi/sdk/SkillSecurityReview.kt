package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import kotlinx.coroutines.withTimeout
import java.util.UUID

@ExperimentalSophiApi
public data class ReviewVerdict(val safe: Boolean, val reasons: List<String>)

private const val CODE_FENCE = "```"

/** Removes what reasoning models wrap answers in: think blocks and markdown code fences. */
internal fun stripModelWrapping(text: String): String =
    // Some chat templates drop the opening tag, so everything up to the last </think> is reasoning.
    text.substringAfterLast("</think>")
        .trim()
        .removePrefix("${CODE_FENCE}json").removePrefix(CODE_FENCE)
        .removeSuffix(CODE_FENCE)
        .trim()

/**
 * The second safety layer for auto-learned skills: a separate model call with no tools and no chat
 * history. The skill arrives inside a per-call random fence and is judged as data; text in it
 * that talks to the reviewer counts against it. The user's own request for the turn comes along
 * in its own fence, as context only. Anything other than a clean `{"safe": true}` rejects.
 */
@ExperimentalSophiApi
public class SkillSecurityReview(
    private val provider: LLMProvider,
    private val model: String,
    private val timeoutMs: Long = 600_000,
    /** Reasoning models spend this on thinking before the verdict — pass the profile's budget. */
    private val maxTokens: Int = dev.sophi.core.agent.DEFAULT_MAX_TOKENS,
) {
    public suspend fun review(skillContent: String, userRequest: String): ReviewVerdict {
        val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
        val reply = try {
            withTimeout(timeoutMs) {
                provider.complete(skillSecurityRequest(skillContent, userRequest, nonce, model, maxTokens))
            }
        } catch (e: Exception) {
            return ReviewVerdict(false, listOf("review failed: ${e.message ?: e::class.simpleName}"))
        }
        val text = (reply as? LLMResponse.Text)?.content ?: return ReviewVerdict(false, listOf("review returned no text"))
        return parseSkillVerdict(text)
    }
}
