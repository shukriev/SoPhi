package dev.sophi.core.session

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * What the model calls under it are for, as the usage ledger records them. Absent = `chat`. Set where a
 * scheduled run (`ScheduleEngine`) or a subagent's turn (`SubagentTool`) starts; the innermost one wins.
 */
class UsageSource private constructor(val name: String) : AbstractCoroutineContextElement(UsageSource) {
    companion object Key : CoroutineContext.Key<UsageSource> {
        val SCHEDULE = UsageSource("schedule")
        val SUBAGENT = UsageSource("subagent")
        fun of(context: CoroutineContext): String = context[UsageSource]?.name ?: "chat"
    }
}
