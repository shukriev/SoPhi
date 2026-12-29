package dev.sophi.schedule.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class ScheduledTask(
    val id: String = "task_" + UUID.randomUUID(),
    val name: String,
    val trigger: Trigger,
    val mode: TaskMode,
    val prompt: String,
    val toolGrants: Set<String> = emptySet(),
    /** Deny and ask rules this task's runs add to the user's; allow rules here are ignored, grants are [toolGrants]. */
    val rules: List<dev.sophi.core.permissions.PermissionRule> = emptyList(),
    val subagentType: String? = null,
    /** The agent profile (`~/.sophi/profiles/<name>.md`) runs are narrowed by; a missing profile fails the run. */
    val profile: String? = null,
    /**
     * The MCP servers (mcp.json names, so the accounts: `github-work` vs `github-personal`) chosen when the task was
     * made. A run sees only these servers' tools and fails, naming the server, if one is gone. Null = every server.
     */
    val mcpServers: Set<String>? = null,
    /**
     * Opt-in cumulative wall-clock cap: if the sum of this task's own run durations within the
     * trailing [wallClockWindowMs] already meets or exceeds this, the next run is skipped
     * (recorded as RunOutcome.Skipped) before any session is created or provider called. Null
     * (the default) means no budget — every existing task is unaffected.
     */
    val maxWallClockMsPerWindow: Long? = null,
    /** The trailing window [maxWallClockMsPerWindow] is measured over. Ignored when that's null. */
    val wallClockWindowMs: Long = 86_400_000L,
    /** An approved change plan to replay at trigger time, with no model run; [prompt] is then only its description. */
    val changePlanId: String? = null,
    /** A runbook to prepare at trigger time, with no model run; it always ends at a pending plan, never an approved one.
     *  For a task with no check; a check's runbook is [TaskMode.Check.runbook], and this one wins if both are set. */
    val runbook: dev.sophi.core.runbook.RunbookCall? = null,
    /** Working directory for a command check; null = the scheduler's. */
    val cwd: String? = null,
    /** Where a check's alerts go: hub, desktop, discord, telegram. */
    val alertVia: List<String> = listOf("hub"),
    /** Per-window caps on the model's tokens and dollars (checks' explanations); null = none. */
    val maxTokensPerWindow: Long? = null,
    val maxUsdPerWindow: Double? = null,
    /** Keep each model run's answer as a report (`sophi reports show <id>`); ignored by watches, checks, runbook tasks and plan replays. */
    val saveReport: Boolean = false,
    /** Held-back tools (tool_search) this task's last good run used; the next run starts with them loaded. */
    val loadedTools: List<String> = emptyList(),
    val enabled: Boolean = true,
    /** Why the engine paused this task (the same failure several runs in a row); null = not paused by the engine. */
    val pausedReason: String? = null,
    val lastRunAtMs: Long? = null,
    val nextRunAtMs: Long? = null,
    val iterationCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis()
)

/** Why this task can't run on a webhook, or null: a watch and a plan replay run no model, so the request body would be dropped. */
fun ScheduledTask.webhookConflict(): String? = when {
    trigger !is Trigger.Webhook -> null
    mode is TaskMode.Watch -> "a watch task can't have trigger_type=webhook: a watch only fetches its page and would drop the " +
        "request body. Use a recurring or goal task to act on the body"
    changePlanId != null -> "a scheduled plan replay can't have trigger_type=webhook: a replay runs no model and would drop the request body"
    else -> null
}
