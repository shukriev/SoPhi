package dev.sophi.sdk

import dev.sophi.ai.api.BudgetExceededException
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.providers.unavailableReason
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.session.UsageSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.Locale
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Rough prompt size: about 4 characters a token, as the agent loop estimates. */
private fun estimateTokens(r: CompletionRequest): Int =
    ((r.systemPrompt?.length ?: 0) + r.messages.sumOf { it.content.length } +
        r.tools.sumOf { it.name.length + it.description.length + it.parametersJson.length }) / 4

/**
 * What this session's model requests cost, priced by [price] (null = not billed: local, or not in the
 * catalog). [maxUsd] is the session budget; a host may change it at any time.
 */
@ExperimentalSophiApi
public class CostMeter(price: (model: String) -> ModelInfo?, @Volatile public var maxUsd: Double? = null) {
    /** Swapped by [MeteredProvider.switchProvider] when the session moves to another endpoint; total, budget and ledger carry over. */
    @Volatile internal var price: (model: String) -> ModelInfo? = price

    private var total = 0.0

    public val totalUsd: Double @Synchronized get() = total

    /** Whether [model] is billed at all, i.e. the catalog has its price. */
    public fun priced(model: String): Boolean = price(model)?.priced == true

    public fun record(model: String, usage: TokenUsage): Double? = record(price(model), usage)

    /** USD for one request of [model]; 0 when it isn't priced. Does not add to the session total. */
    @ExperimentalSophiApi
    public fun costOf(model: String, usage: TokenUsage): Double =
        price(model)?.takeIf { it.priced }?.let { cost(it, usage) } ?: 0.0

    /** [usage] priced at [info] and added to the total; returns that cost, null (and adds nothing) when it isn't priced. */
    @Synchronized
    public fun record(info: ModelInfo?, usage: TokenUsage): Double? {
        if (info?.priced != true) return null
        return cost(info, usage).also { total += it }
    }

    /** The stop message once the budget is spent, else null. A session that has cost nothing is never over, even with a $0 budget. */
    public fun overBudget(): String? {
        val max = maxUsd ?: return null
        val spent = totalUsd
        return if (spent > 0 && spent >= max)
            String.format(Locale.ROOT, "[Stopped: this session has cost $%.2f, at or over its $%.2f budget]", spent, max)
        else null
    }

    public companion object {
        /**
         * USD for one request: input includes cache reads, which are billed at the cache price when there is one.
         * ponytail: cache writes are billed as plain input (~25% under on Anthropic writes); add cache_write when exact bills matter.
         */
        public fun cost(info: ModelInfo, usage: TokenUsage): Double {
            val input = info.inputUsdPerM ?: return 0.0
            val output = info.outputUsdPerM ?: return 0.0
            val cached = usage.cacheReadTokens.coerceIn(0, usage.inputTokens)
            return ((usage.inputTokens - cached) * input + cached * (info.cacheReadUsdPerM ?: input) + usage.outputTokens * output) / 1e6
        }
    }
}

/**
 * A model to switch to when the one before it in the chain is unavailable ([unavailableReason]).
 * [provider] null = the session's own provider (another model on the same server); [price] is what a
 * model on its own provider costs, null when it is free (a local server).
 */
public data class FallbackModel(
    val model: String,
    val contextWindowTokens: Int,
    val provider: LLMProvider? = null,
    val price: ModelInfo? = null,
)

/** One turn's place in the fallback chain (0 = the session's model) and who hears of a switch; [SophiRuntime] sets one per turn. */
internal class FallbackTurn(val onSwitch: suspend (TurnEvent.ModelFallback) -> Unit) : AbstractCoroutineContextElement(FallbackTurn) {
    @Volatile var at = 0
    companion object Key : CoroutineContext.Key<FallbackTurn>
}

/**
 * Every model request of a session passes through here: it is refused once the budget is spent, sent to
 * [activeModel] when it asked for the start model (`/model`), and priced into [meter]. Requests naming
 * another model (an escalation model, a System-1 student) keep theirs. When the active model is
 * unavailable before it answered, the request goes to the next of [fallbacks] for the rest of the turn.
 */
@ExperimentalSophiApi
public class MeteredProvider(delegate: LLMProvider, public val meter: CostMeter, private val startModel: String) : LLMProvider {
    /** The endpoint and its price lookup, swapped as one so a request never sees one without the other. */
    private class Target(val provider: LLMProvider, val price: (String) -> ModelInfo?)

    @Volatile private var current = Target(delegate, meter.price)

    /** What one request attempt runs against, read once at its start so a switch mid-flight can't change how it is priced or named. */
    private class Attempt(val provider: LLMProvider, val request: CompletionRequest, val fallback: FallbackModel?, val price: (String) -> ModelInfo?)

    @Volatile public var activeModel: String = startModel

    /**
     * Moves the session to [provider] (another endpoint) running [model], priced by [price]. Requests for the
     * start model go there as [model] from the next request on; the meter's total, budget and ledger are kept.
     */
    public fun switchProvider(provider: LLMProvider, model: String, price: (String) -> ModelInfo?) {
        current = Target(provider, price)
        meter.price = price
        // A fallback without its own provider meant another model on the old server; it must not go to the new endpoint.
        fallbacks = fallbacks.filter { it.provider != null }
        activeModel = model
    }

    /** Tried in order when the active model is unavailable. Empty: no fallback, an error fails the request. */
    @Volatile public var fallbacks: List<FallbackModel> = emptyList()

    /** Where each request's usage is also written; null = nowhere. [RuntimeBuilder.usageLedger] sets it. */
    @Volatile public var ledger: UsageLedger? = null

    override val name: String get() = current.provider.name

    /** The model a request naming [model] is billed as: the start model is sent to [activeModel] (`/model`). */
    internal fun billedAs(model: String): String = if (model == startModel) activeModel else model

    private fun prepare(request: CompletionRequest): CompletionRequest {
        meter.overBudget()?.let { throw BudgetExceededException(it) }
        return if (request.model == startModel && activeModel != startModel) request.copy(model = activeModel) else request
    }

    /** Where chain position [at] sends [sent]; past 0 only for the session's model, which [chain] reports. */
    private fun target(at: Int, sent: CompletionRequest): Attempt {
        val t = current
        if (at == 0) return Attempt(t.provider, sent, null, t.price)
        val f = fallbacks.getOrNull(at - 1) ?: return Attempt(t.provider, sent.copy(model = activeModel), null, t.price) // a switch dropped it: run on what the new endpoint serves
        val need = estimateTokens(sent)
        check(need <= f.contextWindowTokens) {
            "${sent.model} is unavailable and the fallback ${f.model} has a ${f.contextWindowTokens}-token window, " +
                "too small for this conversation (about $need tokens). Switch to ${f.model} so it is compacted to fit, or start ${sent.model}'s server again."
        }
        return Attempt(f.provider ?: t.provider, sent.copy(model = f.model), f, t.price)
    }

    private suspend fun record(a: Attempt, usage: TokenUsage, startMs: Long) {
        val model = a.request.model
        val f = a.fallback
        val usd = meter.record(if (f?.provider != null) f.price else a.price(model), usage)
        val ledger = ledger ?: return
        val ctx = currentCoroutineContext()
        val now = System.currentTimeMillis()
        ledger.append(UsageRecord(
            now, ctx[SessionIdContext]?.sessionId, model, a.provider.name,
            usage.inputTokens, usage.outputTokens, usage.cacheReadTokens, usd, now - startMs, UsageSource.of(ctx),
        ))
    }

    /** Moves [turn] to the next model after [reason]; false when the chain is used up. */
    private suspend fun next(turn: FallbackTurn, model: String, reason: String): Boolean {
        if (turn.at >= fallbacks.size) return false
        turn.at++
        turn.onSwitch(TurnEvent.ModelFallback(if (turn.at == 1) model else fallbacks[turn.at - 2].model, fallbacks[turn.at - 1].model, reason))
        return true
    }

    /** This request's turn; one outside a turn (no [FallbackTurn]) starts from the session's model each time. */
    private suspend fun turnOf(sent: CompletionRequest): FallbackTurn? =
        if (sent.model != activeModel || fallbacks.isEmpty()) null else currentCoroutineContext()[FallbackTurn] ?: FallbackTurn {}

    override suspend fun complete(request: CompletionRequest): LLMResponse {
        val sent = prepare(request)
        val turn = turnOf(sent)
        while (true) {
            val at = turn?.at ?: 0
            val a = target(at, sent)
            val r = a.request
            val startMs = System.currentTimeMillis()
            val response = a.provider.complete(r)
            when (response) {
                is LLMResponse.Text -> record(a, response.usage, startMs)
                is LLMResponse.ToolUse -> record(a, response.usage, startMs)
                is LLMResponse.Error -> {
                    val reason = response.cause?.let(::unavailableReason)
                    if (turn != null && reason != null && next(turn, sent.model, reason)) continue
                }
            }
            return response
        }
    }

    override fun stream(request: CompletionRequest): Flow<StreamEvent> = flow {
        val sent = prepare(request)
        val turn = turnOf(sent)
        while (true) {
            val at = turn?.at ?: 0
            val a = target(at, sent)
            val r = a.request
            var usage: TokenUsage? = null
            var started = false
            val startMs = System.currentTimeMillis()
            try {
                a.provider.stream(r).collect { e ->
                    started = true
                    if (e is StreamEvent.Usage) usage = e.usage // cumulative: the last one is the request's total
                    emit(e)
                }
                return@flow
            } catch (e: Exception) {
                // Only before any output: a half-answered request can't be replayed on another model.
                val reason = if (started || e is CancellationException) null else unavailableReason(e)
                if (turn == null || reason == null || !next(turn, sent.model, reason)) throw e
            } finally {
                usage?.let { record(a, it, startMs) }
            }
        }
    }

    public companion object {
        /** [provider] metered against [catalog]; [priced] false (a local server) means nothing is ever billed. */
        public fun wrap(provider: LLMProvider, model: String, catalog: ModelCatalog?, priced: Boolean, catalogProvider: String?): MeteredProvider =
            provider as? MeteredProvider ?: MeteredProvider(
                provider,
                CostMeter({ m -> if (priced) catalog?.find(m, catalogProvider) else null }),
                model,
            )
    }
}
