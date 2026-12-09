package dev.sophi.core.agent

/** Completion tokens per turn unless configured: the CLI's `--max-tokens` default, and the RISK and SKILL_SECURITY specs' budget. */
const val DEFAULT_MAX_TOKENS = 4096

data class AgentConfig(
    val model: String,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val temperature: Double = 0.7,
    val systemPrompt: String? = null,
    // A sanity ceiling, not the primary bound: context usage + mid-loop compaction in AgentLoop
    // is what actually bounds a turn. Hitting this stops the turn gracefully (work is saved).
    val maxToolRounds: Int = 200,
    val maxBranchLength: Int = 50
)
