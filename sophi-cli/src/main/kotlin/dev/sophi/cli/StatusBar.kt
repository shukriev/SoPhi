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
        is Activity.Running -> { parts += Role.P to "●"; parts += Role.F to " Running" + (a.what?.let { " · $it" } ?: "") }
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
    var enabled: Boolean = false
        set(value) {
            synchronized(this) {
                field = value
                if (value) {
                    if (status == null && terminal.type != Terminal.TYPE_DUMB && terminal.type != Terminal.TYPE_DUMB_COLOR) status = Status.getStatus(terminal)
                    show(state)
                } else close()
            }
        }

    init { this.enabled = enabled }

    @Synchronized
    open fun show(state: BarState) {
        this.state = state
        val s = status?.takeIf { enabled } ?: return
        s.update(listOf(AttributedString.fromAnsi(barLine(state, consoleWidth(terminal.width)))))
    }

    @Synchronized
    open fun update(change: (BarState) -> BarState) = show(change(state).copy(mode = modeNow()))

    @Synchronized
    open fun close() {
        status?.close()
        status = null
    }
}
