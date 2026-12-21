package dev.sophi.core.agent

import dev.sophi.core.tools.ToolRegistry
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Set by [AgentLoop] around each round's tool calls: runs one more call the way the model's own calls run (before-tool
 * hook, permission rules, plan-first, confirmation, audit, after-tool hook, events, undo records) and returns its result
 * text. A tool that drives other tools (code_mode) calls them only through this, so it can never get around a check.
 */
class ToolCallScope @JvmOverloads constructor(
    /** The loop's registry, for a tool that looks other tools up (a runbook's preflight). */
    val registry: ToolRegistry? = null,
    /** Like [call] but the tool's raw result (not cut or fenced) and whether the pipeline denied it; same checks, events and audit. */
    val callRaw: (suspend (name: String, argumentsJson: String) -> DirectCallResult)? = null,
    val call: suspend (name: String, argumentsJson: String) -> String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolCallScope>
}
