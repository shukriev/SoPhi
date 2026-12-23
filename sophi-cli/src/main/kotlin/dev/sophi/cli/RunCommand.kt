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

/** Clikt leftovers: `--k v`, `--k=v`, plus `--param k=v` values. Throws [IllegalArgumentException] (one line, "Nothing ran.") on a stray argument, a valueless key or a key given twice. */
internal fun parseRunArgs(rest: List<String>, param: List<String>): Map<String, String> {
    val out = linkedMapOf<String, String>()
    fun put(k: String, v: String) {
        require(k !in out) { "$k was given twice. Nothing ran." }
        out[k] = v
    }
    var i = 0
    while (i < rest.size) {
        val a = rest[i++]
        require(a.startsWith("--")) { "unexpected argument ${oneLine(a)}. Nothing ran." }
        val body = a.removePrefix("--")
        if ('=' in body) put(body.substringBefore('='), body.substringAfter('='))
        else {
            require(i < rest.size && !rest[i].startsWith("--")) { "--${oneLine(body)} needs a value. Nothing ran." }
            put(body, rest[i++])
        }
    }
    param.forEach { p ->
        require('=' in p) { "--param ${oneLine(p)} needs the form name=value. Nothing ran." }
        put(p.substringBefore('='), p.substringAfter('='))
    }
    return out
}

/** First line `✗ …` in DEL, the rest M. The text may quote data a tool returned: [mask] first, then [oneLine]. */
internal fun stopLines(e: RunbookStopped, repl: Boolean = false, mask: (String) -> String = { it }): List<String> {
    val msg = oneLine(mask(e.message ?: "stopped"))
    return buildList {
        // nothing to change is no failure (exit 0): no ✗, not red
        add(if (e.nothingToChange) paint(Role.M, msg) else paint(Role.DEL, "✗ $msg"))
        e.missingServer?.let {
            val server = oneLine(mask(it))
            add(paint(Role.M, if (repl) "  Add $server to .sophi/mcp.json or ~/.sophi/mcp.json and restart (a remote server then needs /mcp login $server), then run it again."
                else "  Add $server to .sophi/mcp.json or ~/.sophi/mcp.json (or pass --mcp-config), then run it again."))
        }
    }
}

/** Returns the exit code: 0 plan made (or nothing to change), 2 stopped. */
internal suspend fun runAction(
    runtime: SophiRuntime, name: String, inputs: Map<String, String>, interactive: Boolean,
    input0: InputSource, output0: (String) -> Unit,
    session: dev.sophi.core.session.AgentSession? = null, host: PlanFirstHost? = null, // the REPL's host: its input and output win, the plan joins its session
): Int {
    val input = host?.input ?: input0
    val output = host?.output ?: output0
    val params = inputs.toMutableMap()
    val mask = runtime::maskSecrets
    try {
        // a typo'd key stops in prepareRunbook (naming the real inputs); never prompt first
        if (interactive) runtime.runbook(name)?.takeIf { rb -> inputs.keys.all { it in rb.params } }?.params?.forEach { (p, spec) ->
            if (p !in params && spec.default == null) {
                output("$p (${oneLine(mask(spec.description))}): ")
                // a blank answer or end of input is no answer: the run stops on the missing input
                input.readLine()?.trim()?.takeIf { it.isNotEmpty() }?.let { params[p] = it }
            }
        }
        val plan = runtime.prepareRunbook(name, params, session?.id)
        if (interactive) (host ?: PlanFirstHost(runtime, input, output = output)).review(plan, session)
        else {
            output(renderPlan(plan, mask, prompt = false))
            output("Saved for approval: sophi plans approve ${plan.id}")
        }
        return 0
    } catch (e: RunbookStopped) {
        stopLines(e, host != null, mask).forEach(output)
        return if (e.nothingToChange) 0 else 2
    } catch (e: IllegalStateException) {
        output(paint(Role.DEL, "✗ " + oneLine(mask(e.message ?: "That didn't work"))))
        return 2
    } catch (e: IllegalArgumentException) {
        output(paint(Role.DEL, "✗ " + oneLine(mask(e.message ?: "That didn't work")).removeSuffix(".") + ". Nothing ran."))
        return 2
    }
}

/**
 * Whether [console] (System.console()) is a terminal: JDK 22-24 return a console on piped stdin, and Console.isTerminal()
 * (not in 21, looked up by name) tells. No such method (JDK 21): a terminal; the method failing: not one.
 */
internal fun consoleIsTerminal(console: Any?): Boolean {
    if (console == null) return false
    val isTerminal = runCatching { console.javaClass.getMethod("isTerminal") }.getOrNull() ?: return true
    return runCatching { isTerminal.invoke(console) as Boolean }.getOrDefault(false)
}

class RunCommand(
    private val isInteractive: () -> Boolean = { consoleIsTerminal(System.console()) },
    private val runtimeFactory: (String?) -> SophiRuntime = ::noModelRuntime,
) : CliktCommand(name = "run", help = "Run a saved runbook: look things up, then show the plan for approval", treatUnknownOptionsAsArgs = true) {
    private val name by argument(help = "The runbook name (sophi runbooks lists them)")
    private val rest by argument(help = "--<input> <value> for each runbook input").multiple()
    private val param by option("--param", help = "An input as name=value (repeatable)").multiple()
    private val mcpConfig by option("--mcp-config", help = "MCP servers to run with (default: .sophi/mcp.json here, else ~/.sophi/mcp.json)")

    override fun run() = runBlocking {
        val interactive = isInteractive()
        // usage errors first: no runtime, no MCP connections
        val inputs = try { parseRunArgs(rest, param) } catch (e: IllegalArgumentException) {
            echo(paint(Role.DEL, "✗ " + e.message)); throw ProgramResult(2)
        }
        val runtime = runtimeFactory(mcpConfig)
        val code = try {
            runAction(runtime, name, inputs, interactive, if (interactive) LegacyReadLineInputSource() else NoEscInput, { echo(it) })
        } finally { runtime.close() }
        if (code != 0) throw ProgramResult(code)
    }
}
