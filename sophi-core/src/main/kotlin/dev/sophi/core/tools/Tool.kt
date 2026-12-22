package dev.sophi.core.tools

import dev.sophi.core.permissions.PermissionSubject

@kotlinx.serialization.Serializable
enum class RiskLevel { SAFE, CAUTION, DESTRUCTIVE }

enum class RuleVerdict { LOW_RISK, HIGH_RISK, UNKNOWN }

/**
 * Where a call acts, for plan-first turns: on this machine, or in another system (an MCP server) as a lookup, a
 * lookup only the server vouches for, or a change. Only plan mode reads it; approval tiers stay [RiskLevel].
 *
 * MCP tools derive it from their [Tool.effects]. Built-ins stay [LOCAL] on purpose, even bash/fetch_url/web_search
 * whose effects include NETWORK: plan mode treats programs started here as local, else plan-first 'outside' mode
 * would plan every bash call. Reach stays a separate method because plan-mode test fakes and that rule depend on it.
 */
enum class Reach { LOCAL, OUTSIDE_READ, OUTSIDE_HINTED_READ, OUTSIDE_CHANGE }

/**
 * What a call does, next to how risky it is ([RiskLevel]): changes state anywhere, starts a program here, or talks to
 * another machine. No kinds = reads local state only. (Not `Effect`: that is a rule's allow/ask/deny.)
 */
@kotlinx.serialization.Serializable
enum class EffectKind {
    @kotlinx.serialization.SerialName("writes") WRITES,
    @kotlinx.serialization.SerialName("process") PROCESS,
    @kotlinx.serialization.SerialName("network") NETWORK,
}

/** [Tool.effects], failing closed: a call whose effects can't be worked out is assumed to do everything. */
fun Tool.callEffects(argumentsJson: String): Set<EffectKind> =
    runCatching { effects(argumentsJson) }.getOrDefault(EffectKind.entries.toSet())

/**
 * A tool reports a handled failure by returning text that starts with this (or by throwing).
 * The agent loop, mcp-serve and the MCP client all read failures through [isToolError].
 */
const val TOOL_ERROR_PREFIX = "Error: "

fun isToolError(result: String): Boolean = result.startsWith(TOOL_ERROR_PREFIX)

interface Tool {
    val name: String
    val description: String
    val parametersJson: String
    /**
     * True for a tool whose schema stays out of the prompt until the model loads it with
     * `tool_search` (see [ToolRegistry.definitions]). Only honoured while `tool_search` is registered.
     */
    val deferred: Boolean get() = false
    /** For a [deferred] tool: a user message this matches loads it for that turn, without a `tool_search` call. */
    val loadsOn: Regex? get() = null
    /** True when the result carries text from outside this machine; the read check judges it. */
    val outsideText: Boolean get() = false
    fun riskLevel(argumentsJson: String): RiskLevel = RiskLevel.SAFE
    /**
     * What this call does. The default fails closed: a SAFE call does nothing, anything else is assumed to do every
     * kind, so a rule against a kind also stops a tool that never said what it does.
     */
    fun effects(argumentsJson: String): Set<EffectKind> =
        if (riskLevel(argumentsJson) == RiskLevel.SAFE) emptySet() else EffectKind.entries.toSet()
    /**
     * Fine-grained risk hint consulted only for calls that already cleared the SAFE bar (i.e.
     * riskLevel() returned CAUTION or DESTRUCTIVE) — used by auto mode to decide whether a
     * specific call is still boring enough to skip a confirmation prompt. UNKNOWN (the default)
     * means "no opinion, fall back to the LLM classifier."
     */
    fun ruleVerdict(argumentsJson: String): RuleVerdict = RuleVerdict.UNKNOWN
    /**
     * Optional human-readable preview shown instead of raw [argumentsJson] at confirmation time —
     * e.g. a diff or a content summary. Returning null (the default) keeps today's raw-JSON display.
     */
    fun confirmationPreview(argumentsJson: String): String? = null
    /**
     * What permission rule patterns match for this call (bash parts, paths, URLs). The default, an empty list,
     * means the tool has no subjects, so only tool-wide rules apply. Null: a subject-based tool could not read
     * the call (unparseable arguments, nothing to match); never an empty list in that case.
     */
    fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? = emptyList()
    fun reach(argumentsJson: String): Reach = Reach.LOCAL
    suspend fun execute(argumentsJson: String): String
}
