package dev.sophi.core.audit

import dev.sophi.core.privacy.auditPiiLabel
import dev.sophi.core.privacy.maskPersonalData
import dev.sophi.core.privacy.maskPersonalJson
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import kotlinx.serialization.Serializable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * One tool call, as written to the audit log. `args` and `result` are already redacted and truncated.
 * `decision` is `allowed`, `denied` or `held` (recorded into a plan, not run); `outcome` is `ok`, `error`, `denied`,
 * `recorded`, `unfilled` (a runbook step whose {{sN}} reference had no value; nothing ran) or `cancelled` (stopped mid-run, `result` empty).
 */
@Serializable
data class AuditEntry(
    val v: Int = 2,
    val ts: Long,
    val actor: String,
    val tenant: String? = null,
    val session: String,
    val tool: String,
    val risk: RiskLevel,
    val args: String,
    val decision: String,
    val rule: String,
    val outcome: String,
    val result: String,
    val durationMs: Long,
    /** The plan step this call belongs to, `<plan id>#<n>`; null outside plans. */
    val plan: String? = null,
    /** The guardian's verdict on this call, `allow|ask|deny: <reason>`, redacted; null = not reviewed. */
    val guardian: String? = null,
    /** The read check's verdict on this result, `<mode> <clean|flag|failed>[ cached]: <reason>`, redacted; null = not judged. */
    val readCheck: String? = null,
    /** How long the read check took; 0 on a cache hit. */
    val readCheckMs: Long? = null,
    /** The id result_read pages this call's whole result by (`r7`); null = the model saw all of it. */
    val resultId: String? = null,
    /** What the call does (`writes`, `process`, `network`); empty = reads local state only. */
    val effects: List<String> = emptyList(),
)

/** Where audit entries go. sophi-enterprise implements this for retention and export. Must not throw for ordinary failures. */
fun interface AuditSink {
    fun record(entry: AuditEntry)
}

const val LOCAL_ACTOR = "local"

/** Who a turn acts for. Absent = LOCAL_ACTOR, no tenant. The auth hook sets it. */
class ActorContext(val actorId: String, val tenantId: String? = null) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActorContext>
}

// ponytail: each string is redacted on its first 20k chars and a cut window loses its last ~200 chars plus the token
// run there (see redactWindowed), so a long value shows less than it could; widen the window if that ever matters.
private const val REDACT_WINDOW = 20_000

/**
 * The one way to build an entry: [result], and each string in [argumentsJson] (parsed whole, so secret keys always
 * go), is redacted on a window far longer than any secret pattern match, then truncated, so a cut never leaves half a secret.
 * Personal data (email, phone, IBAN, card, national IDs) is then masked as `[PII:<type>]`.
 * If redaction itself throws, that field is "[unredactable]" and the entry is still written. `decision` follows from [outcome].
 */
fun auditEntry(
    actor: String, tenant: String?, session: String, tool: String, risk: RiskLevel, argumentsJson: String,
    rule: String, outcome: String, result: String, start: Long, plan: String? = null, guardian: String? = null,
    readCheck: String? = null, readCheckMs: Long? = null, resultId: String? = null, effects: Set<EffectKind> = emptySet(),
) = AuditEntry(
    ts = start,
    actor = actor,
    tenant = tenant,
    session = session,
    tool = tool,
    risk = risk,
    args = runCatching { maskPersonalJson(redactArguments(argumentsJson, REDACT_WINDOW, budget = 4000, work = 5 * REDACT_WINDOW), ::auditPiiLabel).take(4000) }.getOrDefault(UNREDACTABLE),
    decision = when (outcome) { "denied" -> "denied"; "recorded" -> "held"; else -> "allowed" },
    rule = rule,
    outcome = outcome,
    result = runCatching { pii(redactWindowed(result, REDACT_WINDOW)).take(500) }.getOrDefault(UNREDACTABLE),
    durationMs = System.currentTimeMillis() - start,
    plan = plan,
    guardian = guardian?.let { runCatching { pii(redactWindowed(it, REDACT_WINDOW)).take(300) }.getOrDefault(UNREDACTABLE) },
    readCheck = readCheck?.let { runCatching { pii(redactWindowed(it, REDACT_WINDOW)).take(300) }.getOrDefault(UNREDACTABLE) },
    readCheckMs = readCheckMs,
    resultId = resultId,
    effects = effects.sorted().map { it.name.lowercase() },
)

private fun pii(text: String) = maskPersonalData(text, ::auditPiiLabel)

/** Builds and records an entry; anything thrown on the way, Errors included (a regex overflow), drops only this entry. */
fun AuditSink.recordQuietly(entry: () -> AuditEntry) {
    runCatching { record(entry()) }
}
