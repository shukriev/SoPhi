package dev.sophi.schedule.engine

import dev.sophi.ai.api.BudgetExceededException
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.ModelUnavailableException
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import java.util.Locale

/**
 * One run's model requests: counts their tokens and dollars ([price] null = never priced) and refuses a request with
 * [BudgetExceededException] once [usedTokens]/[usedUsd] (the task's window so far) plus this run reach a cap.
 * Planners and critics swallow model errors, so the tally also remembers what stopped it: [spent] and [unavailable].
 * ponytail: it sits outside the SDK's MeteredProvider, so a fallback model's tokens count against the cap like the main model's.
 */
class UsageTally(
    private val delegate: LLMProvider,
    private val price: ((model: String, usage: TokenUsage) -> Double)?,
    private val tokenCap: Long?,
    private val usdCap: Double?,
    private val usedTokens: Long,
    private val usedUsd: Double,
) : LLMProvider {
    override val name: String get() = delegate.name

    /** This run's tokens and dollars so far. */
    var tokens = 0L
        @Synchronized get
        private set
    var costUsd = 0.0
        @Synchronized get
        private set

    /** Why this tally refused a request (over a cap), or null when it never did. */
    @Volatile var spent: String? = null
        private set

    /** The reason from a [ModelUnavailableException] a request ended with, or null. */
    @Volatile var unavailable: String? = null
        private set

    /** "token budget spent: 20112 of 20000 tokens" once the window's use plus this run reaches a cap, else null. */
    @Synchronized
    fun overCap(): String? {
        val t = usedTokens + tokens
        val usd = usedUsd + costUsd
        return when {
            tokenCap != null && t >= tokenCap -> "token budget spent: $t of $tokenCap tokens"
            usdCap != null && usd >= usdCap -> String.format(Locale.ROOT, "cost budget spent: $%.2f of $%.2f", usd, usdCap)
            else -> null
        }
    }

    // ponytail: soft cap: check, then send, with nothing reserved; parallel plan steps can each pass and overshoot by up to one request each. Reserve per request if a hard cap matters.
    private fun admit() = overCap()?.let { spent = it; throw BudgetExceededException(it) }

    @Synchronized
    private fun add(model: String, usage: TokenUsage) {
        tokens += usage.inputTokens + usage.outputTokens
        costUsd += price?.invoke(model, usage) ?: 0.0
    }

    private fun note(e: Throwable) {
        generateSequence(e) { it.cause }.take(10).filterIsInstance<ModelUnavailableException>().firstOrNull()
            ?.let { unavailable = it.message ?: "unavailable" }
    }

    override suspend fun complete(request: CompletionRequest): LLMResponse {
        admit()
        val r = try { delegate.complete(request) } catch (e: Exception) { note(e); throw e }
        when (r) {
            is LLMResponse.Text -> add(request.model, r.usage)
            is LLMResponse.ToolUse -> add(request.model, r.usage)
            is LLMResponse.Error -> r.cause?.let(::note)
        }
        return r
    }

    /**
     * A stream reports usage once per request; the last [StreamEvent.Usage] is the request's total, added even when the
     * stream fails or is cancelled. Only the delegate's own failure can set [unavailable]: `catch` sits upstream of the collector.
     */
    override fun stream(request: CompletionRequest): Flow<StreamEvent> = flow {
        // Per collection: collecting the returned flow twice is two requests, each counted once.
        var last: TokenUsage? = null
        admit()
        flow { emitAll(delegate.stream(request)) }
            .catch { note(it); throw it }
            .onEach { if (it is StreamEvent.Usage) last = it.usage }
            .onCompletion { last?.let { add(request.model, it) } }
            .collect { emit(it) }
    }
}
