package dev.sophi.core.runbook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PLAN_READ_CAP
import dev.sophi.core.dryrun.approvedSteps
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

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
    val json: JsonElement? = runCatching { Json.parseToJsonElement(text) }.getOrNull()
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
        if (p.isString) {
            live.entries.firstOrNull { inputMatches(it.value, text) }?.let { used += it.key; return JsonPrimitive("{{${it.key}}}") }
            var swapped = false
            val out = inside.replace(text) { m ->
                swapped = true
                live.entries.first { inputMatches(it.value, m.value) }.key.also { used += it }.let { "{{$it}}" }
            }
            if (swapped) {
                if ("{{" in text) throw Refuse("$text contains {{ … }}, which a runbook would read as a placeholder")
                return JsonPrimitive(out)
            }
        }
        val hits = srcs.mapNotNull { s ->
            val found = mutableListOf<List<Seg>>()
            s.json?.let { paths(it, p, emptyList(), found) }
            if (found.isEmpty()) null else s to found
        }
        if (hits.size > 1) throw Refuse("$text is in ${hits.joinToString(" and ") { it.first.ref }}: can't tell which to read it from")
        if (hits.isEmpty()) {
            srcs.firstOrNull { it.cut }?.let { throw Refuse("$text might be in the cut lookup ${it.ref}") }
            srcs.firstOrNull { it.readIdx != null && it.json == null && text in it.text }?.let { throw Refuse("$text might be in the lookup ${it.ref}, which isn't JSON") }
            if (p.isString && "{{" in text) throw Refuse("$text contains {{ … }}, which a runbook would read as a placeholder")
            return p
        }
        val (src, found) = hits.single()
        val shortest = found.minOf { it.size }.let { n -> found.filter { it.size == n } }
        if (shortest.size > 1) throw Refuse("$text is at ${shortest.size} paths in ${src.ref}: can't tell which to read it from")
        src.readIdx?.let { refs += it }
        return JsonPrimitive("{{${src.ref}${render(shortest.single(), src.ref, text)}}}")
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

/** Saves [plan] as a runbook with no model: [params] is input name -> the value it had in this plan. */
fun draftRunbook(plan: ChangePlan, name: String, params: Map<String, String>, description: String = ""): SaveResult = try {
    require0(RUNBOOK_NAME.matches(name)) { "'$name' isn't a runbook name: use lowercase letters, digits and dashes" }
    params.forEach { (p, _) ->
        require0(INPUT.matches(p) && !LOOKUP_ID.matches(p)) { "'$p' can't be an input name" + if (LOOKUP_ID.matches(p)) ": it reads like a lookup id" else "" }
    }
    val steps = plan.approvedSteps()
    require0(steps.isNotEmpty()) { "the plan has no changes to save" }
    val d = Drafter(params)
    fun argsOf(json: String, what: String): JsonObject =
        if (json.isBlank()) JsonObject(emptyMap()) else runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
            ?: throw Refuse("$what's arguments aren't a JSON object")

    val reads = plan.reads.distinctBy { it.tool to argsOf(it.args, it.tool) }
    val readSrc = reads.mapIndexed { i, r -> Src("r${i + 1}", r.result, i, r.result.length >= PLAN_READ_CAP) }
    val readTpl = reads.mapIndexed { i, r -> d.tree(argsOf(r.args, r.tool), readSrc.take(i)) as JsonObject to d.refs.toSet().also { d.refs.clear() } }
    val stepTpl = mutableListOf<JsonObject>()
    val stepRefs = mutableSetOf<Int>()
    steps.forEachIndexed { k, st ->
        val prior = steps.take(k).mapIndexedNotNull { j, e ->
            plan.results.firstOrNull { it.n == e.n && it.outcome == "ok" }?.let { Src("s${j + 1}", it.result, null, false) }
        }.filter { it.json is JsonObject || it.json is JsonArray }
        stepTpl += d.tree(argsOf(st.args, st.tool), readSrc + prior) as JsonObject
        stepRefs += d.refs
        d.refs.clear()
    }
    val keep = sortedSetOf<Int>()
    val work = ArrayDeque(stepRefs)
    while (work.isNotEmpty()) { val i = work.removeFirst(); if (keep.add(i)) work += readTpl[i].second }
    (params.keys - d.used).firstOrNull()?.let { p ->
        throw Refuse("input $p isn't used: no argument or lookup matches '${params.getValue(p)}'")
    }
    val newId = keep.withIndex().associate { (n, old) -> old + 1 to n + 1 }
    val renumber = Regex("\\{\\{r(\\d+)")
    fun fix(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { fix(it.value) })
        is JsonArray -> JsonArray(e.map(::fix))
        is JsonPrimitive -> if (e.isString) JsonPrimitive(renumber.replace(e.content) { "{{r${newId.getValue(it.groupValues[1].toInt())}" }) else e
    }
    val rb = Runbook(
        name = name, description = description, from = plan.id,
        params = params.mapValues { RunbookParam() },
        reads = keep.map { RunbookRead("r${newId.getValue(it + 1)}", reads[it].tool, fix(readTpl[it].first) as JsonObject) },
        steps = steps.mapIndexed { k, st -> RunbookStep(st.tool, fix(stepTpl[k]) as JsonObject) },
    )
    val dropped = reads.indices.filter { it !in keep }.map { "dropped lookup ${reads[it].tool.replace("__", " ")} ${reads[it].args.take(120)}" }
    SaveResult.Saved(rb, bindingsOf(rb), dropped)
} catch (e: Refuse) {
    SaveResult.Refused(e.message ?: "refused")
}

private inline fun require0(ok: Boolean, why: () -> String) { if (!ok) throw Refuse(why()) }
