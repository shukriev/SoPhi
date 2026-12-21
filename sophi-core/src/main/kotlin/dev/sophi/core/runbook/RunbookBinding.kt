package dev.sophi.core.runbook

import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PLAN_READ_CAP
import dev.sophi.core.dryrun.PLAN_TOOL_SERVER_SEPARATOR
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.dryrun.PlanRead
import dev.sophi.core.dryrun.PlanRecorder
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.dryrun.approvedSteps
import dev.sophi.core.permissions.Effect
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.callEffects
import dev.sophi.core.tools.isToolError
import dev.sophi.core.tools.oneLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.EmptyCoroutineContext

open class BindingFailure(message: String) : Exception(message)

/** Trim both; an input with exactly one '@' and text on both sides compares ignoring case, anything else exactly. */
fun inputMatches(input: String, value: String): Boolean {
    val i = input.trim()
    val v = value.trim()
    val at = i.indexOf('@')
    val email = at > 0 && at < i.length - 1 && i.indexOf('@', at + 1) < 0
    return if (email) i.equals(v, ignoreCase = true) else i == v
}

/**
 * Fills {{p}} and {{rN.path}} in [args]; leaves {{sN…}} as text. [reads] = read id → raw result text.
 * [replayed] = the args are stored in a plan and replayed later (a change step): then no inserted value or join of
 * text may form `{{`, and a lookup step (`replayed = false`) inserts verbatim.
 */
fun bindArgs(args: JsonObject, params: Map<String, String>, reads: Map<String, String>, replayed: Boolean = true): JsonObject =
    fill(args, replayed) { expr ->
        if (ROOT.matchEntire(expr)?.groupValues?.get(1)?.get(0) == 's') keepForReplay(expr, params, replayed)
        else eval(expr, params, 'r') { root -> reads[root] ?: throw BindingFailure("no result for $root") }
            ?.also { if (replayed && "{{" in it.toString()) throw refuse(expr) }
    } as JsonObject

private fun refuse(what: String) =
    BindingFailure("$what contains {{ … }}, which a runbook would read as a placeholder")

/** A {{sN…}} left for replay: each [field=p] becomes the literal [field="<value>"], so the approved plan carries the value. */
private fun keepForReplay(expr: String, params: Map<String, String>, replayed: Boolean): JsonElement {
    val m = ROOT.matchEntire(expr)!!
    val (root, rest) = m.destructured
    if (root.drop(1).toIntOrNull() == null || !PATH.matches(rest)) throw BindingFailure("can't read placeholder {{$expr}}")
    return JsonPrimitive("{{" + root + SEGMENT.replace(rest) { seg ->
        if (seg.groupValues[4].isEmpty()) seg.value
        else {
            val v = params[seg.groupValues[4]] ?: throw BindingFailure("no value for input ${seg.groupValues[4]}")
            if (replayed && "{{" in v) throw refuse(seg.groupValues[4])
            // braces escaped so the value can't end the placeholder at replay
            "[${seg.groupValues[3]}=" + JsonPrimitive(v).toString().replace("{", "\\u007b").replace("}", "\\u007d") + "]"
        }
    } + "}}")
}

/** A step result that isn't there, isn't JSON or lacks the key: replay says only "gave no <path>". */
private class Absent(message: String) : BindingFailure(message)

/** Replay: fills {{sN.path}} from step N's result (JSON). [results] = step n → result text of steps that ran ok. */
fun fillStepRefs(argsJson: String, results: Map<Int, String>): String {
    val tree = fill(Json.parseToJsonElement(argsJson), guard = false) { expr ->
        val m = ROOT.matchEntire(expr)
        if (m == null || m.groupValues[1][0] != 's') return@fill eval(expr, emptyMap(), 's') { "" }
        val n = m.groupValues[1].drop(1).toIntOrNull() ?: throw BindingFailure("can't read placeholder {{$expr}}")
        try {
            eval(expr, emptyMap(), 's') { results[n] ?: throw Absent("no result") }
        } catch (e: BindingFailure) {
            val path = m.groupValues[2].removePrefix(".").ifEmpty { "result" }
            throw BindingFailure("step $n gave no $path" + if (e is Absent) "" else " (${e.message})")
        }
    }
    return Json.encodeToString(JsonElement.serializer(), tree)
}

private val PLACEHOLDER = Regex("""\{\{\s*([^{}]+?)\s*\}\}""")
private val ROOT = Regex("""(?s)^([rs]\d+)((?:[.\[].*)?)$""")
private val INPUT = Regex("""^[A-Za-z_][A-Za-z0-9_-]*$""")
private val SEGMENT = Regex("""\.([A-Za-z0-9_-]+)|\[(\d+)]|\[([A-Za-z0-9_-]+)=([A-Za-z_][A-Za-z0-9_-]*)]|\[([A-Za-z0-9_-]+)=("(?:[^"\\]|\\.)*")]""")

private val PATH = Regex("(?:${SEGMENT.pattern})*")

/** Walks strings only (keys stay), one regex pass per string so inserted text is never scanned again. */
private fun fill(e: JsonElement, guard: Boolean, value: (String) -> JsonElement?): JsonElement = when {
    e is JsonObject -> JsonObject(e.mapValues { fill(it.value, guard, value) })
    e is JsonArray -> JsonArray(e.map { fill(it, guard, value) })
    e is JsonPrimitive && e.isString -> {
        val s = e.content
        val whole = PLACEHOLDER.matchEntire(s)
        if (whole != null) value(whole.groupValues[1]) ?: e
        else {
            var kept = 0
            val out = PLACEHOLDER.replace(s) { m ->
                value(m.groupValues[1])?.let { v ->
                    if (v is JsonPrimitive) v.content.also { if (guard && it.startsWith("{{")) kept++ }
                    else throw BindingFailure("placeholder ${m.value} is not text")
                } ?: m.value
            }
            // every `{{` left must be a kept {{sN…}}: a join of text next to a value must not form a new one
            if (guard && (out.split("{{").size - 1) != kept) throw refuse("\"$s\"")
            JsonPrimitive(out)
        }
    }
    else -> e
}

/** The value of one placeholder, or null when it belongs to the other pass ([kind] is 'r' or 's'). */
private fun eval(expr: String, params: Map<String, String>, kind: Char, source: (String) -> String): JsonElement? {
    val m = ROOT.matchEntire(expr)
    if (m == null) {
        if (!INPUT.matches(expr)) throw BindingFailure("can't read placeholder {{$expr}}")
        return if (kind == 'r') JsonPrimitive(params[expr] ?: throw BindingFailure("no value for input $expr")) else null
    }
    val (root, rest) = m.destructured
    if (root[0] != kind) return null
    if (!PATH.matches(rest)) throw BindingFailure("can't read placeholder {{$expr}}")
    val text = source(root)
    if (rest.isEmpty()) return JsonPrimitive(text)
    var cur: JsonElement = try { Json.parseToJsonElement(text) } catch (_: Exception) {
        throw Absent("$root is not JSON")
    }
    var pos = 0
    while (pos < rest.length) {
        val s = SEGMENT.matchAt(rest, pos)!!
        pos = s.range.last + 1
        val (key, idx, pfield, param, lfield, lit) = s.destructured
        val field = pfield.ifEmpty { lfield }
        cur = when {
            key.isNotEmpty() -> (cur as? JsonObject)?.get(key) ?: throw Absent("$root has no $key")
            idx.isNotEmpty() -> (cur as? JsonArray)?.getOrNull(idx.toIntOrNull() ?: -1) ?: throw Absent("$root has no [$idx]")
            else -> {
                val want = if (lfield.isNotEmpty()) (Json.parseToJsonElement(lit) as JsonPrimitive).content
                    else params[param] ?: throw BindingFailure("no value for input $param")
                val hits = (cur as? JsonArray ?: throw BindingFailure("$root is not a list")).filter { el ->
                    ((el as? JsonObject)?.get(field) as? JsonPrimitive)?.let { inputMatches(want, it.content) } == true
                }
                when (hits.size) {
                    1 -> hits[0]
                    0 -> throw BindingFailure("no match for $field = $want in $root")
                    else -> throw BindingFailure("${hits.size} matches for $field = $want in $root")
                }
            }
        }
    }
    return cur
}

/** One line of the save report: [source] is `input name`, `r1 [name=name].id`, `s1 .id` or `= acme (fixed)`. */
data class Binding(val step: Int, val arg: String, val source: String)

sealed interface SaveResult {
    data class Saved(val runbook: Runbook, val bindings: List<Binding>, val notes: List<String>) : SaveResult
    data class Refused(val why: String) : SaveResult
}

/** The save report: every string and number argument of every change, and where it comes from. */
fun bindingsOf(runbook: Runbook): List<Binding> = buildList {
    runbook.steps.forEachIndexed { i, st -> leaves(st.args, "") { arg, v ->
        val found = PLACEHOLDER.findAll(v.content).map { it.groupValues[1] }.toList()
        if (found.isEmpty()) add(Binding(i + 1, arg, "= ${v.content} (fixed)"))
        else found.forEach { e -> add(Binding(i + 1, arg, ROOT.matchEntire(e)?.let { "${it.groupValues[1]} ${it.groupValues[2]}" } ?: "input $e")) }
    } }
}

private fun leaves(e: JsonElement, at: String, f: (String, JsonPrimitive) -> Unit) {
    when {
        e is JsonObject -> e.forEach { (k, v) -> leaves(v, if (at.isEmpty()) k else "$at.$k", f) }
        e is JsonArray -> e.forEachIndexed { i, v -> leaves(v, "$at[$i]", f) }
        e is JsonPrimitive && searchable(e) -> f(at, e)
    }
}

private fun searchable(p: JsonPrimitive) = p !is JsonNull && p.content.isNotEmpty() && (p.isString || p.content.toDoubleOrNull() != null)

private class Refuse(message: String) : Exception(message)

private sealed interface Seg
private data class Key(val name: String) : Seg
private data class Idx(val i: Int, val list: JsonArray) : Seg

/** A lookup result or a change result. [ref] is `r<old position>` or `s<step>`; [readIdx] is the read's position. */
private class Src(val ref: String, val text: String, val readIdx: Int?, val cut: Boolean) {
    /** Only an object or a list is searched; a bare number or string result counts as text, for reads and steps alike. */
    val json: JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrNull()?.takeIf { it is JsonObject || it is JsonArray }
}

private val NAME_SEG = Regex("[A-Za-z0-9_-]+")
private val LOOKUP_ID = Regex("[rs]\\d+")

private fun paths(e: JsonElement, target: JsonPrimitive, cur: List<Seg>, out: MutableList<List<Seg>>) {
    when (e) {
        is JsonObject -> e.forEach { (k, v) -> paths(v, target, cur + Key(k), out) }
        is JsonArray -> e.forEachIndexed { i, v -> paths(v, target, cur + Idx(i, e), out) }
        is JsonNull -> {}
        is JsonPrimitive -> if (e.isString == target.isString && e.content == target.content) out += cur
    }
}

private fun isEmail(v: String): Boolean {
    val t = v.trim()
    val at = t.indexOf('@')
    return at > 0 && at < t.length - 1 && t.indexOf('@', at + 1) < 0
}

private class Drafter(val params: Map<String, String>) {
    val used = mutableSetOf<String>()
    val refs = mutableSetOf<Int>()
    private val live = params.filter { it.value.isNotBlank() }
    private val inside = Regex(live.values.map { it.trim() }.distinct().sortedByDescending { it.length }
        .joinToString("|") { (if (isEmail(it)) "(?i:" else "(?:") + Regex.escape(it) + ")" }.ifEmpty { "(?!)" })

    fun tree(e: JsonElement, srcs: List<Src>): JsonElement = when {
        e is JsonObject -> JsonObject(e.mapValues { tree(it.value, srcs) })
        e is JsonArray -> JsonArray(e.map { tree(it, srcs) })
        e is JsonPrimitive && searchable(e) -> leaf(e, srcs)
        else -> e
    }

    private fun leaf(p: JsonPrimitive, srcs: List<Src>): JsonElement {
        val text = p.content
        // naming an input fixes a string; a number can't be one
        val way = if (p.isString) "; to keep it, name it as an input: <name>=$text"
            else " (a number can't be an input; edit the plan's step to a value no lookup returns, or write the runbook by hand)"
        if (p.isString) {
            live.entries.firstOrNull { inputMatches(it.value, text) }?.let { used += it.key; return JsonPrimitive("{{${it.key}}}") }
            var swapped = false
            val out = inside.replace(text) { m ->
                swapped = true
                live.entries.first { inputMatches(it.value, m.value) }.key.also { used += it }.let { "{{$it}}" }
            }
            if (swapped) {
                if ("{{" in text) throw Refuse("$text contains {{ … }}, which a runbook would read as a placeholder$way")
                return JsonPrimitive(out)
            }
        }
        val hits = srcs.flatMap { src ->
            val found = mutableListOf<List<Seg>>()
            src.json?.let { paths(it, p, emptyList(), found) }
            found.map { src to it }
        }
        // a lookup that was cut may hold the value past what is kept, so any string or number is refused; one that isn't
        // JSON may hold it too, found as a whole token ('.' or '-' next to a digit is part of a number, so 1 isn't in 1.5)
        srcs.firstOrNull { it.cut }?.let { throw Refuse("$text might be in the cut lookup ${it.ref}$way") }
        val token = Regex("(?<![A-Za-z0-9_])(?<!\\d[.-])" + Regex.escape(text) + "(?![A-Za-z0-9_])(?![.-]\\d)")
        srcs.firstOrNull { it.readIdx != null && it.json == null && token.containsMatchIn(it.text) }
            ?.let { throw Refuse("$text might be in the lookup ${it.ref}, which isn't JSON$way") }
        if (hits.isEmpty()) {
            if (p.isString && "{{" in text) throw Refuse("$text contains {{ … }}, which a runbook would read as a placeholder$way")
            return p
        }
        if (hits.any { it.first.readIdx != null } && hits.any { it.first.readIdx == null })
            throw Refuse("$text is in a lookup and in a change result: can't tell which to read it from$way")
        // the shortest path over every lookup wins (list -> get by id -> change binds from the get)
        val shortest = hits.minOf { it.second.size }.let { n -> hits.filter { it.second.size == n } }
        if (shortest.size > 1)
            throw Refuse("$text is at ${shortest.size} equally short paths (${shortest.joinToString(", ") { it.first.ref + render(it.second, it.first.ref, text) }}): can't tell which to read it from$way")
        val (src, path) = shortest.single()
        src.readIdx?.let { refs += it }
        return JsonPrimitive("{{${src.ref}${render(path, src.ref, text)}}}")
    }

    private fun render(segs: List<Seg>, ref: String, value: String) = segs.joinToString("") { seg ->
        when (seg) {
            is Key -> if (NAME_SEG.matches(seg.name)) ".${seg.name}" else throw Refuse("$value is under the key '${seg.name}' in $ref, which a runbook can't name")
            is Idx -> filter(seg, ref, value)
        }
    }

    /** `[field=p]`: the first field of that element that holds an input's value. */
    private fun filter(seg: Idx, ref: String, value: String): String {
        val el = seg.list[seg.i] as? JsonObject
        val hit = el?.firstNotNullOfOrNull { (k, v) ->
            if (v !is JsonPrimitive || v is JsonNull || !NAME_SEG.matches(k)) return@firstNotNullOfOrNull null
            live.entries.firstOrNull { inputMatches(it.value, v.content) }?.let { k to it }
        } ?: throw Refuse("$value is at position ${seg.i} of a list in $ref, and no field of that entry holds an input's value, so it can't be found again next time")
        val (field, input) = hit
        val matching = seg.list.count { e -> ((e as? JsonObject)?.get(field) as? JsonPrimitive)?.let { inputMatches(input.value, it.content) } == true }
        if (matching != 1) throw Refuse("$field = ${input.value} matches $matching entries of $ref, so it can't pick the one holding $value")
        used += input.key
        return "[$field=${input.key}]"
    }
}

/**
 * Saves [plan] as a runbook with no model: [params] is input name -> the value it had in this plan.
 * Text in notes and bindings comes from the plan and the lookups; the callers (CLI) must pass it through TextSafety.
 */
fun draftRunbook(plan: ChangePlan, name: String, params: Map<String, String>, description: String = ""): SaveResult = try {
    if (!RUNBOOK_NAME.matches(name)) throw Refuse("'$name' isn't a runbook name: use lowercase letters, digits and dashes")
    params.forEach { (p, v) ->
        if (!INPUT.matches(p)) throw Refuse("'$p' can't be an input name")
        if (LOOKUP_ID.matches(p)) throw Refuse("'$p' can't be an input name: it reads like a lookup id")
        if (v.isBlank()) throw Refuse("input $p is blank")
    }
    val steps = plan.approvedSteps()
    if (steps.isEmpty()) throw Refuse("the plan has no changes to save")
    val d = Drafter(params)
    fun argsOf(json: String, what: String): JsonObject =
        if (json.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
            ?: throw Refuse("$what's arguments aren't a JSON object")

    // the same tool and arguments twice is one read (arguments that can't be read compare as text)
    val reads = plan.reads.distinctBy { it.tool to (runCatching { argsOf(it.args, it.tool) }.getOrNull() ?: it.args) }
    val readSrc = reads.mapIndexed { i, r -> Src("r${i + 1}", r.result, i, r.result.length >= PLAN_READ_CAP) }
    // a lookup that isn't kept never stops the save and uses no input: its refusal and inputs wait until we know it is kept
    class ReadTpl(val args: JsonObject?, val refs: Set<Int>, val used: Set<String>, val err: Refuse?)
    val readTpl = reads.mapIndexed { i, r ->
        d.refs.clear(); d.used.clear()
        try {
            ReadTpl(d.tree(argsOf(r.args, r.tool), readSrc.take(i)) as JsonObject, d.refs.toSet(), d.used.toSet(), null)
        } catch (e: Refuse) {
            ReadTpl(null, emptySet(), emptySet(), e)
        }
    }
    val used = mutableSetOf<String>()
    val stepTpl = mutableListOf<JsonObject>()
    val stepRefs = mutableSetOf<Int>()
    steps.forEachIndexed { k, st ->
        val prior = steps.take(k).mapIndexedNotNull { j, e ->
            plan.results.firstOrNull { it.n == e.n && it.outcome == "ok" }?.let { Src("s${j + 1}", it.result, null, false) }
        }.filter { it.json != null }
        d.refs.clear(); d.used.clear()
        stepTpl += d.tree(argsOf(st.args, st.tool), readSrc + prior) as JsonObject
        stepRefs += d.refs
        used += d.used
    }
    val keep = sortedSetOf<Int>()
    val work = ArrayDeque(stepRefs)
    while (work.isNotEmpty()) { val i = work.removeFirst(); if (keep.add(i)) work += readTpl[i].refs }
    keep.forEach { i -> readTpl[i].err?.let { throw it }; used += readTpl[i].used }
    (params.keys - used).firstOrNull()?.let { p ->
        val twin = params.keys.firstOrNull { it != p && it in used && inputMatches(params.getValue(it), params.getValue(p)) }
        throw Refuse("input $p isn't used: " + if (twin != null) "same value as $twin" else "no argument or lookup matches '${params.getValue(p)}'")
    }
    val newId = keep.withIndex().associate { (n, old) -> old + 1 to n + 1 }
    val renumber = Regex("\\{\\{r(\\d+)(?=[.\\[}])")
    fun fix(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { fix(it.value) })
        is JsonArray -> JsonArray(e.map(::fix))
        is JsonPrimitive -> if (e.isString) JsonPrimitive(renumber.replace(e.content) { "{{r${newId.getValue(it.groupValues[1].toInt())}" }) else e
    }
    val rb = Runbook(
        name = name, description = description, from = plan.id,
        params = params.mapValues { RunbookParam() },
        reads = keep.map { RunbookRead("r${newId.getValue(it + 1)}", reads[it].tool, fix(readTpl[it].args!!) as JsonObject) },
        steps = steps.mapIndexed { k, st -> RunbookStep(st.tool, fix(stepTpl[k]) as JsonObject) },
    )
    val dropped = reads.indices.filter { it !in keep }.map { i ->
        val a = reads[i].args
        "dropped lookup ${reads[i].tool.replace("__", " ")} ${if (a.length > 120) a.take(120) + "…" else a}"
    }
    SaveResult.Saved(rb, bindingsOf(rb), dropped)
} catch (e: Refuse) {
    SaveResult.Refused(e.message ?: "refused")
}

/** The lookups' results and the steps, ready to become a plan. */
data class BoundRunbook(val ref: String, val task: String, val reads: List<PlanRead>, val steps: List<PlanStep>, val notes: List<String>)

/** Spec "Running" steps 2-5. Throws RunbookStopped. [runbook].version must already be the recorded version. */
suspend fun bindRunbook(runbook: Runbook, params: Map<String, String>, scope: RunbookScope, trustReadOnlyHints: Boolean): BoundRunbook {
    val name = runbook.name
    // the mask runs before the cut, so a secret across the cut can't leave a fragment
    fun safe(s: String) = safe(s, scope.mask)
    fun before(why: String): Nothing = throw RunbookStopped("$name $why Nothing ran.")
    fun shown(tool: String) = tool.replace(PLAN_TOOL_SERVER_SEPARATOR, " ")

    // 1. inputs: an unknown key first, so a typo'd name is never read as a missing input
    params.keys.filter { it !in runbook.params }.let { extra ->
        if (extra.isNotEmpty()) before("has no input ${safe(extra.joinToString(", "))}; its inputs: ${runbook.params.keys.joinToString(", ").ifEmpty { "none" }}.")
    }
    val values = LinkedHashMap<String, String>()
    runbook.params.forEach { (p, spec) ->
        val v = params[p] ?: spec.default ?: before("needs input $p.")
        spec.pattern?.let { pat ->
            val re = runCatching { Regex(pat) }.getOrNull() ?: before("input $p has a pattern that isn't a regular expression.")
            if (!re.matches(v)) before("input $p must match ${safe(pat)}; got ${safe(v)}.")
        }
        values[p] = v
    }

    // 2. connectors and rules, from the templates, before any call. Lookups run now (scope.unattended); change steps run
    // after a person approves the plan, so their rules are judged attended.
    val tools = HashMap<String, Tool>()
    fun toolOf(name: String): Tool = tools.getOrPut(name) {
        scope.tools.getOrNull(name)
            ?: if (PLAN_TOOL_SERVER_SEPARATOR in name) name.substringBefore(PLAN_TOOL_SERVER_SEPARATOR).let { server ->
                throw RunbookStopped("${runbook.name} needs $server, which isn't connected here. Nothing ran.", missingServer = server)
            } else before("needs tool $name.")
    }
    fun decide(tool: Tool, args: String, unattended: Boolean) =
        scope.rules?.decide(tool.name, runCatching { tool.permissionSubjects(args) }.getOrNull(), tool.callEffects(args), unattended)
    /** Why [tool] with [args] is not a read here, or null. */
    fun notARead(tool: Tool, args: String): String? {
        return when (tool.reach(args)) {
            Reach.OUTSIDE_READ -> null
            Reach.OUTSIDE_HINTED_READ -> if (trustReadOnlyHints) null else "needs trust in read-only hints turned on"
            Reach.LOCAL -> if (tool.name in LOCAL_READ_TOOLS && tool.riskLevel(args) == RiskLevel.SAFE &&
                tool.callEffects(args).none { it == EffectKind.WRITES || it == EffectKind.PROCESS }) null else "is a local tool that isn't a known read"
            Reach.OUTSIDE_CHANGE -> "is not a read"
        }
    }
    runbook.reads.forEach { r ->
        val tool = toolOf(r.tool)
        val args = r.args.toString()
        notARead(tool, args)?.let { before("lookup ${r.id} (${shown(r.tool)}) $it.") }
        if (decide(tool, args, scope.unattended) == Effect.DENY) before("lookup ${r.id} ${shown(r.tool)} is denied by a permission rule.")
    }
    runbook.steps.forEachIndexed { i, st ->
        if (decide(toolOf(st.tool), st.args.toString(), false) == Effect.DENY) before("step ${i + 1} ${shown(st.tool)} is denied by a permission rule.")
    }

    // 3. lookups, in file order, one at a time, through the pipeline; an outer recorder keeps the reads
    val own = if (currentCoroutineContext()[PlanRecorder] == null) PlanRecorder(PlanFirst.OUTSIDE, trustReadOnlyHints) else null
    val results = LinkedHashMap<String, String>()
    var called = false
    withContext(own ?: EmptyCoroutineContext) {
        for (r in runbook.reads) {
            fun stop(why: String): Nothing =
                throw RunbookStopped("Stopped: lookup ${r.id} ${shown(r.tool)}: ${why.removeSuffix(".")}. " + if (called) "No plan was made." else "Nothing ran.")
            val args = try { bindArgs(r.args, values, results, replayed = false) } catch (e: BindingFailure) { stop(safe(e.message ?: "can't bind")) }
            val json = args.toString()
            if (STEP_REF.containsMatchIn(json)) stop("a lookup can't use a step's result")
            // the template was checked; the bound args decide the class of an arg-dependent tool
            val tool = toolOf(r.tool)
            notARead(tool, json)?.let { throw RunbookStopped("Stopped: lookup ${r.id} (${shown(r.tool)}) $it. " + if (called) "No plan was made." else "Nothing ran.") }
            if (decide(tool, json, scope.unattended) == Effect.DENY) stop("denied by a permission rule")
            val out = try {
                called = true
                scope.call(r.tool, json)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                stop(safe(e.message ?: e.javaClass.simpleName))
            }
            if (out.denied || isToolError(out.result)) stop(safe(out.result))
            results[r.id] = out.result
        }
    }

    // 4. steps, bound in file order; a skipped optional step leaves a note and its number free
    val steps = mutableListOf<PlanStep>()
    val notes = mutableListOf<String>()
    val skipped = mutableSetOf<Int>()
    runbook.steps.forEachIndexed { i, st ->
        val n = i + 1
        val label = "step $n ${shown(st.tool)}"
        fun skipOrStop(why: String) {
            if (!st.optional) throw RunbookStopped("Stopped: $label: $why. No plan was made.")
            skipped += n
            notes += "skipped $n ${shown(st.tool)}: $why"
        }
        val args = try { bindArgs(st.args, values, results) } catch (e: BindingFailure) { return@forEachIndexed skipOrStop(safe(e.message ?: "can't bind")) }
        val json = args.toString()
        for (m in STEP_REF.findAll(json).map { it.groupValues[1].toInt() }) {
            if (m !in 1 until n) return@forEachIndexed skipOrStop("needs step $m's result, but step $m doesn't run before it")
            if (m in skipped) return@forEachIndexed skipOrStop("needs step $m's result, which was skipped")
        }
        val tool = toolOf(st.tool)
        val effect = decide(tool, json, false)
        if (effect == Effect.DENY) throw RunbookStopped("Stopped: $label is denied by a permission rule. No plan was made.")
        steps += PlanStep(n, st.tool, json, tool.riskLevel(json), effect == Effect.ALLOW)
    }
    if (steps.isEmpty()) throw RunbookStopped("Nothing to change" + if (notes.isEmpty()) "." else ": " + notes.joinToString("; "), nothingToChange = true)
    return BoundRunbook(runbook.ref(), name + values.values.joinToString("") { " $it" }, own?.reads ?: emptyList(), steps, notes)
}

private val STEP_REF = Regex("""\{\{\s*s(\d+)""")

/**
 * The only LOCAL tools a lookup may be: strictly read-only built-ins. A LOCAL tool's SAFE only means "needs no confirmation"
 * (some start subagents or models), so anything not listed stops. A new read-only built-in must be added here.
 */
private val LOCAL_READ_TOOLS = setOf(
    "read_file", "glob", "grep", "find_symbol", "project_map", "get_current_datetime",
    "archive_list", "list_calendars", "list_calendar_events", "get_calendar_event",
)

/** Untrusted text in a stop reason: one line, safe for a terminal, cut at 300 without splitting a surrogate pair. */
private fun safe(s: String, mask: (String) -> String): String = oneLine(mask(s)).let { if (it.length <= 300) it else it.take(300).dropLastWhile { c -> c.isHighSurrogate() } }
