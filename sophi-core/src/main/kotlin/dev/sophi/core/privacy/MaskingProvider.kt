package dev.sophi.core.privacy

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

private val PLACEHOLDER = Regex("\\[(?:EMAIL|PHONE|IBAN|CARD|NATIONAL_ID)_\\d+]")
private const val LONGEST_PLACEHOLDER = 24

/**
 * Stable, reversible placeholders: each distinct value gets `[EMAIL_1]`, `[PHONE_2]`, … for this vault's life.
 * ponytail: in memory and never shrinks; fine for one runtime's values, cap or persist it if a long-lived host needs to.
 */
class PersonalDataVault {
    private val byValue = HashMap<String, String>()
    private val byPlaceholder = HashMap<String, String>()
    private val counts = HashMap<String, Int>()

    private fun placeholder(type: String, value: String): String = synchronized(this) {
        byValue.getOrPut(value) {
            val tag = type.uppercase()
            val n = counts.merge(tag, 1, Int::plus)!!
            "[${tag}_$n]".also { byPlaceholder[it] = value }
        }
    }

    fun mask(text: String): String = maskPersonalData(text, ::placeholder)
    fun maskJson(json: String): String = maskPersonalJson(json, ::placeholder)
    fun unmask(text: String): String =
        if ('[' !in text) text else PLACEHOLDER.replace(text) { m -> synchronized(this) { byPlaceholder[m.value] } ?: m.value }
}

/** Unmasks streamed text, holding back a tail that may be the start of a placeholder split across chunks. */
private class StreamUnmask(private val vault: PersonalDataVault) {
    private var held = ""
    fun feed(text: String): String {
        val s = held + text
        val open = s.lastIndexOf('[')
        val cut = if (open >= 0 && s.indexOf(']', open) < 0 && s.length - open <= LONGEST_PLACEHOLDER) open else s.length
        held = s.substring(cut)
        return vault.unmask(s.substring(0, cut))
    }
    fun flush(): String = vault.unmask(held).also { held = "" }
}

/**
 * Masks personal data before a request goes to a cloud model, and puts the real values back into what comes back
 * (text, reasoning, tool-call arguments), so tools run with real values and the session keeps them. A request whose
 * model [isCloud] says is local passes through untouched: a local model is never masked.
 */
class MaskingProvider(
    private val inner: LLMProvider,
    private val isCloud: (model: String) -> Boolean,
    val vault: PersonalDataVault = PersonalDataVault(),
) : LLMProvider {
    override val name: String get() = inner.name

    private fun masked(r: CompletionRequest): CompletionRequest {
        val system = r.systemPrompt?.let(vault::mask) // first, so its values get the low numbers on every request
        return r.copy(
            systemPrompt = system,
            messages = r.messages.map { m ->
                m.copy(content = vault.mask(m.content), toolCalls = m.toolCalls?.map { it.copy(argumentsJson = vault.maskJson(it.argumentsJson)) })
            },
        )
    }

    override suspend fun complete(request: CompletionRequest): LLMResponse {
        if (!isCloud(request.model)) return inner.complete(request)
        return when (val r = inner.complete(masked(request))) {
            is LLMResponse.Text -> r.copy(content = vault.unmask(r.content))
            is LLMResponse.ToolUse -> r.copy(calls = r.calls.map { it.copy(argumentsJson = vault.unmask(it.argumentsJson)) })
            is LLMResponse.Error -> r
        }
    }

    override fun stream(request: CompletionRequest): Flow<StreamEvent> {
        if (!isCloud(request.model)) return inner.stream(request)
        return flow {
            val text = StreamUnmask(vault)
            val thought = StreamUnmask(vault)
            suspend fun flushHeld() {
                text.flush().takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Content(it)) }
                thought.flush().takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Reasoning(it)) }
            }
            inner.stream(masked(request)).collect { e ->
                when (e) {
                    is StreamEvent.Content -> text.feed(e.text).takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Content(it)) }
                    is StreamEvent.Reasoning -> thought.feed(e.text).takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.Reasoning(it)) }
                    is StreamEvent.ToolCallsReady -> {
                        flushHeld()
                        emit(StreamEvent.ToolCallsReady(e.calls.map { it.copy(argumentsJson = vault.unmask(it.argumentsJson)) }))
                    }
                    else -> { flushHeld(); emit(e) }
                }
            }
            flushHeld()
        }
    }
}

/**
 * True for a server on this machine or the local network: loopback, private (10/8, 172.16/12, 192.168/16, fc00::/7),
 * link-local, `localhost` and mDNS `.local` names. Hosts use it to decide which models [MaskingProvider] masks for.
 * Never looks a name up: anything else, including an unparsable URL, counts as cloud.
 */
fun isLocalBaseUrl(url: String): Boolean {
    val host = runCatching { URI(url).host }.getOrNull()?.removeSurrounding("[", "]")?.lowercase() ?: return false
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
    if (!host.matches(Regex("[0-9.]+")) && ':' !in host) return false // a name, not an IP literal
    val a = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
    return a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress ||
        (a is Inet6Address && (a.address[0].toInt() and 0xfe) == 0xfc)
}
