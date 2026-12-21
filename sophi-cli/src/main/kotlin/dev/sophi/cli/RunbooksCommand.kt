package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.option
import dev.sophi.core.runbook.SaveResult
import dev.sophi.core.runbook.bindingsOf
import dev.sophi.core.tools.modelLine
import dev.sophi.core.tools.oneLine
import dev.sophi.sdk.SophiRuntime
import kotlinx.coroutines.runBlocking

private const val RUNBOOKS_USAGE = "Usage: runbooks [list] | show <name> | save [<plan-id>] <name> [input=value ...] | remove <name>"

/** What a save did, or why it was refused. Shared with `/runbooks save`. */
internal fun saveReport(result: SaveResult, repl: Boolean = false, mask: (String) -> String = { it }): List<String> = when (result) {
    is SaveResult.Refused -> listOf(paint(Role.DEL, "✗ " + oneLine(mask(result.why))))
    is SaveResult.Saved -> buildList {
        val rb = result.runbook
        add(paint(Role.OK, "✓ Saved ${oneLine(rb.name)} v${rb.version}") + paint(Role.F, " · run it with: ${if (repl) "/run" else "sophi run"} ${oneLine(rb.name)}"))
        result.bindings.forEach { add(modelLine(mask("  step ${it.step}  ${it.arg}  ${it.source}"))) }
        result.notes.forEach { add(paint(Role.M, "  " + oneLine(mask(it)))) }
    }
}

/** Text not written by Sophi (YAML, stop reasons): secrets masked, then cleaned for the terminal, line by line. */
internal fun safeLines(text: String, mask: (String) -> String): List<String> = mask(text).lines().map { modelLine(it) }

/** `list` (default), `show`, `save`, `remove`. False = it failed (the reason was printed with `✗`). Shared with `/runbooks` (Task 11). */
internal fun runbooksAction(words: List<String>, runtime: SophiRuntime, lastPlanId: String?, output: (String) -> Unit,
    repl: Boolean = false, mask: (String) -> String = runtime::maskSecrets): Boolean {
    val name = words.getOrNull(1)
    fun fail(why: String): Boolean { output(paint(Role.DEL, "✗ " + oneLine(mask(why)))); return false }
    try {
        when (words.firstOrNull() ?: "list") {
            "list" -> runtime.runbooks().let { all ->
                if (all.isEmpty()) output("No runbooks.")
                else all.forEach { output("${oneLine(it.name)}  v${it.version}  ${it.params.keys.joinToString(",") { k -> oneLine(k) }}  ${oneLine(mask(it.description))}".trimEnd()) }
            }
            "show" -> {
                if (name == null) return fail(RUNBOOKS_USAGE)
                val rb = runtime.runbook(name) ?: return fail("No runbook $name")
                runtime.runbookText(rb.name)?.let { safeLines(it, mask).forEach(output) }
                val inputs = rb.params.keys.joinToString("") { " ${oneLine(it)}=<value>" }
                output(paint(Role.F, "${oneLine(rb.name)} v${rb.version} · run it with: ${if (repl) "/run" else "sophi run"} ${oneLine(rb.name)}$inputs"))
                saveReport(SaveResult.Saved(rb, bindingsOf(rb), emptyList()), repl, mask).drop(1).forEach(output)
            }
            "save" -> {
                val args = words.drop(1)
                val byId = args.firstOrNull()?.startsWith("plan_") == true
                val planId = if (byId) args[0] else lastPlanId
                val saveAs = args.drop(if (byId) 1 else 0).firstOrNull() ?: return fail(RUNBOOKS_USAGE)
                val inputs = parseInputs(args.drop(if (byId) 2 else 1).joinToString(" "))
                if (planId == null) return fail("No plan to save: give a plan id (sophi plans lists them).")
                val result = runtime.saveRunbook(planId, saveAs, inputs)
                saveReport(result, repl, mask).forEach(output)
                return result is SaveResult.Saved
            }
            "remove" -> {
                if (name == null) return fail(RUNBOOKS_USAGE)
                runtime.removeRunbook(name)
                output("Removed $name; its versions are kept (sophi versions list runbook $name).")
            }
            else -> return fail(RUNBOOKS_USAGE)
        }
        return true
    } catch (e: IllegalStateException) {
        return fail(e.message ?: "That didn't work")
    } catch (e: IllegalArgumentException) {
        return fail(e.message ?: "That didn't work")
    }
}

class RunbooksCommand : CliktCommand(name = "runbooks", help = "Saved runbooks: list, show, save, remove") {
    private val words by argument(help = "list (default) | show <name> | save [<plan-id>] <name> [input=value ...] | remove <name>").multiple()
    private val mcpConfig by option("--mcp-config", help = "MCP servers to use (default: .sophi/mcp.json here, else ~/.sophi/mcp.json)")

    override fun run() = runBlocking {
        val runtime = noModelRuntime(mcpConfig)
        val ok = try { runbooksAction(words, runtime, lastPlanId = null, output = { echo(it) }) } finally { runtime.close() }
        if (!ok) throw ProgramResult(1)
    }
}
