package dev.sophi.core.brief

import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BriefItem(val item: String, val value: String? = null, val how: String? = null)

@Serializable
data class BriefQuestion(val question: String, val options: List<String> = emptyList())

/** What SoPhi works out before acting on a task: the goal, what is known, what to find itself, what to ask. */
@Serializable
data class TaskBrief(
    val kind: String,
    val goal: String = "",
    val known: List<BriefItem> = emptyList(),
    val find: List<BriefItem> = emptyList(),
    val ask: List<BriefQuestion> = emptyList(),
    val notes: List<String> = emptyList(),
)

const val BRIEF_KEY = "_brief"
private val KINDS = setOf("chat", "task", "continue")
private val FENCE_END = Regex("</\\s*task_brief\\s*>", RegexOption.IGNORE_CASE)
private val briefJson = Json { ignoreUnknownKeys = true; isLenient = true }

fun TaskBrief.toJson(): String = briefJson.encodeToString(TaskBrief.serializer(), this)

/** "2026-12-26 19:17 Saturday, Europe/Sofia": the clock the brief and the turn read. */
fun briefNow(now: java.time.ZonedDateTime): String =
    now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm EEEE", java.util.Locale.ENGLISH)) + ", ${now.zone.id}"

/** The block the turn's model reads; empty sections are left out. [now] comes from the computer's clock, never the model. */
fun TaskBrief.render(now: String? = null): String = buildList {
    fun String.safe() = replace(FENCE_END) { "<\\/task_brief>" } // a lambda: in a replacement string `\` is an escape
    add("<task_brief>")
    now?.let { add("Now: $it. Anything earlier than this has already passed.") }
    if (goal.isNotBlank()) add("Goal: ${goal.safe()}")
    if (known.isNotEmpty()) add("Known: " + known.joinToString("; ") { "${it.item} ${it.value.orEmpty()}".trim().safe() })
    find.forEach { add(("Find yourself: ${it.item}" + (it.how?.let { h -> ". How: $h" } ?: "")).safe()) }
    notes.forEach { add("Note: ${it.safe()}") }
    add("Work through \"Find yourself\" with your tools before answering. Ask again only about something new.")
    add("</task_brief>")
}.joinToString("\n")

/** Lenient: strips a code fence, ignores unknown fields; null on garbage or an unknown kind. */
fun parseTaskBrief(reply: String): TaskBrief? {
    val body = reply.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    return runCatching { briefJson.decodeFromString(TaskBrief.serializer(), body) }.getOrNull()?.takeIf { it.kind in KINDS }
}

/** The newest USER entry's `_brief`, else the first entry's (what compaction carried over); null when none. */
fun currentBrief(entries: List<SessionEntry>): TaskBrief? =
    (entries.asReversed().asSequence().filter { it.role == EntryRole.USER }.plus(listOfNotNull(entries.firstOrNull())))
        .mapNotNull { e -> e.metadata[BRIEF_KEY]?.let { parseTaskBrief(it) } }
        .firstOrNull()
