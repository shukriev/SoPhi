package dev.sophi.memory.jane

import dev.sophi.store.arcade.ArcadeHost
import dev.sophi.store.arcade.SharedStore
import java.nio.file.Path

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

data class JanesPalaceConfig(
    val home: Path = DEFAULT_HOME,
    val halfLifeMs: Map<Room, Long> = mapOf(
        Room.EPISODES to 72 * HOUR,
        Room.TASKS to 7 * DAY,
        Room.ENTITIES to 90 * DAY,
        Room.KNOWLEDGE to 90 * DAY,
        Room.NARRATIVE to 365 * DAY
    ),
    // Salience weights (spec §7 + durability, 2026-10-02): rep, emph, nov, aff, rec, dur. Sum 1.
    // dur is heaviest: without it a neutral durable fact (job, colleague, convention) maxed at 0.25.
    val wRep: Double = 0.15, val wEmph: Double = 0.15, val wNov: Double = 0.10,
    val wAff: Double = 0.20, val wRec: Double = 0.10, val wDur: Double = 0.30,
    val significanceThreshold: Double = 0.35,
    // Retrieval betas (spec §6): semantic, decayed priority, profile resonance.
    val beta1: Double = 0.45, val beta2: Double = 0.35, val beta3: Double = 0.20,
    val directK: Int = 8,
    val injectionCap: Int = 15,
    val neighborsPerHit: Int = 2,
    val neighborWeight: Double = 0.6,
    val narrativeWeight: Double = 0.4,
    val narrativeDepth: Int = 3,
    val relevanceFloor: Double = 0.25,
    val sensitiveFloor: Double = 0.35,
    val restrictedFloor: Double = 0.55,
    // Per-query relative floor: a memory must also beat the query's median score over the store by this
    // margin. Fixed floors can't separate relevant from unrelated (nomic: unrelated median ~0.42).
    // Below baselineMinMemories the median says little, so only the fixed floors apply.
    val relevanceMargin: Double = 0.05,
    val sensitiveMargin: Double = 0.12,
    val baselineMinMemories: Int = 8,
    val mergeThreshold: Double = 0.92,
    val repetitionThreshold: Double = 0.80,
    val recentWindow: Int = 20,
    val strengthenRecalls: Int = 2,
    /** Minimum [SalienceSignals.rep] for a memory to be considered for [Consolidator.classifyPatterns]
     *  — repetition evidence a single-turn judgment can't have. 0.5 is the repetition midpoint;
     *  [repetitionThreshold]'s 0.80 is a much stricter bar for outright dedupe-merging. */
    val patternRepThreshold: Double = 0.5,
    /** FIFO cap on [dev.sophi.memory.jane.Memory.occurrences] -- bounds storage for a years-old
     *  daily habit. [dev.sophi.memory.jane.Consolidator.classifyHabits] only needs a representative
     *  recent sample, not every occurrence ever. */
    val habitMaxOccurrencesStored: Int = 200,
    /** Minimum sample size before a time pattern means anything. */
    val habitMinOccurrences: Int = 3,
    /** Fraction of occurrences that must cluster around one hour/day for
     *  [dev.sophi.memory.jane.Consolidator.classifyHabits] to tag a memory as habitual -- a clear
     *  majority, not just a plurality. */
    val habitConcentrationThreshold: Double = 0.6,
    /** How long an unresolved commitment keeps being surfaced/drafted by the daily rescue-style
     *  task before it stops nagging (ADR-035). It stays listable via [JanesPalace.browse] past
     *  this point — expiry only caps the nudge, it never claims the commitment was kept. */
    val commitmentExpiryMs: Long = 30 * DAY,
    val compressAgeMs: Long = 90 * DAY,
    val compressPriorityCeiling: Double = 0.1,
    val pruneFloor: Double = 0.02,
    /** One consolidation pass soft-deletes at most this many memories: merge absorptions, compress
     *  interiors and prunes share the budget, in run order. Purge doesn't count (it only finishes
     *  earlier soft-deletes). Bounds how much one bad pass can take away. */
    val maxDemotionsPerPass: Int = 25,
    /** A memory recalled within this window is never pruned, and a thread with such an interior
     *  member is not compressed. */
    val recallProtectMs: Long = 30 * DAY,
    // Outcome-driven worth (see MemoryWorth.kt): below worthMinEvidence total hits, a memory's
    // hitsPositive/hitsNegative ratio is withheld from judgment regardless of how lopsided it
    // looks -- too little evidence to trust. Boost/suppress multipliers are deliberately
    // asymmetric (1.2 vs 0.5): a bad memory should fade faster than a good one gets amplified.
    val worthMinEvidence: Int = 10,
    val worthHighThreshold: Double = 0.60,
    val worthLowThreshold: Double = 0.40,
    val worthBoostMultiplier: Double = 1.2,
    val worthSuppressMultiplier: Double = 0.5,
    val softDeleteGraceMs: Long = 30 * DAY,
    val consolidationIntervalMs: Long = 24 * HOUR,
    val recallTimeoutMs: Long = 2_000,
    val encoderModel: String? = null,
    val sessionModel: String? = null,
    val encoderMaxTokens: Int = 1024,
    val autoPurgeEnabled: Boolean = true,
    /** Logs every encoder-proposed memory and why it was stored, merged or dropped, so the write
     *  gate's selectivity is measurable at all — [MemoryWriter] is fire-and-forget, so a candidate
     *  the threshold rejects currently leaves no trace anywhere. Off by default: the log holds
     *  candidate text that was deliberately NOT stored, which for an ambient turn can be a
     *  bystander's words. */
    val encoderTelemetry: Boolean = false,
    /** The shared server root when the palace lives there (ADR-041 M6); null = embedded at [home]. */
    val sharedRoot: Path? = null,
    /** False: recall writes no last-recall.txt and no recall records. For a palace several people share
     *  (the household), where those would keep one person's question and session for the others to see. */
    val keepRecallTrail: Boolean = true,
    /** Put before recall and search queries, never before stored memories: an instruction-tuned embedder
     *  (e5-instruct) embeds a question differently from the text that answers it. Set by [forEmbedder]. */
    val queryPrefix: String = ""
) {
    companion object {
        val DEFAULT_HOME: Path = Path.of(System.getProperty("user.home"), ".sophi", "memory")

        /** Only the default home moves to the shared store (ADR-041 M6); any other home stays embedded. */
        fun sharedRootFor(home: Path): Path? = ArcadeHost.defaultRoot().takeIf { SharedStore.samePath(home, DEFAULT_HOME) }

        /** Only the literal string "false" disables purging -- unset, empty, or a typo all
         *  preserve today's default-on behavior. Deliberately the inverse of
         *  SOPHI_ORCHESTRATOR_ENABLED's fail-toward-off: that switch guards a brand-new
         *  capability; this one retrofits a switch onto behavior that already runs by default, so
         *  doing nothing must not silently change what every current install already does. */
        fun autoPurgeEnabledFromEnv(env: (String) -> String? = System::getenv): Boolean =
            env("SOPHI_MEMORY_AUTO_PURGE_ENABLED")?.lowercase() != "false"

        /** Fail-toward-off, unlike [autoPurgeEnabledFromEnv]: this is a brand-new capability that
         *  writes un-stored candidate text to disk, so doing nothing must leave it disabled. */
        fun encoderTelemetryFromEnv(env: (String) -> String? = System::getenv): Boolean =
            env("SOPHI_MEMORY_ENCODER_TELEMETRY")?.lowercase() == "true"
    }
}
