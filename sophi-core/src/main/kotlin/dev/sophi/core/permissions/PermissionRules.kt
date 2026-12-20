package dev.sophi.core.permissions

import dev.sophi.core.tools.EffectKind
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText

@Serializable
enum class Effect {
    @SerialName("allow") ALLOW,
    @SerialName("ask") ASK,
    @SerialName("deny") DENY,
}

/**
 * [tool] is a glob over tool names; a null [pattern] matches every call of the tool. A [kind] rule matches only calls
 * that have that kind ([Tool.effects][dev.sophi.core.tools.Tool.effects]); an [unattended] rule only runs nobody watches.
 * [reason] is told to the model when the rule refuses a call (a flow step's deny list sets it).
 */
@Serializable
data class PermissionRule(
    val tool: String = "*",
    val pattern: String? = null,
    val effect: Effect,
    val kind: EffectKind? = null,
    val unattended: Boolean = false,
    val reason: String? = null,
)

/**
 * What a call touches, for matching: a bash part, a path, a URL. [allowable] = false: no allow rule may match it (R4).
 * [denyOnly]: only deny and ask rules see it (a bash part's [bashCommandCore]); allow and "always" ignore it.
 */
data class PermissionSubject(val text: String, val allowable: Boolean = true, val denyOnly: Boolean = false)

/** The rules of the outermost loop, so nested loops (subagents, plan steps) obey the same ones. */
class PermissionScope(val rules: PermissionRules) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PermissionScope>
}

class PermissionRulesException(val path: Path, message: String) : RuntimeException("$path: $message")

class PermissionRules(
    global: List<PermissionRule>,
    project: List<PermissionRule>,
    private val projectFile: Path?,
    private val trustFile: Path?,
    trusted: Set<PermissionRule>,
    /** The project file is the global file: its rules are global and "always" appends to it. */
    private val sameFile: Boolean = false,
) {
    private class Snapshot(
        val global: List<PermissionRule>,
        val project: List<PermissionRule>,
        val trusted: Set<PermissionRule>,
    ) {
        val active = global + project.filter { it.effect != Effect.ALLOW || it in trusted }
        val untrusted = project.filter { it.effect == Effect.ALLOW && it !in trusted }
    }

    @Volatile
    private var snap = Snapshot(global, project, trusted)

    /** Set by [tightened]: these rules are [base]'s plus [extra], and writes go to [base]. */
    private var base: PermissionRules? = null
    private var extra: List<PermissionRule> = emptyList()

    /** "Allow for this session": in memory only, never written, gone on restart. */
    @Volatile
    private var sessionAllows: List<PermissionRule> = emptyList()

    val global: List<PermissionRule> get() = base?.global ?: snap.global

    /** Rules in effect: global, project deny/ask, trusted project allow. */
    val active: List<PermissionRule> get() = base?.let { it.active + extra } ?: (snap.active + sessionAllows)

    /** Project allow rules not trusted yet (R2). */
    val untrusted: List<PermissionRule> get() = base?.untrusted ?: snap.untrusted

    /**
     * For a nested loop (a subagent, a scheduled task): these rules plus [more]'s deny and ask rules. [more]'s allow
     * rules are dropped, so an agent can tighten what it may do but never loosen it. Writes ("always", trust) go here.
     */
    fun tightened(more: List<PermissionRule>): PermissionRules {
        val strict = more.filter { it.effect != Effect.ALLOW }
        if (strict.isEmpty()) return this
        return PermissionRules(emptyList(), emptyList(), null, null, emptySet()).also { it.base = this; it.extra = strict }
    }

    private fun applies(r: PermissionRule, toolName: String, effects: Set<EffectKind>, unattended: Boolean) =
        globMatches(r.tool, toolName) && (r.kind == null || r.kind in effects) && (!r.unattended || unattended)

    /**
     * Null = no rule applies (the existing flow decides). [subjects] null = couldn't be computed (R3).
     * An empty list means "the tool has no subjects"; a subject-based tool with nothing to match passes null, never empty.
     * [effects]: what the call does (default: everything, failing closed); [unattended]: nobody is there to ask.
     */
    fun decide(
        toolName: String, subjects: List<PermissionSubject>?,
        effects: Set<EffectKind> = EffectKind.entries.toSet(), unattended: Boolean = false,
    ): Effect? {
        val rules = active.filter { applies(it, toolName, effects, unattended) }
        fun any(effect: Effect, applies: (PermissionRule) -> Boolean) = rules.any { it.effect == effect && applies(it) }
        if (subjects == null) {
            return when {
                any(Effect.DENY) { true } -> Effect.DENY
                any(Effect.ASK) { true } -> Effect.ASK
                else -> null
            }
        }
        if (subjects.isEmpty()) {
            val applies = { r: PermissionRule -> r.pattern == null || r.pattern == "*" }
            return Effect.entries.reversed().firstOrNull { any(it, applies) }
        }
        fun matches(r: PermissionRule, s: PermissionSubject) = r.pattern == null || globMatches(r.pattern, s.text)
        fun anyMatch(effect: Effect) = subjects.any { s -> any(effect) { matches(it, s) } }
        return when {
            anyMatch(Effect.DENY) -> Effect.DENY
            anyMatch(Effect.ASK) -> Effect.ASK
            subjects.filterNot { it.denyOnly }.all { s -> s.allowable && any(Effect.ALLOW) { matches(it, s) } } -> Effect.ALLOW
            else -> null
        }
    }

    /**
     * The kind rule behind an [effect] for this call, e.g. "network deny (unattended)", for a run's report; else the
     * [PermissionRule.reason] of a rule with that effect matching one of [subjects]; null = none.
     */
    fun why(effect: Effect, toolName: String, effects: Set<EffectKind>, unattended: Boolean, subjects: List<PermissionSubject>? = null): String? =
        active.firstOrNull { it.kind != null && it.effect == effect && applies(it, toolName, effects, unattended) }
            ?.let { "${it.kind!!.name.lowercase()} ${it.effect.name.lowercase()}${if (it.unattended) " (unattended)" else ""}" }
            ?: unreadable(effect, toolName, effects, unattended, subjects)
            ?: active.firstOrNull { r ->
                r.reason != null && r.effect == effect && applies(r, toolName, effects, unattended) &&
                    (r.pattern == null || subjects.orEmpty().any { globMatches(r.pattern, it.text) })
            }?.reason

    /** R3 refused a call only because its subjects couldn't be computed (no rule denies the whole tool): say so, and how to write it. */
    private fun unreadable(effect: Effect, toolName: String, effects: Set<EffectKind>, unattended: Boolean, subjects: List<PermissionSubject>?): String? {
        if (subjects != null || effect != Effect.DENY) return null
        val rules = active.filter { it.effect == Effect.DENY && applies(it, toolName, effects, unattended) }
        if (rules.isEmpty() || rules.any { it.pattern == null || it.pattern == "*" }) return null
        val by = rules.mapNotNull { it.reason }.distinct().joinToString("; ").ifEmpty { "a deny rule for $toolName" }
        return "the call couldn't be read to check it against the rules (in bash: a heredoc, \$'..', or a quoted, escaped or " +
            "\$VAR command word), so it is refused: $by. Write it plainly; put long text in a file first and pass the file"
    }

    /** Trusts every project allow rule now in the file; persists the trust file. */
    @Synchronized
    fun trustProject() {
        base?.let { it.trustProject(); return }
        val file = projectFile ?: return
        val trustPath = trustFile ?: return
        if (sameFile) return
        val current = snap
        val trusted = current.trusted + current.project.filter { it.effect == Effect.ALLOW }
        saveTrust(trustPath, file, trusted)
        snap = Snapshot(current.global, current.project, trusted)
    }

    /** "Always allow": appends [rules] to the project file (created if missing) and trusts them. */
    @Synchronized
    fun addProjectAllows(rules: List<PermissionRule>) {
        base?.let { it.addProjectAllows(rules); return }
        val file = projectFile ?: throw IllegalStateException("no project file")
        // ponytail: read-modify-write is not locked across processes; a concurrent Sophi can lose a rule, add a file lock if it matters
        val onDisk = readRules(file) + rules
        writeAtomic(file, json.encodeToString(ruleList, onDisk))
        val current = snap
        if (sameFile) {
            snap = Snapshot(onDisk, current.project, current.trusted)
            return
        }
        val trusted = current.trusted + rules
        saveTrust(trustFile ?: return, file, trusted)
        snap = Snapshot(current.global, onDisk, trusted)
    }

    /** "Allow for this session": [rules] apply until the process ends; nothing is written to disk. */
    @Synchronized
    fun addSessionAllows(rules: List<PermissionRule>) {
        base?.let { it.addSessionAllows(rules); return }
        sessionAllows = (sessionAllows + rules).distinct()
    }

    private fun saveTrust(trustPath: Path, file: Path, trusted: Set<PermissionRule>) {
        val all = readTrust(trustPath) + (key(file) to trusted.toList())
        writeAtomic(trustPath, json.encodeToString(trustMap, all))
    }

    companion object {
        private val json = Json { prettyPrint = true }
        private val ruleList = ListSerializer(PermissionRule.serializer())
        private val trustMap = MapSerializer(String.serializer(), ruleList)

        val EMPTY = PermissionRules(emptyList(), emptyList(), null, null, emptySet())

        /** Missing files = no rules. Malformed JSON, unknown effect or blank tool → PermissionRulesException (R5). */
        fun load(globalFile: Path, projectFile: Path, trustFile: Path): PermissionRules {
            val global = readRules(globalFile)
            if (projectFile.toAbsolutePath().normalize() == globalFile.toAbsolutePath().normalize()) {
                return PermissionRules(global, emptyList(), projectFile, trustFile, emptySet(), sameFile = true)
            }
            val trusted = readTrust(trustFile)[key(projectFile)].orEmpty().toSet()
            return PermissionRules(global, readRules(projectFile), projectFile, trustFile, trusted)
        }

        /** The rules "always allow" writes for these subjects: one exact rule per subject, a tool-wide rule
         *  when the tool has no subjects (empty list; subject-based tools pass null instead), or null when "always" can't be offered (subjects null, any not allowable). */
        fun alwaysAllowRules(toolName: String, subjects: List<PermissionSubject>?): List<PermissionRule>? {
            if (subjects == null || subjects.any { !it.allowable && !it.denyOnly }) return null
            val tool = globEscape(toolName)
            if (subjects.isEmpty()) return listOf(PermissionRule(tool, null, Effect.ALLOW))
            return subjects.filterNot { it.denyOnly }.map { it.text }.distinct().map { PermissionRule(tool, globEscape(it), Effect.ALLOW) }
        }

        /**
         * Project trust for a file that isn't permission rules (imported hooks): kept in the same trust file, keyed
         * by its path and pinned to its content, so an edit makes it untrusted again. Missing or unreadable = false.
         */
        fun contentTrusted(trustFile: Path, file: Path): Boolean {
            val hash = sha256(file) ?: return false
            return runCatching { readTrust(trustFile)[key(file)] }.getOrNull().orEmpty()
                .any { it.tool == CONTENT_TRUST && it.pattern == hash }
        }

        /** Trusts [file]'s current content; see [contentTrusted]. */
        @Synchronized
        fun trustContent(trustFile: Path, file: Path) {
            val hash = sha256(file) ?: throw PermissionRulesException(file, "missing")
            val all = readTrust(trustFile) + (key(file) to listOf(PermissionRule(CONTENT_TRUST, hash, Effect.ALLOW)))
            writeAtomic(trustFile, json.encodeToString(trustMap, all))
        }

        private const val CONTENT_TRUST = "content-sha256"

        private fun sha256(file: Path): String? = runCatching {
            java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }
        }.getOrNull()

        private fun key(projectFile: Path) = projectFile.toAbsolutePath().normalize().toString()

        private fun <T> parse(path: Path, block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw PermissionRulesException(path, e.message ?: "unreadable")
        } catch (e: IllegalArgumentException) { // SerializationException is one
            throw PermissionRulesException(path, e.message ?: "malformed")
        }

        private fun readRules(path: Path): List<PermissionRule> {
            if (!path.exists()) return emptyList()
            val rules = parse(path) { json.decodeFromString(ruleList, path.readText()) }
            if (rules.any { it.tool.isBlank() }) throw PermissionRulesException(path, "rule with a blank tool")
            return rules
        }

        private fun readTrust(path: Path): Map<String, List<PermissionRule>> {
            if (!path.exists()) return emptyMap()
            return parse(path) { json.decodeFromString(trustMap, path.readText()) }
        }

        // Stage to a temp file in the same directory, then atomically rename over the target.
        private fun writeAtomic(target: Path, content: String) {
            target.parent.createDirectories()
            val tmp = Files.createTempFile(target.parent, ".${target.fileName}", ".tmp")
            try {
                Files.writeString(tmp, content)
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (e: AtomicMoveNotSupportedException) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
        }
    }
}
