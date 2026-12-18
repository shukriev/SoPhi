package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.core.agent.LoopGuardPolicy

class TerminalLoopGuardPolicy(
    private val terminal: Terminal,
    private val input: InputSource,
    private val statusBar: StatusBar? = null,
) : LoopGuardPolicy {
    override suspend fun askToContinue(reason: String): Boolean {
        terminal.println(needsYou("SoPhi seems stuck", listOf(paint(Role.M, modelLine(reason))),
            listOf(Option('A', "Keep going"), Option('B', "Stop")), "Press A or B · Enter or Esc stops"))
        statusBar?.update { it.copy(activity = Activity.NeedsYou("stuck")) }
        return (input.awaitConfirmation(listOf(ConfirmAnswer.YES, ConfirmAnswer.NO)) == ConfirmAnswer.YES)
            .also { statusBar?.update { s -> s.copy(activity = Activity.Running(null)) } }
    }
}
