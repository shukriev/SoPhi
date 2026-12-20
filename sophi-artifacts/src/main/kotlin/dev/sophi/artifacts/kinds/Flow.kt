package dev.sophi.artifacts.kinds

import dev.sophi.schedule.model.CronSchedules
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** A process SoPhi runs step by step (Artifacts A5). BPMN is its file format (export/Bpmn.kt); this is its source. */
@Serializable
data class Flow(val name: String, val start: Start, val steps: List<Step>, val links: List<Link> = emptyList())

/** [type]: manual, timer ([cron]) or watch ([url]). */
@Serializable
data class Start(val type: String, val cron: String? = null, val url: String? = null)

/**
 * [type]: agent ([goal]), tool ([tool], [args]), user ([question], [choices]), exclusive, parallel, wait ([waitMinutes] or
 * [until], a local "HH:mm") or end. Agent and tool steps retry [retries] times (0-3), then go to [onError] or fail the run.
 */
@Serializable
data class Step(
    val id: String,
    val type: String,
    val label: String,
    val goal: String? = null,
    val tool: String? = null,
    val args: JsonObject? = null,
    val question: String? = null,
    val choices: List<String>? = null,
    val waitMinutes: Int? = null,
    val until: String? = null,
    val retries: Int = 0,
    val onError: String? = null,
)

/** From an exclusive gateway a link takes a [condition] (an expression), an [ask] (a yes/no question to the model) or is the [default]. */
@Serializable
data class Link(val from: String, val to: String, val condition: String? = null, val ask: String? = null, val default: Boolean = false)

val STEP_TYPES = listOf("agent", "tool", "user", "exclusive", "parallel", "wait", "end")
val START_TYPES = listOf("manual", "timer", "watch")
const val MAX_FLOW_STEPS = 100
private val STEP_ID = Regex("^[A-Za-z0-9_-]{1,40}$")
private val CLOCK = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")

/** The step a run starts at: the one no link points to. Null unless there is exactly one. */
fun Flow.first(): Step? = roots().singleOrNull()

/** Steps nothing leads to: no link points at them and they handle no step's error. */
internal fun Flow.roots(): List<Step> = steps.filter { s -> links.none { it.to == s.id } && steps.none { it.onError == s.id } }

/** Every rule a flow breaks, in order; the caller caps the list. */
internal fun Flow.problems(): List<String> = buildList {
    if (name.isBlank() || name.length > 200) add("name must be 1-200 characters")
    when (start.type) {
        "manual" -> {}
        "timer" -> {
            val cron = start.cron
            val bad = if (cron.isNullOrBlank()) "is missing" else CronSchedules.validate(cron)
            if (bad != null) add("start: cron ${if (cron.isNullOrBlank()) bad else "\"$cron\" is not a 5-field cron: $bad"}")
        }
        "watch" -> if (start.url?.let { Regex("^https?://\\S+$").matches(it) } != true) add("start: url must be an http(s) address")
        else -> add("start: type \"${start.type}\" must be one of ${START_TYPES.joinToString()}")
    }
    if (steps.size !in 1..MAX_FLOW_STEPS) add("a flow needs 1 to $MAX_FLOW_STEPS steps (got ${steps.size})")
    val seen = HashSet<String>()
    for (s in steps) {
        val at = "step \"${s.id}\""
        if (!STEP_ID.matches(s.id)) add("$at: id must be 1-40 letters, digits, _ or -")
        if (!seen.add(s.id)) add("$at: id is used twice")
        if (s.label.length !in 1..200) add("$at: label must be 1-200 characters")
        when (s.type) {
            "agent" -> if (s.goal.isNullOrBlank()) add("$at: an agent step needs a goal")
            "tool" -> if (s.tool.isNullOrBlank()) add("$at: a tool step needs a tool")
            "user" -> if (s.question.isNullOrBlank()) add("$at: a user step needs a question")
            "wait" -> when {
                (s.waitMinutes == null) == (s.until == null) -> add("$at: a wait needs waitMinutes or until (one of them)")
                s.waitMinutes != null && s.waitMinutes !in 1..43_200 -> add("$at: waitMinutes must be 1-43200 (30 days)")
                s.until != null && !CLOCK.matches(s.until) -> add("$at: until \"${s.until}\" must be a time like 09:30")
            }
            in STEP_TYPES -> {}
            else -> add("$at: type \"${s.type}\" must be one of ${STEP_TYPES.joinToString()}")
        }
        if (s.retries !in 0..3) add("$at: retries must be 0-3")
        if (s.onError != null && steps.none { it.id == s.onError }) add("$at: onError \"${s.onError}\" does not exist")
    }
    val byId = steps.associateBy { it.id }
    for (l in links) {
        for (end in listOf(l.from, l.to)) if (end !in byId) add("link ${l.from} -> ${l.to}: step \"$end\" does not exist")
        val gated = l.condition != null || l.ask != null || l.default
        if (gated && byId[l.from]?.type != "exclusive") add("link ${l.from} -> ${l.to}: only links from an exclusive gateway take a condition, ask or default")
        l.condition?.let { c ->
            Expr.parse(c).fold(
                onSuccess = { n -> Expr.vars(n).filter { it !in byId }.forEach { add("link ${l.from} -> ${l.to}: condition reads step \"$it\", which does not exist") } },
                onFailure = { add("link ${l.from} -> ${l.to}: condition ${it.message}") },
            )
        }
    }
    if (steps.none { it.type == "end" }) add("a flow needs at least one end step")
    val out = links.groupBy { it.from }
    val into = links.groupBy { it.to }
    for (s in steps) {
        val at = "step \"${s.id}\""
        val o = out[s.id].orEmpty()
        val i = into[s.id].orEmpty()
        if (s.type == "end" && o.isNotEmpty()) add("$at: an end step has no links out")
        if (s.type != "end" && o.isEmpty()) add("$at: no link leads on from it")
        if (s.type == "exclusive" && o.isNotEmpty()) {
            if (o.size < 2) add("$at: an exclusive gateway needs 2 or more links out")
            if (o.count { it.default } != 1) add("$at: an exclusive gateway needs exactly one default link")
            o.filter { !it.default && it.condition == null && it.ask == null }.forEach { add("link ${it.from} -> ${it.to}: needs a condition or ask") }
        }
        if (s.type == "parallel" && o.size < 2 && i.size < 2) add("$at: a parallel gateway splits (2+ links out) or joins (2+ links in)")
    }
    val roots = roots()
    if (steps.isNotEmpty() && roots.size != 1) {
        add("a flow needs exactly one first step (one nothing leads to), found ${roots.size}" +
            if (roots.isEmpty()) " (a loop back to the start needs a step before it)" else ": " + roots.take(5).joinToString { "\"${it.id}\"" })
    }
    val first = roots.singleOrNull()
    if (first != null) {
        // onError targets are reached too: a step's error handler.
        val next = steps.associate { s -> s.id to (out[s.id].orEmpty().map { it.to } + listOfNotNull(s.onError)) }
        val reached = mutableSetOf(first.id)
        val todo = ArrayDeque(listOf(first.id))
        while (todo.isNotEmpty()) next[todo.removeFirst()].orEmpty().forEach { if (reached.add(it)) todo += it }
        steps.filter { it.id !in reached }.forEach { add("step \"${it.id}\": not reachable from the first step \"${first.id}\"") }
    }
    // Every cycle must pass an exclusive gateway: drop the gateways and what's left has to be acyclic.
    val plain = links.filter { byId[it.from]?.type != "exclusive" && byId[it.to]?.type != "exclusive" }.groupBy({ it.from }, { it.to })
    val state = HashMap<String, Int>() // 1 on the path, 2 done
    fun loopAt(id: String): String? {
        state[id] = 1
        for (n in plain[id].orEmpty()) {
            if (state[n] == 1) return n
            if (state[n] == null) loopAt(n)?.let { return it }
        }
        state[id] = 2
        return null
    }
    steps.firstNotNullOfOrNull { if (state[it.id] == null) loopAt(it.id) else null }?.let {
        add("step \"$it\" is on a loop with no exclusive gateway: add one with a way out")
    }
}
