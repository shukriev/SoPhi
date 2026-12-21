package dev.sophi.core.runbook

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
