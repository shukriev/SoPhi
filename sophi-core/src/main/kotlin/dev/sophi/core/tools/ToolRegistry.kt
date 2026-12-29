package dev.sophi.core.tools

import dev.sophi.ai.api.ToolDefinition

/** A set of rarely-used tools held back behind tool_search; a keyword in the user's message loads the whole group. */
data class ToolGroup(val name: String, val about: String, val tools: List<String>, val keywords: List<String>)

class ToolRegistry {
    // Replaced whole on each write, never mutated: an MCP server's list change registers from another thread
    // while a turn reads, and each read sees one consistent, ordered snapshot.
    @Volatile private var tools: Map<String, Tool> = emptyMap()
    private var allowed: (String) -> Boolean = { true }
    @Volatile private var held: List<ToolGroup> = emptyList()

    /** Replaces any earlier groups. Their tools count as deferred (see [isDeferred]). */
    fun holdBack(groups: List<ToolGroup>) { held = groups }

    fun isDeferred(name: String): Boolean =
        tools[name]?.deferred == true || held.any { name in it.tools }

    /** The held-back groups with unregistered tool names removed and empty groups dropped. */
    fun groups(): List<ToolGroup> =
        held.map { g -> g.copy(tools = g.tools.filter { it in tools }) }.filter { it.tools.isNotEmpty() }

    fun groupOf(name: String): ToolGroup? = groups().firstOrNull { name in it.tools }

    @Synchronized
    fun register(tool: Tool): ToolRegistry {
        if (allowed(tool.name)) tools = tools + (tool.name to tool)
        return this
    }

    /** From now on only tools whose name passes [keep] are held (an agent profile's tool list); others already here go. */
    @Synchronized
    fun restrictTo(keep: (String) -> Boolean): ToolRegistry {
        val before = allowed
        allowed = { before(it) && keep(it) }
        tools = tools.filterKeys(allowed)
        return this
    }

    @Synchronized
    fun unregister(name: String): ToolRegistry {
        tools = tools - name
        return this
    }

    fun get(name: String): Tool =
        tools[name] ?: throw NoSuchElementException("Tool not found: $name")

    fun getOrNull(name: String): Tool? = tools[name]

    /**
     * Every tool except deferred ones not in [activated]; the activated ones follow in the given order. Deferral only
     * applies while [TOOL_SEARCH_NAME] is registered; without it the model could never load a hidden tool.
     */
    fun definitions(activated: List<String> = emptyList()): List<ToolDefinition> {
        val tools = tools
        val hideDeferred = TOOL_SEARCH_NAME in tools
        val shown = tools.values.filter { !(hideDeferred && isDeferred(it.name)) } +
            if (hideDeferred) activated.distinct().mapNotNull { n -> tools[n]?.takeIf { isDeferred(n) } } else emptyList()
        return shown.map { ToolDefinition(it.name, it.description, it.parametersJson) }
    }

    /**
     * Tools whose [Tool.loadsOn] matches [userInput], plus every tool of each group with a keyword among its words:
     * loaded for that turn as if found by tool_search. Group order, then tool order.
     */
    fun loadedBy(userInput: String?): List<String> {
        if (userInput == null) return emptyList()
        val words = searchWords(userInput)
        val byRegex = tools.values.filter { isDeferred(it.name) && it.loadsOn?.containsMatchIn(userInput) == true }.map { it.name }
        val byGroup = groups().filter { g -> g.keywords.any { stem(it.lowercase()) in words } }.flatMap { it.tools }
        return (byRegex + byGroup).distinct()
    }

    fun deferredNames(): List<String> = tools.keys.filter { isDeferred(it) }.sorted()

    /** Registers [ToolSearchTool] once there is a deferred tool and none registered yet. */
    @Synchronized
    fun registerToolSearchIfDeferred(): ToolRegistry {
        if (TOOL_SEARCH_NAME !in tools && deferredNames().isNotEmpty()) register(ToolSearchTool(this))
        return this
    }

    fun names(): List<String> = tools.keys.sorted()

    /**
     * A kept [ToolSearchTool] is rebound to the subset, so it never offers tools the subset lacks. `result_read` is
     * always kept: a long result in the subset's loop names it.
     */
    fun subset(names: List<String>): ToolRegistry {
        val filtered = ToolRegistry().also { it.holdBack(held) } // groups() only lists tools the subset has
        (names + RESULT_READ_NAME).forEach { name ->
            tools[name]?.let {
                filtered.register(when (it) {
                    is ToolSearchTool -> ToolSearchTool(filtered)
                    is dev.sophi.core.agent.SubagentTool -> it.over(filtered) // its subagents stay inside the subset
                    else -> it
                })
            }
        }
        return filtered
    }

    /**
     * The subset of [expectedTools] safe to auto-grant (bypass confirmation for) without ever
     * seeing the real call arguments — e.g. a model's self-declared `expected_tools` before any
     * actual tool call exists. A name is kept only if this registry's tool for it reports
     * [RiskLevel.SAFE] when probed with empty arguments (`"{}"`, standing in for "no real
     * arguments available yet").
     *
     * This makes the empty-args probe a real safety boundary: every [Tool.riskLevel] override
     * that can return a non-SAFE tier MUST fail closed (non-SAFE) when its arguments don't parse
     * — a tool that defaults to SAFE on unparseable input defeats this check, since `grants`
     * membership is trusted for every subsequent real call to that tool name, not re-validated
     * per call (see AgentLoop's grants handling). ScheduleTaskTool.riskLevel is the reference
     * example: it fails closed to DESTRUCTIVE, matching this contract.
     */
    fun safeGrantsFrom(expectedTools: List<String>?): Set<String> =
        expectedTools.orEmpty().filter { getOrNull(it)?.riskLevel("{}") == RiskLevel.SAFE }.toSet()

    /**
     * The worst (most restrictive) risk tier among [expectedTools], probed the same way
     * [safeGrantsFrom] does — empty arguments ("{}"), since no real call exists yet. Shared by
     * SubagentTool/DecomposeGoalTool to report their own risk level from a caller's self-declared
     * expected tools.
     */
    /** Every kind the named tools may have, probed with "{}" like [worstRiskAmong]; none named or one unknown = all kinds. */
    fun effectsAmong(expectedTools: List<String>?): Set<EffectKind> {
        if (expectedTools.isNullOrEmpty()) return EffectKind.entries.toSet()
        return expectedTools.flatMap { getOrNull(it)?.callEffects("{}") ?: EffectKind.entries }.toSet()
    }

    fun worstRiskAmong(expectedTools: List<String>?): RiskLevel {
        val tiers = expectedTools.orEmpty().mapNotNull { getOrNull(it)?.riskLevel("{}") }
        return when {
            RiskLevel.DESTRUCTIVE in tiers -> RiskLevel.DESTRUCTIVE
            RiskLevel.CAUTION in tiers -> RiskLevel.CAUTION
            else -> RiskLevel.SAFE
        }
    }
}
