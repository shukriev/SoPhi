package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.core.runbook.RunbookStopped
import dev.sophi.core.tools.oneLine
import dev.sophi.sdk.SophiRuntime
import kotlinx.coroutines.runBlocking

private val INPUT_KEY = Regex("(?<=^|\\s)([A-Za-z0-9_-]+)=")

private fun unquote(v: String): String =
    if (v.length >= 2 && v.first() == v.last() && v.first() in "\"'") v.substring(1, v.length - 1) else v

/** "name=Ari Novak group=eng" → map; splits only on spaces that come before `key=`; strips one pair of surrounding quotes. */
internal fun parseInputs(text: String): Map<String, String> {
    val keys = INPUT_KEY.findAll(text).toList()
    return keys.mapIndexed { i, m ->
        m.groupValues[1] to unquote(text.substring(m.range.last + 1, keys.getOrNull(i + 1)?.range?.first ?: text.length).trim())
    }.toMap()
}

/** Clikt leftovers: `--k v`, `--k=v`, plus `--param k=v` values. */
internal fun parseRunArgs(rest: List<String>, param: List<String>): Map<String, String> {
    val out = linkedMapOf<String, String>()
    var i = 0
    while (i < rest.size) {
        val a = rest[i++]
        if (!a.startsWith("--")) continue
        val body = a.removePrefix("--")
        if ('=' in body) out[body.substringBefore('=')] = body.substringAfter('=')
        else out[body] = if (i < rest.size && !rest[i].startsWith("--")) rest[i++] else ""
    }
    param.forEach { p -> out[p.substringBefore('=')] = p.substringAfter('=', "") }
    return out
}

/** First line `✗ …` in DEL, the rest M. Text may quote data a tool returned, so it goes through [oneLine]. */
internal fun stopLines(e: RunbookStopped): List<String> {
    val msg = oneLine(e.message ?: "stopped")
    return buildList {
        add(paint(Role.DEL, "✗ $msg"))
        if ("isn't connected here" in msg) add(paint(Role.M, "  Add that server to .sophi/mcp.json (or pass --mcp-config), then run it again."))
    }
}

/** Returns the exit code: 0 plan made (or nothing to change), 2 stopped. */
internal suspend fun runAction(
    runtime: SophiRuntime, name: String, inputs: Map<String, String>, interactive: Boolean,
    input: InputSource, output: (String) -> Unit,
): Int {
    val params = inputs.toMutableMap()
    try {
        if (interactive) runtime.runbook(name)?.params?.forEach { (p, spec) ->
            if (p !in params && spec.default == null) {
                output("$p (${oneLine(spec.description)}): ")
                params[p] = input.readLine()?.trim().orEmpty()
            }
        }
        val plan = runtime.prepareRunbook(name, params)
        plan.notes.forEach { output(paint(Role.M, oneLine(it))) }
        if (interactive) PlanFirstHost(runtime, input, output = output).review(plan)
        else {
            output(renderPlan(plan, runtime::maskSecrets, prompt = false))
            output("Saved for approval: sophi plans approve ${plan.id}")
        }
        return 0
    } catch (e: RunbookStopped) {
        stopLines(e).forEach(output)
        return if (e.nothingToChange) 0 else 2
    } catch (e: IllegalStateException) {
        output(paint(Role.DEL, "✗ " + oneLine(e.message ?: "That didn't work")))
        return 2
    }
}

class RunCommand : CliktCommand(name = "run", help = "Run a saved runbook: look things up, then show the plan for approval", treatUnknownOptionsAsArgs = true) {
    private val name by argument(help = "The runbook name (sophi runbooks lists them)")
    private val rest by argument(help = "--<input> <value> for each runbook input").multiple()
    private val param by option("--param", help = "An input as name=value (repeatable)").multiple()
    private val mcpConfig by option("--mcp-config", help = "MCP servers to run with (default: .sophi/mcp.json here, else ~/.sophi/mcp.json)")

    override fun run() = runBlocking {
        val interactive = System.console() != null
        val runtime = noModelRuntime(mcpConfig)
        val code = try {
            runAction(runtime, name, parseRunArgs(rest, param), interactive, if (interactive) LegacyReadLineInputSource() else NoEscInput) { echo(it) }
        } finally { runtime.close() }
        if (code != 0) throw ProgramResult(code)
    }
}
