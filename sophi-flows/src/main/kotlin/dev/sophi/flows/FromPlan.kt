package dev.sophi.flows

import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Link
import dev.sophi.artifacts.kinds.Start
import dev.sophi.artifacts.kinds.Step
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.approvedSteps
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A flow that makes an approved plan's changes again: each kept step a tool step, in order, started by hand. */
fun flowFromPlan(plan: ChangePlan, name: String): Flow {
    val steps = plan.approvedSteps().map { p ->
        val args = runCatching { Json.parseToJsonElement(p.args).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        Step("step${p.n}", "tool", "${p.n}. ${p.tool}".take(200), tool = p.tool, args = args)
    } + Step("end", "end", "Done")
    return Flow(name, Start("manual"), steps, steps.zipWithNext { a, b -> Link(a.id, b.id) })
}

/** Starter flows bundled with SoPhi (`flows/templates/<name>.json`); `{{name}}` in one is a value you give ([fill]). */
object FlowTemplates {
    private val PARAM = Regex("\\{\\{([a-z]+)}}")
    /** Text a shell would read as code: quotes, backticks, `$`, control characters. */
    private val UNSAFE = Regex("[\"'`$\\p{Cntrl}]")
    const val MAX_VALUE = 200

    fun paramsIn(text: String): List<String> = PARAM.findAll(text).map { it.groupValues[1] }.distinct().toList()
    fun params(name: String): List<String> = get(name)?.let(::paramsIn).orEmpty()

    /** [text] with every `{{name}}` replaced by its value, JSON-escaped; throws on a missing value or one a shell would read as code. */
    fun fill(text: String, values: Map<String, String>): String {
        val missing = paramsIn(text).filter { it !in values }
        require(missing.isEmpty()) { "missing: ${missing.joinToString()}" }
        for ((k, v) in values) {
            require(v.length <= MAX_VALUE && !UNSAFE.containsMatchIn(v)) { "$k: at most $MAX_VALUE characters, without quotes, backticks, \$ or line breaks" }
        }
        return PARAM.replace(text) { m -> Json.encodeToString(values.getValue(m.groupValues[1])).let { it.substring(1, it.length - 1) } }
    }

    private val NAMES = listOf("invoices-to-sheet", "issue-worker", "morning-check", "watch-and-summarise")
    fun names(): List<String> = NAMES
    fun get(name: String): String? = name.takeIf { it in NAMES }
        ?.let { FlowTemplates::class.java.getResourceAsStream("/flows/templates/$it.json")?.use { s -> s.readBytes().decodeToString() } }
}
