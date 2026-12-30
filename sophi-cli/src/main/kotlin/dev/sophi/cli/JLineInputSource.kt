package dev.sophi.cli

class JLineInputSource(private val sophiTerminal: SophiTerminal) : InputSource {
    override suspend fun readLine(prefill: String, hints: Boolean): String? = sophiTerminal.readLine(paint(Role.P, YOU_PROMPT) + " ", prefill, hints)
    override suspend fun awaitEsc() = sophiTerminal.awaitEsc()
    override suspend fun awaitControlKeys(toggleKey: Char, onToggle: suspend () -> Unit, onKey: (suspend (TurnKey) -> Unit)?) =
        sophiTerminal.awaitControlKeys(toggleKey, onToggle, onKey)
    override suspend fun awaitYesNo(): Boolean = sophiTerminal.awaitYesNo()
    override suspend fun awaitConfirmation(options: List<ConfirmAnswer>): ConfirmAnswer = sophiTerminal.awaitConfirmation(options)
    override suspend fun awaitAnswer(): String? = sophiTerminal.awaitAnswer()
    override fun offerDraft(text: String): Boolean = sophiTerminal.offerDraft(text)
}
