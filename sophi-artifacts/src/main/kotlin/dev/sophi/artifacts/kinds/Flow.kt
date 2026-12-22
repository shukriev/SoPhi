package dev.sophi.artifacts.kinds

import dev.sophi.schedule.model.CronSchedules
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A process SoPhi runs step by step (Artifacts A5). BPMN is its file format (export/Bpmn.kt); this is its source. */
@Serializable
data class Flow(val name: String, val start: Start, val steps: List<Step>, val links: List<Link> = emptyList())

/** [type]: manual, timer ([cron]) or watch ([url]). */
@Serializable
data class Start(val type: String, val cron: String? = null, val url: String? = null)

/**
 * [type]: agent ([goal]), tool ([tool], [args]), user ([question], [choices]), exclusive, parallel, wait ([waitMinutes] or
 * [until], a local "HH:mm") or end. Agent and tool steps retry [retries] times (0-3), then go to [onError] or fail the run.
 * An agent step's [deny] list is refused in code during its turn, whatever the user's rules allow.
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
    val deny: List<Deny>? = null,
)

/** A call an agent step may not make: [tool] (a glob over tool names), only calls matching [pattern] when set (a bash command glob, like "git push*"). */
@Serializable
data class Deny(val tool: String, val pattern: String? = null)

/** From an exclusive gateway a link takes a [condition] (an expression), an [ask] (a yes/no question to the model) or is the [default]. */
@Serializable
data class Link(val from: String, val to: String, val condition: String? = null, val ask: String? = null, val default: Boolean = false)

val STEP_TYPES = listOf("agent", "tool", "user", "exclusive", "parallel", "wait", "end")
val START_TYPES = listOf("manual", "timer", "watch")
const val MAX_FLOW_STEPS = 100
private val STEP_ID = Regex("^[A-Za-z0-9_-]{1,40}$")
private val CLOCK = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")

/** An earlier step's value in a tool step's args: `${step.result}` or `${step.answer}`, filled in when the step runs. */
val STEP_VALUE = Regex("\\$\\{([A-Za-z0-9_-]{1,40})\\.(result|answer)}")
private val DOLLAR_BRACES = Regex("\\$\\{([^}]*)}")

/** A valid flow showing what models get wrong: run at once, branch only "if", save a step's own result, retry then tell. */
val FLOW_EXAMPLE = """{"name":"Morning","start":{"type":"timer","cron":"0 7 * * 1-5"},"steps":[
{"id":"both","type":"parallel","label":"At once"},{"id":"weather","type":"agent","label":"Weather","goal":"Get today's forecast"},
{"id":"cal","type":"agent","label":"Calendar","goal":"List today's meetings"},{"id":"join","type":"parallel","label":"Join"},
{"id":"judge","type":"agent","label":"Rain?","goal":"Say yes if it rains during a meeting, else no"},
{"id":"if_rain","type":"exclusive","label":"If rain"},
{"id":"ask","type":"user","label":"Umbrella","question":"Rain during a meeting. Remind you?","choices":["yes","no"]},
{"id":"save","type":"tool","label":"Save","tool":"write_file","args":{"path":"morning.txt","content":"${'$'}{judge.result}"},"retries":2,"onError":"tell"},
{"id":"tell","type":"user","label":"Failed","question":"Saving failed. Look at it?","choices":["ok"]},{"id":"done","type":"end","label":"Done"}],
"links":[{"from":"both","to":"weather"},{"from":"both","to":"cal"},{"from":"weather","to":"join"},{"from":"cal","to":"join"},
{"from":"join","to":"judge"},{"from":"judge","to":"if_rain"},{"from":"if_rain","to":"ask","condition":"${'$'}{judge.result} contains \"yes\""},
{"from":"if_rain","to":"save","default":true},{"from":"ask","to":"save"},{"from":"save","to":"done"},{"from":"tell","to":"done"}]}"""

const val FLOW_LOOP_RULE = "to go back and do a step again (a loop), link back to that earlier step; there is no loop tool or step"

const val CONDITION_HELP = "A condition uses ${'$'}{<step id>.result} or ${'$'}{<step id>.answer} for a value, puts text in double quotes, and the " +
    "operators == != < <= > >= contains matches and or not, e.g. ${'$'}{check.result} contains \"late\""

/** Every string inside [e], however deep. */
fun JsonElement.strings(): Sequence<String> = when (this) {
    is JsonPrimitive -> if (isString) sequenceOf(content) else emptySequence()
    is JsonArray -> asSequence().flatMap { it.strings() }
    is JsonObject -> values.asSequence().flatMap { it.strings() }
}

/** A pointed hint for the condition mistakes models make, or "". */
private fun conditionHint(c: String): String {
    Regex("(\\$\\{[^}]+})\\s+does\\s*n[o']t\\s+contains?\\s+(.+)").find(c)?.let { return " (write not (${it.groupValues[1]} contains ${it.groupValues[2].trim()}))" }
    Regex("(\\$\\{[^}]+})\\s+is\\s+(not\\s+)?(null|empty|none|blank)").find(c)?.let {
        return " (write ${it.groupValues[1]} ${if (it.groupValues[2].isEmpty()) "==" else "!="} \"\")"
    }
    Regex("\\$\\{step\\.([A-Za-z0-9_-]+)\\.(result|answer)}").find(c)?.let {
        return " (write ${'$'}{${it.groupValues[1]}.${it.groupValues[2]}}: the step's own id, without \"step.\")"
    }
    if ('\'' in c) return " (text goes in double quotes, not single ones)"
    return ""
}

/** Up to three tool names that look like [name]: one holds the other, or they share a word. */
private fun closeTools(name: String, tools: Collection<String>): List<String> {
    fun words(n: String) = n.lowercase().split('_', '-', '.').filter { it.length >= 3 }.toSet()
    val mine = words(name)
    return tools.filter { t -> t.contains(name, true) || name.contains(t, true) || words(t).any { it in mine } }.sorted().take(3)
}

private fun article(type: String) = if (type.firstOrNull() in setOf('a', 'e', 'i', 'o', 'u')) "an" else "a"

/** The step a run starts at: the one no link points to. Null unless there is exactly one. */
fun Flow.first(): Step? = roots().singleOrNull()

/** Steps nothing leads to: no link points at them and they handle no step's error. */
internal fun Flow.roots(): List<Step> = steps.filter { s -> links.none { it.to == s.id } && steps.none { it.onError == s.id } }

/** Every rule a flow breaks, in order; the caller caps the list. [toolNames]: when given, a tool step must name one of them. */
/**
 * For what the model writes: conditions on links out of a step that isn't exclusive get an exclusive step put in after
 * it (`<id>_if`), when the meaning is clear: exactly one of those links is plain, and it becomes the default.
 * Models kept doing this after three rounds of errors saying not to (flows eval runs 3-6).
 */
internal fun Flow.withGates(): Flow {
    var f = this
    for (s in steps) {
        if (s.type == "exclusive" || s.type == "parallel") continue
        val out = f.links.filter { it.from == s.id }
        val gated = out.filter { it.condition != null || it.ask != null }
        val plain = out.filter { it.condition == null && it.ask == null }
        if (gated.isEmpty() || plain.size != 1) continue
        val id = "${s.id}_if".take(40)
        if (f.steps.any { it.id == id }) continue
        val moved = gated.map { it.copy(from = id, default = false) } + plain.map { it.copy(from = id, default = true) }
        f = f.copy(steps = f.steps + Step(id, "exclusive", "If"), links = f.links - out.toSet() + Link(s.id, id) + moved)
    }
    return f
}

internal fun Flow.problems(toolNames: (() -> Collection<String>)? = null): List<String> = buildList {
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
            "tool" -> if (s.tool.isNullOrBlank()) add("$at: a tool step needs a tool") else toolNames?.invoke()?.let { names ->
                if (s.tool !in names) {
                    val close = closeTools(s.tool, names)
                    add("$at: there is no tool \"${s.tool}\"" + if (close.isEmpty()) "; use an agent step (goal) for it"
                        else " (close: ${close.joinToString()}); use one of them or an agent step (goal)")
                }
            }
            "user" -> if (s.question.isNullOrBlank()) add("$at: a user step needs a question")
            "wait" -> when {
                (s.waitMinutes == null) == (s.until == null) -> add("$at: a wait needs waitMinutes or until (one of them)")
                s.waitMinutes != null && s.waitMinutes !in 1..43_200 -> add("$at: waitMinutes must be 1-43200 (30 days)")
                s.until != null && !CLOCK.matches(s.until) -> add("$at: until \"${s.until}\" must be a time like 09:30")
            }
            in STEP_TYPES -> {}
            else -> add("$at: type \"${s.type}\" must be one of ${STEP_TYPES.joinToString()}")
        }
        if (s.type == "tool") s.args?.strings()?.flatMap { DOLLAR_BRACES.findAll(it) }?.map { it.value to it.groupValues[1] }?.distinct()?.forEach { (whole, inner) ->
            val id = inner.substringBefore('.')
            when {
                STEP_VALUE.matches(whole) -> if (steps.none { it.id == id }) {
                    add("$at: args use $whole, but there is no step \"$id\" (steps: ${steps.take(20).joinToString { it.id }})")
                }
                steps.any { it.id == id } -> add("$at: write ${'$'}{$id.result} (or ${'$'}{$id.answer}), not $whole")
                // Upper case is a shell variable (${'$'}{HOME}); a lower-case name is a value the model expected filled in.
                inner.any { it.isLowerCase() } -> add("$at: args use $whole, which nothing fills in; use an earlier step's " +
                    "${'$'}{<step id>.result} or ${'$'}{<step id>.answer} (steps: ${steps.take(20).joinToString { it.id }})")
            }
        }
        if (s.deny != null && s.type != "agent") add("$at: only agent steps take a deny list")
        if (s.deny.orEmpty().any { it.tool.isBlank() }) add("$at: a deny entry needs a tool")
        if (s.retries !in 0..3) add("$at: retries must be 0-3")
        if (s.onError != null && steps.none { it.id == s.onError }) add("$at: onError \"${s.onError}\" names no step: add " +
            "{\"id\":\"${s.onError}\",\"type\":\"user\",\"label\":\"Failed\",\"question\":\"${s.label} failed. Look at it?\",\"choices\":[\"ok\"]} " +
            "with a link from it to an end step, or drop onError")
    }
    val byId = steps.associateBy { it.id }
    var badCondition = false
    for (l in links) {
        for (end in listOf(l.from, l.to)) if (end !in byId) add("link ${l.from} -> ${l.to}: step \"$end\" does not exist" +
            if (end == "start") ". \"start\" is the flow's start, not a step: the first step is the one no link leads to" else "")
        val gated = l.condition != null || l.ask != null || l.default
        val from = byId[l.from]
        if (gated && from != null && from.type != "exclusive") {
            add("link ${l.from} -> ${l.to}: only an exclusive step branches, and \"${l.from}\" is ${article(from.type)} ${from.type} step. " +
                "Add an exclusive step after \"${l.from}\" (link ${l.from} -> it) and put the conditions on its links, one of them default")
        }
        l.condition?.let { c ->
            Expr.parse(c).fold(
                onSuccess = { n ->
                    Expr.vars(n).filter { it !in byId }.forEach { add("link ${l.from} -> ${l.to}: condition reads step \"$it\", which does not exist") }
                    Expr.bareTexts(n).forEach { t ->
                        add("link ${l.from} -> ${l.to}: \"$t\" on its own is always true; write ${Expr.firstVar(n) ?: "${'$'}{<step id>.result}"} contains \"$t\"")
                    }
                    if (from?.type == "exclusive" && l.from in Expr.vars(n)) {
                        val before = links.firstOrNull { it.to == l.from }?.from ?: "<the step before it>"
                        add("link ${l.from} -> ${l.to}: an exclusive step has no result of its own; read the step before it, e.g. ${'$'}{$before.result}" +
                            " (to act when a step fails, give that step retries and onError instead)")
                    }
                },
                onFailure = { badCondition = true; add("link ${l.from} -> ${l.to}: condition ${it.message}${conditionHint(c)}") },
            )
        }
    }
    if (badCondition) add(CONDITION_HELP)
    if (steps.none { it.type == "end" }) add("a flow needs at least one end step: add {\"id\":\"done\",\"type\":\"end\",\"label\":\"Done\"} and link the last steps to it")
    val out = links.groupBy { it.from }
    val into = links.groupBy { it.to }
    for (s in steps) {
        val at = "step \"${s.id}\""
        val o = out[s.id].orEmpty()
        val i = into[s.id].orEmpty()
        if (s.type == "end" && o.isNotEmpty()) add("$at: an end step has no links out")
        if (s.type != "end" && o.isEmpty()) add("$at: no link leads on from it")
        if (s.type == "exclusive" && o.isNotEmpty()) {
            if (o.size < 2) add("$at: an exclusive gateway needs 2 or more links out; add a default link to where it goes otherwise, " +
                "e.g. {\"from\":\"${s.id}\",\"to\":\"${steps.firstOrNull { it.type == "end" }?.id ?: "done"}\",\"default\":true}")
            if (o.count { it.default } != 1) add("$at: an exclusive gateway needs exactly one default link")
            o.filter { !it.default && it.condition == null && it.ask == null }.forEach { add("link ${it.from} -> ${it.to}: needs a condition or ask") }
        }
        if (s.type in setOf("agent", "tool", "user", "wait") && o.size > 1) add("$at: ${article(s.type)} ${s.type} step goes on by one link " +
            "(it has ${o.size}); to run steps at the same time use a parallel step, to branch an exclusive step; a failure goes to onError by itself")
        if (s.type == "parallel" && o.size < 2 && i.size < 2) add("$at: a parallel gateway splits (2+ links out) or joins (2+ links in)")
    }
    val roots = roots()
    if (steps.isNotEmpty() && roots.size != 1) {
        add("a flow needs exactly one first step (one nothing leads to), found ${roots.size}" +
            if (roots.isEmpty()) " (a loop back to the start needs a step before it)" else ": " + roots.take(5).joinToString { "\"${it.id}\"" } +
                ". To start steps at the same time, make the first step {\"id\":\"both\",\"type\":\"parallel\"} with a link to each")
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
