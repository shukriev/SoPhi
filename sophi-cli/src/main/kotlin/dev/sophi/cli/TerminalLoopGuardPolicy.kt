package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.core.agent.LoopGuardPolicy

class TerminalLoopGuardPolicy(
    private val terminal: Terminal,
    private val input: InputSource
) : LoopGuardPolicy {
    override suspend fun askToContinue(reason: String): Boolean {
        terminal.println(needsYou("SoPhi seems stuck", listOf(paint(Role.M, modelLine(reason))),
            listOf(Option('A', "Keep going"), Option('B', "Stop")), "Press A or B · Enter or Esc stops"))
        return input.awaitConfirmation(listOf(ConfirmAnswer.YES, ConfirmAnswer.NO)) == ConfirmAnswer.YES
    }
}
