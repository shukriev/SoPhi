package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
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
internal fun saveReport(result: SaveResult): List<String> = when (result) {
    is SaveResult.Refused -> listOf(paint(Role.DEL, "✗ " + oneLine(result.why)))
    is SaveResult.Saved -> buildList {
        val rb = result.runbook
        add(paint(Role.OK, "✓ Saved ${oneLine(rb.name)} v${rb.version}") + paint(Role.F, " · run it with: sophi run ${oneLine(rb.name)}"))
        result.bindings.forEach { add(modelLine("  step ${it.step}  ${it.arg}  ${it.source}")) }
        result.notes.forEach { add(paint(Role.M, "  " + oneLine(it))) }
    }
}

/** `list` (default), `show`, `save`, `remove`. Shared with `/runbooks` (Task 11). */
internal fun runbooksAction(words: List<String>, runtime: SophiRuntime, lastPlanId: String?, output: (String) -> Unit) {
    val name = words.getOrNull(1)
    try {
        when (words.firstOrNull() ?: "list") {
            "list" -> runtime.runbooks().let { all ->
                if (all.isEmpty()) output("No runbooks.")
                else all.forEach { output("${oneLine(it.name)}  v${it.version}  ${it.params.keys.joinToString(",") { k -> oneLine(k) }}  ${oneLine(it.description)}".trimEnd()) }
            }
            "show" -> {
                val rb = name?.let { runtime.runbook(it) } ?: return output(if (name == null) RUNBOOKS_USAGE else "No runbook $name")
                runtime.runbookText(rb.name)?.lineSequence()?.forEach { output(modelLine(it)) }
                saveReport(SaveResult.Saved(rb, bindingsOf(rb), emptyList())).forEach(output)
            }
            "save" -> {
                val args = words.drop(1)
                val byId = args.firstOrNull()?.startsWith("plan_") == true
                val planId = if (byId) args[0] else lastPlanId
                val saveAs = args.drop(if (byId) 1 else 0).firstOrNull() ?: return output(RUNBOOKS_USAGE)
                val inputs = parseInputs(args.drop(if (byId) 2 else 1).joinToString(" "))
                if (planId == null) return output("No plan to save: give a plan id (sophi plans lists them).")
                saveReport(runtime.saveRunbook(planId, saveAs, inputs)).forEach(output)
            }
            "remove" -> {
                if (name == null) return output(RUNBOOKS_USAGE)
                runtime.removeRunbook(name)
                output("Removed $name; its versions are kept (sophi versions list runbook $name).")
            }
            else -> output(RUNBOOKS_USAGE)
        }
    } catch (e: IllegalStateException) {
        output(oneLine(e.message ?: "That didn't work"))
    } catch (e: IllegalArgumentException) {
        output(oneLine(e.message ?: "That didn't work"))
    }
}

class RunbooksCommand : CliktCommand(name = "runbooks", help = "Saved runbooks: list, show, save, remove") {
    private val words by argument(help = "list (default) | show <name> | save [<plan-id>] <name> [input=value ...] | remove <name>").multiple()
    private val mcpConfig by option("--mcp-config", help = "MCP servers to use (default: .sophi/mcp.json here, else ~/.sophi/mcp.json)")

    override fun run() = runBlocking {
        val runtime = noModelRuntime(mcpConfig)
        try { runbooksAction(words, runtime, lastPlanId = null) { echo(it) } } finally { runtime.close() }
    }
}
