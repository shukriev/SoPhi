package dev.sophi.cli

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.jline.keymap.KeyMap
import org.jline.reader.EOFError
import org.jline.reader.EndOfFileException
import org.jline.reader.LineReader
import org.jline.reader.impl.LineReaderImpl
import org.jline.reader.ParsedLine
import org.jline.reader.Parser
import org.jline.reader.Reference
import org.jline.reader.UserInterruptException
import org.jline.reader.Widget
import org.jline.reader.impl.DefaultParser
import org.jline.reader.impl.history.DefaultHistory
import org.jline.terminal.Terminal
import org.jline.terminal.TerminalBuilder
import org.jline.utils.AttributedString
import java.util.function.Supplier

/** Lets the widgets below drop the hint list JLine posted under the prompt. */
private open class HintReader(t: Terminal, name: String, vars: MutableMap<String, Any>) : LineReaderImpl(t, name, vars) {
    fun clearHints() { post = null; redisplay() }

    /** Draws the slash hints under the prompt ourselves (JLine's own list asks "display all N?" and eats the next key); clears them when the line has none. */
    fun refreshHints() {
        val line = buffer.toString()
        // sized when drawn, so a resize redraw (no keystroke) never paints rows for the old size
        post = if (slashMatches(line).isEmpty()) null else Supplier {
            AttributedString.fromAnsi(paintedHints(line, terminal.width.coerceAtLeast(20), maxOf(1, terminal.height - 8)))
        }
        redisplay()
    }

    fun hintText(): String? = post?.get()?.toString()
}

/** Custom parser: a line ending in `\` is treated as incomplete, so JLine keeps reading. */
private class ContinuationParser : DefaultParser() {
    override fun parse(line: String, cursor: Int, context: Parser.ParseContext): ParsedLine {
        if (context == Parser.ParseContext.ACCEPT_LINE && line.endsWith("\\")) {
            throw EOFError(-1, -1, "line continuation")
        }
        return super.parse(line, cursor, context)
    }
}

/**
 * A confirmation that opens while someone is typing (a key within this long before it) takes no answer
 * until this long has passed with no key: someone mid-way through typing a steer would otherwise approve
 * a call with `y` or write an allow rule with `a`. Each dropped key restarts the wait. Opened while
 * nobody was typing, it takes the first key.
 */
const val CONFIRMATION_GRACE_MS = 500L

class SophiTerminal(
    internal val jlineTerminal: Terminal,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** Called after JLine has handled a resize inside [readLine]; the status bar redraws at the new width here. */
    @Volatile var afterResize: () -> Unit = {}

    /** Called on every idle tick while [awaitControlKeys] waits for a key. */
    /** Called after JLine has handled a resume (Ctrl-Z, fg) inside [readLine]. */
    @Volatile var afterResume: () -> Unit = {}

    @Volatile var onIdle: () -> Unit = {}

    // What LineReaderBuilder would build, as a subclass: handleSignal is where JLine resizes the pinned row and redraws its old text.
    // ponytail: JLine's own resize+redisplay still run on the signal thread, under its monitor, while readLine's thread redisplays under its `lock`; two JLine-internal locks we can't unify, so we only fix the stale text afterwards.
    private val reader: HintReader = object : HintReader(jlineTerminal, jlineTerminal.name, mutableMapOf<String, Any>(LineReader.SECONDARY_PROMPT_PATTERN to "... ")) {
        override fun handleSignal(signal: Terminal.Signal) = synchronized(this) {
            super.handleSignal(signal)
            if (signal == Terminal.Signal.WINCH) afterResize() else if (signal == Terminal.Signal.CONT) afterResume()
        }
    }.also {
        it.history = DefaultHistory()
        it.parser = ContinuationParser()
        // JLine's default "event expansion" (LineReaderImpl.finish()) treats `\` as an escape
        // char and silently drops a trailing `\` + newline rather than preserving it. We handle
        // backslash-continuation ourselves (see ContinuationParser + the split/join below), so
        // disable that built-in stripping to get the raw, unmodified multi-line buffer back.
        it.option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
        // Typing "/" draws the slash commands under the prompt (see HintReader); Tab only completes the word, never lists.
        it.completer = SlashCompleter()
        it.option(LineReader.Option.AUTO_LIST, false)
        it.option(LineReader.Option.LIST_AMBIGUOUS, false)
        it.option(LineReader.Option.AUTO_MENU, false)
        it.option(LineReader.Option.LIST_PACKED, false)
    }

    /** Live column count from JLine, which follows window resizes; 0 when unknown. */
    val width: Int get() = jlineTerminal.width

    /** The last turn's reasoning, shown by Ctrl+O at the prompt. */
    @Volatile var thinking: () -> String? = { null }

    init {
        reader.widgets["sophi-show-thinking"] = Widget { printAbove(thinking() ?: paint(Role.F, "No thinking in the last turn.")); true }
        reader.keyMaps[LineReader.MAIN]!!.bind(Reference("sophi-show-thinking"), KeyMap.ctrl('O'))
        reader.widgets["sophi-offer-draft"] = Widget {
            val text = offeredDraft
            if (text != null && reader.buffer.length() == 0) {
                reader.buffer.write(text)
                offerTaken = true
                reader.redisplay()
            }
            true
        }
        // The hints follow the buffer after every widget (typing, Tab, kills, history, paste, the draft offer), not a hand-picked few.
        for ((name, original) in reader.widgets.toMap()) {
            reader.widgets[name] = Widget { original.apply().also { if (name == LineReader.ACCEPT_LINE || !hints) reader.clearHints() else reader.refreshHints() } }
        }
    }

    internal fun hintText(): String? = reader.hintText()

    /** Runs a JLine widget by name, as a key bound to it would (tests drive the prompt this way: a dumb terminal binds no editing keys). */
    internal fun callWidget(name: String) = reader.callWidget(name)

    @Volatile private var offeredDraft: String? = null
    @Volatile private var offerTaken = false

    /** Fills the waiting prompt with [text] when it is still empty; false if a prompt isn't open or holds typed text. */
    @Synchronized fun offerDraft(text: String): Boolean {
        if (!reader.isReading) return false
        offeredDraft = text
        offerTaken = false
        // callWidget takes JLine's lock, which readLine lets go of while it waits for a key.
        runCatching { reader.callWidget("sophi-offer-draft") }
        offeredDraft = null
        return offerTaken
    }

    @Volatile private var hints = false

    /** [hints]: draw the slash commands under the line while it is a lone `/word`; only the main `you ›` prompt does. */
    fun readLine(prompt: String, prefill: String = "", hints: Boolean = false): String? =
        try {
            this.hints = hints
            reader.readLine(prompt, null as Char?, prefill)
                ?.split("\n")
                ?.joinToString("\n") { it.removeSuffix("\\") }
        } catch (e: EndOfFileException) {
            null
        } catch (e: UserInterruptException) {
            null
        }

    /**
     * Prints a message above the current prompt line via JLine's own out-of-band message API,
     * instead of a raw write to the terminal. A message that can arrive asynchronously relative
     * to the main input loop (a fire-and-forget background job's warning, say) needs this: a
     * plain println while readLine() already has a prompt (and possibly partial user input)
     * drawn would land glued onto that same line rather than getting a fresh one.
     */
    fun printAbove(text: String) = reader.printAbove(text)

    val isInteractive: Boolean
        get() = jlineTerminal.type != Terminal.TYPE_DUMB && jlineTerminal.type != Terminal.TYPE_DUMB_COLOR

    // Only awaitControlKeys' loop may read raw bytes off the terminal while a turn is active. A
    // pending confirmation registers here instead of opening its own stdin read, which would
    // otherwise race that loop for the same keystrokes and could starve forever.
    private val pendingConfirmation = AtomicReference<CompletableDeferred<ConfirmAnswer>?>(null)
    @Volatile private var offered: List<ConfirmAnswer> = emptyList()
    @Volatile private var lettered = true
    @Volatile private var confirmationSince = 0L
    @Volatile private var guarding = false
    @Volatile private var lastKeyAt: Long? = null

    /** A (y/n) question: only y/n answer it (Enter/Esc deny); letters a/b are ignored, so a stray key never confirms. */
    suspend fun awaitYesNo(): Boolean = awaitConfirmation(listOf(ConfirmAnswer.YES, ConfirmAnswer.NO), lettered = false) == ConfirmAnswer.YES

    suspend fun awaitConfirmation(options: List<ConfirmAnswer>, lettered: Boolean = true): ConfirmAnswer {
        val deferred = CompletableDeferred<ConfirmAnswer>()
        offered = options
        this.lettered = lettered
        confirmationSince = now()
        guarding = lastKeyAt?.let { confirmationSince - it < CONFIRMATION_GRACE_MS } == true
        check(pendingConfirmation.compareAndSet(null, deferred)) { "a confirmation is already pending" }
        try {
            return deferred.await()
        } finally {
            pendingConfirmation.set(null)
        }
    }

    private val pendingAnswer = AtomicReference<CompletableDeferred<String?>?>(null)
    private val answerBuffer = StringBuilder()

    /** A typed line for ask_user, read by [awaitControlKeys]' loop: Enter finishes it, Esc gives null. */
    suspend fun awaitAnswer(): String? {
        val deferred = CompletableDeferred<String?>()
        synchronized(answerBuffer) { answerBuffer.clear() }
        check(pendingAnswer.compareAndSet(null, deferred)) { "an answer is already pending" }
        try {
            return deferred.await()
        } finally {
            pendingAnswer.set(null)
        }
    }

    /** Feeds one key to a pending answer, echoing what's typed. */
    private fun answerKey(answer: CompletableDeferred<String?>, key: TurnKey?, esc: Boolean) {
        val w = jlineTerminal.writer()
        synchronized(answerBuffer) {
            when {
                esc -> { w.println(); answer.complete(null) }
                key == TurnKey.Enter -> { w.println(); answer.complete(answerBuffer.toString()) }
                key == TurnKey.Backspace -> if (answerBuffer.isNotEmpty()) { answerBuffer.setLength(answerBuffer.length - 1); w.print("\b \b") }
                key is TurnKey.Text -> { answerBuffer.append(key.ch); w.print(key.ch) }
            }
        }
        w.flush()
    }

    suspend fun awaitEsc() {
        val previousAttributes = jlineTerminal.enterRawMode()
        try {
            val nonBlockingReader = jlineTerminal.reader()
            while (currentCoroutineContext().isActive) {
                val ch = withContext(Dispatchers.IO) { nonBlockingReader.read(100) }
                if (ch == 27) return
            }
        } finally {
            jlineTerminal.attributes = previousAttributes
        }
    }

    suspend fun awaitControlKeys(toggleKey: Char, onToggle: suspend () -> Unit, onKey: (suspend (TurnKey) -> Unit)? = null) {
        val toggleLower = toggleKey.lowercaseChar().code
        val toggleUpper = toggleKey.uppercaseChar().code
        val previousAttributes = jlineTerminal.enterRawMode()
        // Bracketed paste: the terminal wraps a paste in markers, so its newlines don't each send a steer.
        if (onKey != null) setBracketedPaste(true)
        try {
            val nonBlockingReader = jlineTerminal.reader()
            val read: suspend (Long) -> Int = { t -> withContext(Dispatchers.IO) { nonBlockingReader.read(t) } }
            val decoder = onKey?.let { TurnKeyDecoder() }
            while (currentCoroutineContext().isActive) {
                val ch = read(100)
                if (ch == -2) onIdle() // before any branch: a pending confirmation or answer must not skip it
                val keyAt = if (ch >= 0) now().also { lastKeyAt = it } else 0L
                val confirmation = pendingConfirmation.get()
                val answer = pendingAnswer.get()
                if (decoder != null) {
                    if (ch == -2) { decoder.idle(); continue }
                    val pasted = decoder.pasting
                    val toggle = !pasted && (ch == toggleLower || ch == toggleUpper)
                    val action = if (toggle) KeyAction.Ignore else decoder.decode(ch, read)
                    if (answer != null && confirmation == null) {
                        // a pasted newline doesn't send the answer
                        val key = (action as? KeyAction.Key)?.key?.let { if (pasted && it == TurnKey.Enter) TurnKey.Text(' ') else it }
                        answerKey(answer, key, action == KeyAction.Interrupt)
                        continue
                    }
                    if (confirmation != null) {
                        // pasted text and the paste markers never answer a confirmation; nor does the toggle key
                        if (pasted || toggle || guarding && keyAt - confirmationSince < CONFIRMATION_GRACE_MS) { confirmationSince = keyAt; continue }
                        answer(confirmation, action)
                        continue
                    }
                    when {
                        toggle -> onToggle()
                        action == KeyAction.Interrupt -> return
                        action is KeyAction.Key -> onKey?.invoke(action.key)
                    }
                    continue
                }
                if (answer != null && confirmation == null) {
                    when {
                        ch == 27 -> answerKey(answer, null, esc = true)
                        ch == 13 || ch == 10 -> answerKey(answer, TurnKey.Enter, esc = false)
                        ch == 127 || ch == 8 -> answerKey(answer, TurnKey.Backspace, esc = false)
                        ch >= 32 -> answerKey(answer, TurnKey.Text(ch.toChar()), esc = false)
                    }
                    continue
                }
                if (confirmation != null) {
                    if (ch >= 0 && guarding && keyAt - confirmationSince < CONFIRMATION_GRACE_MS) { confirmationSince = keyAt; continue }
                    answerFor(ch.takeIf { it >= 0 }?.toChar(), enterOrEsc = ch == 13 || ch == 10 || ch == 27)?.let(confirmation::complete)
                    continue
                }
                when (ch) {
                    toggleLower, toggleUpper -> onToggle()
                    -2 -> {}
                    27 -> return
                }
            }
        } finally {
            // A paste still arriving when the turn ends lands at the next prompt, where JLine reads it as a paste too.
            if (onKey != null) setBracketedPaste(false)
            jlineTerminal.attributes = previousAttributes
        }
    }

    private fun answer(confirmation: CompletableDeferred<ConfirmAnswer>, action: KeyAction) {
        val ch = ((action as? KeyAction.Key)?.key as? TurnKey.Text)?.ch
        val enterOrEsc = action == KeyAction.Interrupt || action == KeyAction.Key(TurnKey.Enter)
        answerFor(ch, enterOrEsc)?.let(confirmation::complete)
    }

    /** The answer a key gives, or null to keep the prompt open: letters map by position, y/n alias YES/NO, Enter/Esc deny. */
    private fun answerFor(ch: Char?, enterOrEsc: Boolean): ConfirmAnswer? {
        if (enterOrEsc) return ConfirmAnswer.NO
        val c = ch?.lowercaseChar() ?: return null
        return when {
            c == 'y' -> ConfirmAnswer.YES.takeIf { it in offered }
            c == 'n' -> ConfirmAnswer.NO.takeIf { it in offered }
            c in 'a'..'z' && lettered -> offered.getOrNull(c - 'a')
            else -> null
        }
    }

    private fun setBracketedPaste(on: Boolean) {
        jlineTerminal.writer().print(if (on) "\u001b[?2004h" else "\u001b[?2004l")
        jlineTerminal.writer().flush()
    }

    fun close() = jlineTerminal.close()

    companion object {
        fun create(): SophiTerminal =
            // graphemeCluster(false): skip JLine's terminal capability auto-probe (a DA1-style
            // query sent to detect Unicode grapheme-cluster width support). Some terminals
            // (observed: iTerm2) reply after JLine's probe has already given up, so the reply
            // bytes leak into the first prompt as literal text. We don't need grapheme-cluster
            // detection for plain streamed chat text, so skipping the probe avoids the race.
            SophiTerminal(TerminalBuilder.builder().system(true).graphemeCluster(false).build())
    }
}
