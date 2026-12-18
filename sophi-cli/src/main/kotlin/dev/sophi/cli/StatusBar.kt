package dev.sophi.cli

import org.jline.terminal.Terminal
import org.jline.utils.AttributedString
import org.jline.utils.Status

sealed interface Activity {
    data object Idle : Activity
    data class Running(val what: String?) : Activity
    data class NeedsYou(val what: String) : Activity
}

data class BarState(val activity: Activity, val mode: String, val planFirst: String, val contextPct: Int?, val windowTokens: Int?)

/** The bar's text, cut to [width] columns: what SoPhi is doing, the permission mode, plan-first and the context used. */
internal fun barLine(state: BarState, width: Int): String {
    val parts = mutableListOf<Pair<Role, String>>()
    when (val a = state.activity) {
        is Activity.Running -> { parts += Role.P to "●"; parts += Role.F to " Running" + (a.what?.let { " · ${modelLine(it)}" } ?: "") }
        is Activity.NeedsYou -> { parts += Role.BAR to "●"; parts += Role.NY to " Needs you · ${a.what}" }
        Activity.Idle -> { parts += Role.F to "●"; parts += Role.F to " Idle" }
    }
    parts += (if (state.mode == "God mode") Role.DEL else Role.F) to " · ${state.mode}"
    var rest = " · Plan first · ${state.planFirst}"
    if (state.contextPct != null && state.windowTokens != null) rest += " · Context · ${state.contextPct}% of ${state.windowTokens / 1000}k"
    parts += Role.F to "$rest · /settings"
    val plain = parts.joinToString("") { it.second }
    var shown = if (plain.length <= width) plain else if (width <= 1) plain.take(width.coerceAtLeast(0)) else plain.take(width - 1) + "…"
    return buildString {
        for ((role, text) in parts) {
            if (shown.isEmpty()) break
            val piece = shown.take(text.length)
            shown = shown.drop(piece.length)
            append(paint(role, piece))
        }
    }
}

/** A tool started or finished: Running, unless a prompt is open (a sibling call's event must not hide it). */
internal fun BarState.runningTool(what: String?): BarState = if (activity is Activity.NeedsYou) this else copy(activity = Activity.Running(what))

/**
 * Runs [block] (a prompt a person answers) with the bar saying `Needs you · [what]`; afterwards, even when cancelled, the bar
 * says Running(null), or what it said before when [restore] (the caller is not inside a running turn).
 */
internal suspend inline fun <T> StatusBar?.asking(what: String, restore: Boolean = false, block: () -> T): T {
    var before: Activity = Activity.Running(null)
    this?.update { if (restore) before = it.activity; it.copy(activity = Activity.NeedsYou(what)) }
    try { return block() } finally { this?.update { it.copy(activity = before) } }
}

/**
 * The pinned last row (JLine's [Status]): what SoPhi is doing and what a person can change. Updated from several threads,
 * so every draw is synchronized; a disabled bar, or a terminal that can't pin a row, never touches the terminal.
 */
open class StatusBar(
    private val terminal: Terminal,
    enabled: Boolean,
    private val modeNow: () -> String,
    private val planFirst: String,
) {
    private var status: Status? = null
    private var state = BarState(Activity.Idle, modeNow(), planFirst, null, null)

    @Volatile
    private var on = false

    var enabled: Boolean
        get() = on
        set(value) = synchronized(this) {
            on = value
            if (value) { attach(); show(state) } else close()
        }

    // Nothing is drawn until the first show: a start that fails before the REPL leaves the terminal untouched.
    init { on = enabled; if (enabled) attach() }

    private var winch: Terminal.SignalHandler? = null

    private var cont: Terminal.SignalHandler? = null

    @Volatile
    private var resized = false

    @Volatile
    private var resetRow = false

    private fun attach() {
        if (status != null || terminal.type == Terminal.TYPE_DUMB || terminal.type == Terminal.TYPE_DUMB_COLOR) return
        status = Status.getStatus(terminal)
        // A resize outside readLine (mid-turn, in /settings) would otherwise clear the row and never redraw it. JLine runs this on its
        // signal thread, where a draw could interleave with the main thread's bytes: so only mark; the next writer (show, LiveRegion, refresh) redraws.
        winch = terminal.handle(Terminal.Signal.WINCH) { resized = true }
        // Ctrl-Z then fg: the shell may have reset the scroll region and the row; the next draw re-pins it. Inside readLine JLine's own CONT handler takes over.
        cont = terminal.handle(Terminal.Signal.CONT) { resetRow = true } // marked only, like WINCH: the next writer redraws
    }

    @Synchronized
    open fun show(state: BarState) {
        this.state = state
        val s = status?.takeIf { enabled } ?: return
        if (resized) { resized = false; s.resize() }
        if (resetRow) { resetRow = false; s.hide() } // not Status.reset(): that sends a bare, off-by-one scroll region and homes the cursor
        s.update(listOf(AttributedString.fromAnsi(barLine(state, consoleWidth(terminal.width)))))
    }

    @Synchronized
    open fun update(change: (BarState) -> BarState) = show(change(state).copy(mode = modeNow()))

    /** For a writer about to put its own bytes on the terminal: draws the bar at the new width if a resize is waiting. */
    open fun redrawIfResized() { if (resized || resetRow) show(state) }

    /**
     * Redraws at the current width now; for the one caller that already holds the reader's monitor (see [SophiTerminal.afterResize]).
     * ponytail: JLine's own resize+redisplay inside readLine still draws the old-width text on the signal thread for an instant
     * before this redraw overwrites it (JLine-internal locks, no public hook); a bare println wait with no key poll, if one is
     * ever added, would also need to call [redrawIfResized].
     */
    @Synchronized
    open fun resume() { if (status != null && enabled) { resetRow = true; show(state) } }

    @Synchronized
    open fun refresh() { if (status != null && enabled) { resized = true; show(state) } }

    @Synchronized
    open fun close() {
        // hide() first: it clears the row and forgets the drawn text, so a later enable pins the row again.
        status?.let { it.hide(); it.close(); terminal.flush() }
        status = null
        winch?.let { terminal.handle(Terminal.Signal.WINCH, it) }
        winch = null
        cont?.let { terminal.handle(Terminal.Signal.CONT, it) }
        cont = null
    }
}
