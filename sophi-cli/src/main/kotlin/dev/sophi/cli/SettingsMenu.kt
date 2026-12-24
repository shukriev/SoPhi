package dev.sophi.cli

import dev.sophi.core.tools.BashSandbox
import dev.sophi.sdk.CostMeter
import dev.sophi.core.tools.DEFAULT_DOCKER_IMAGE
import dev.sophi.core.tools.SandboxMode
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val IGNORED = " (ignored)"

/** Rows the menu shows at once; it scrolls with the cursor so a short terminal isn't overrun. */
private const val VISIBLE_ROWS = 12

/** What the built-in default is for the live settings, so `d` can put the session back. */
private val LIVE_DEFAULTS = mapOf("sandbox" to "off", "network" to "true", "docker-image" to DEFAULT_DOCKER_IMAGE, "auto" to "false", "max-cost-usd" to "0", "status-bar" to "true")

/**
 * Reads and changes the CLI's settings: live ones ([Setting.live]) change this session at once,
 * every change is saved to [store] for the next start.
 */
class SettingsController(
    val store: CliSettingsStore,
    private val argv: List<String>,
    /** Each option's value this run ([effectiveValues]). */
    private val thisRun: Map<String, String>,
    /** Each option's help text, by key. */
    private val help: Map<String, String>,
    private val bashSandbox: BashSandbox?,
    private val autoToggle: ToggleableConfirmationPolicy?,
    val settings: List<Setting> = CLI_SETTINGS,
    /** False: no raw-mode terminal, so `/settings` lists instead of opening the menu. */
    val interactive: Boolean = false,
    /** The session's cost and budget; `max-cost-usd` sets [CostMeter.maxUsd]. */
    private val costMeter: CostMeter? = null,
    /** The model turns run with now. */
    private val currentModel: (() -> String)? = null,
    /** Switches the session to a model; the reason when it can't, and then nothing changed. */
    private val switchModel: (suspend (String) -> String?)? = null,
    /** The pinned status bar; `status-bar` turns it on or off. Null: this terminal has none. */
    private val statusBar: StatusBar? = null,
    /** The setup the session is on (null: none): a `model` choice is saved into it, not settings.json, and shown as its origin. */
    private val modelSetup: () -> String? = { null },
    private val saveModelToSetup: (setup: String, model: String) -> Unit = { _, _ -> },
    /** A change that applied but couldn't be saved: said, not failed. */
    private val warn: (String) -> Unit = {},
    /** The saved setups' names: `setup` takes only one of them. Null: not checked. */
    private val setupNames: (() -> List<String>)? = null,
) {
    /** Changed or reset in this session: their origin is no longer what the command line said. */
    private val touched = mutableSetOf<String>()

    fun help(s: Setting): String = help[s.key] ?: ""

    fun current(s: Setting): String = when (s.key) {
        "sandbox" -> bashSandbox?.mode?.name?.lowercase()
        "network" -> bashSandbox?.network?.toString()
        "docker-image" -> bashSandbox?.image
        "auto" -> autoToggle?.autoModeEnabled?.toString()
        "model" -> currentModel?.invoke()
        "status-bar" -> statusBar?.enabled?.toString()
        "max-cost-usd" -> costMeter?.let { m -> m.maxUsd?.let { usdText(it) } ?: "0" }
        else -> null
    } ?: store.saved()[s.key] ?: if (s.key in touched) "(default)" else thisRun[s.key] ?: ""

    /** Why the saved value is skipped at start, or null: it is used, or there is none. */
    fun ignoredReason(s: Setting): String? = store.saved()[s.key]?.let { store.validate(s, it) }

    /** [origin], and why a saved value that doesn't fit is not in use. */
    fun originText(s: Setting): String = ignoredReason(s)?.let { "saved, ignored: $it" } ?: origin(s)

    fun origin(s: Setting): String = when {
        s.key == "model" && modelSetup() != null && (s.key in touched || origin(s.key, argv, store) != "flag") -> "setup ${modelSetup()}"
        s.key !in touched -> origin(s.key, argv, store)
        s.key in store.saved() -> "saved"
        else -> "default"
    }

    /** Changed in this session and only takes effect when `sophi` starts again. */
    fun pendingRestart(s: Setting): Boolean = !s.live && s.key in touched

    /** Applies [raw] (live settings) and saves it; the reason when it doesn't fit or can't apply, and then nothing changed. */
    suspend fun commit(s: Setting, rawInput: String): String? {
        val raw = rawInput.trim()
        if (s.kind !is SettingKind.Choice && s.kind != SettingKind.Bool && raw.isEmpty()) return reset(s)
        store.validate(s, raw)?.let { return it }
        if (s.key == "setup") setupNames?.invoke()?.let { names -> if (raw !in names) return noSuchSetup(raw, names) }
        store.cannotSave()?.let { return it }
        val value = store.normalise(s, raw)
        if (s.live) apply(s.key, value)?.let { return it }
        // On a setup, settings.json's model would be ignored at every start (with a warning): the setup keeps it.
        val setup = if (s.key == "model") modelSetup() else null
        // the model is already switched (apply above): a failed save doesn't undo that, so it is a warning
        if (setup != null) try { saveModelToSetup(setup, value) } catch (e: Exception) { warn("switched to $value; couldn't save it to setup $setup: ${e.message}") }
        else store.save(s.key, value)?.let { return it }
        touched += s.key
        return null
    }

    /** Back to the built-in default: removed from the file, and a live setting applied now. */
    suspend fun reset(s: Setting): String? {
        store.cannotSave()?.let { return it }
        // No model is "the default" mid-session: a reset only stops saving it, the running model stays.
        if (s.live && s.key != "model") apply(s.key, LIVE_DEFAULTS.getValue(s.key))?.let { return it }
        store.reset(s.key)?.let { return it }
        touched += s.key
        return null
    }

    // set() may start a Docker container, which can take minutes on the first pull
    private suspend fun apply(key: String, value: String): String? = withContext(Dispatchers.IO) {
        if (key == "model") {
            val switch = switchModel ?: return@withContext "the model can't change in this session"
            return@withContext switch(value)
        }
        if (key == "max-cost-usd") {
            val meter = costMeter ?: return@withContext "there's no cost meter in this session"
            meter.maxUsd = value.toDouble().takeIf { it > 0 }
            return@withContext null
        }
        if (key == "status-bar") {
            val bar = statusBar ?: return@withContext "the status bar isn't available in this terminal"
            bar.enabled = value.toBoolean()
            return@withContext null
        }
        if (key == "auto") {
            val toggle = autoToggle ?: return@withContext "auto mode is fixed under --god-mode"
            toggle.autoModeEnabled = value.toBoolean()
            return@withContext null
        }
        val sb = bashSandbox ?: return@withContext "the bash sandbox isn't available in this session"
        when (key) {
            "sandbox" -> sb.set(mode = SandboxMode.valueOf(value.uppercase()))
            "network" -> sb.set(network = value.toBoolean())
            else -> sb.set(image = value)
        }
    }

    /** True when committing [value] to [s] starts a container, so the caller can say so first. */
    fun startsContainer(s: Setting, value: String): Boolean =
        (s.key == "sandbox" && value == "docker") ||
            (s.key in setOf("network", "docker-image") && bashSandbox?.mode == SandboxMode.DOCKER)

    /** The value as shown: booleans on/off. */
    fun shown(s: Setting): String = shownValue(s) + if (ignoredReason(s) != null) IGNORED else ""

    /** [shown] without the ignored marker: a saved value that isn't in use is what the file says, not what runs. */
    fun shownValue(s: Setting): String =
        (if (ignoredReason(s) != null) store.saved().getValue(s.key) else current(s))
            .let { if (s.kind == SettingKind.Bool) if (it == "true") "on" else if (it == "false") "off" else it else it }

    fun row(s: Setting): String {
        val value = shown(s)
        return "${s.key.padEnd(24)}${value.ifEmpty { "(unset)" }.padEnd(30)} [${origin(s)}]" + if (pendingRestart(s)) " (next start)" else ""
    }
}

/** The `/settings` screen as a state machine: keys in, text out. [redraw] shows a status before a slow commit. */
class SettingsMenu(private val ctl: SettingsController, private val width: () -> Int = { 112 }, private val height: () -> Int = { Int.MAX_VALUE }, private val home: String = System.getProperty("user.home").orEmpty(), private val redraw: (String) -> Unit = {}) : MenuScreen {
    private val settings = ctl.settings
    private var cursor = 0
    private var editing: StringBuilder? = null
    private var message: String? = null

    override suspend fun onKey(k: TurnKey) {
        val s = settings[cursor]
        val edit = editing
        if (edit != null) {
            when (k) {
                is TurnKey.Text -> if (k.ch != '\n' && k.ch != '\r') edit.append(k.ch)
                TurnKey.Backspace -> if (edit.isNotEmpty()) edit.setLength(edit.length - 1)
                TurnKey.Enter -> { editing = null; commit(s, edit.toString()) }
                else -> {}
            }
            return
        }
        message = null
        when (k) {
            TurnKey.Up -> cursor = (cursor - 1).coerceAtLeast(0)
            TurnKey.Down -> cursor = (cursor + 1).coerceAtMost(settings.size - 1)
            TurnKey.Enter -> when (val kind = s.kind) {
                SettingKind.Bool -> commit(s, (ctl.current(s) != "true").toString())
                is SettingKind.Choice -> commit(s, kind.values[(kind.values.indexOf(ctl.current(s)) + 1) % kind.values.size])
                else -> editing = StringBuilder(ctl.current(s).removeSurrounding("(", ")").takeUnless { it == "default" } ?: "")
            }
            TurnKey.Text('d') -> {
                if (LIVE_DEFAULTS[s.key]?.let { ctl.startsContainer(s, it) } == true) startingMessage()
                message = ctl.reset(s)?.let { "✗ $it" }
            }
            else -> {}
        }
    }

    /** Esc: cancels an edit (false, the menu stays) or closes the menu (true). */
    override fun onEsc(): Boolean {
        if (editing == null) return true
        editing = null
        return false
    }

    private fun startingMessage() { message = "Starting a container (the first run pulls the image; keys wait until it's done)…"; redraw(render()) }

    private suspend fun commit(s: Setting, value: String) {
        if (ctl.startsContainer(s, value)) startingMessage()
        message = ctl.commit(s, value)?.let { "✗ $it" }
    }

    /** Home as `~`. */
    private fun tilde(v: String): String {
        return if (home.isNotEmpty() && (v == home || v.startsWith(home + "/"))) "~" + v.removePrefix(home) else v
    }

    /** What the edit row shows in [room] columns: the label gives way first, then the typed value's head, so the end and `_` stay visible. */
    private fun editText(label: String, edit: CharSequence, room: Int): String {
        val typed = "${edit}_"
        val labelRoom = room - 2 - typed.length
        return when {
            labelRoom >= label.length -> "$label  $typed"
            labelRoom >= 3 -> cut(label, labelRoom) + "  " + typed
            room <= 1 -> typed.takeLast(room)
            else -> "…" + typed.takeLast(room - 1)
        }
    }

    /** How many rows to show, and whether the two blank lines fit, so title + rows + headers + help + footer stay under the terminal's height (at least one row). */
    private fun fit(): Triple<Int, Boolean, Boolean> {
        val limit = height() - 1
        val chrome = 3 + if (message != null) 1 else 0 // title, help, footer, message
        for (blanks in listOf(true, false)) for (n in minOf(VISIBLE_ROWS, settings.size) downTo 1) {
            val at = windowStart(cursor, n, settings.size)
            val headers = settings.subList(at, at + n).map { it.group }.zipWithNext().count { (a, b) -> a != b } + 1
            if (n + headers + chrome + (if (blanks) 2 else 0) <= limit) return Triple(n, blanks, true)
        }
        return Triple(1, false, message == null) // too short for all of it: the message outranks the help line
    }

    override fun render(): String = buildString {
        val w = minOf(width(), 112).coerceAtLeast(0)
        val indent = " ".repeat(minOf(2, w))
        val avail = (w - 2).coerceAtLeast(0)
        appendLine(paint(Role.P, cut("Settings", w)) + (if (w >= 11) "  " + paint(Role.F, cut(tilde(ctl.store.file.toString()), w - 10)) else ""))
        val (count, blanks, showHelp) = fit()
        if (blanks) appendLine()
        val first = windowStart(cursor, count, settings.size)
        var group: String? = null
        settings.subList(first, first + count).forEachIndexed { i, s ->
            if (s.group != group) { group = s.group; appendLine(paint(Role.F, cut("  ${s.group}", w))) }
            val here = first + i == cursor
            val edit = editing
            val inner = (w - 4).coerceAtLeast(0)
            val prefix = if (w < 4) (if (here) "  › " else "    ").take(w) else "  " + (if (here) paint(Role.P, "›") else " ") + " "
            if (here && edit != null) {
                appendLine(prefix + paint(Role.CODE, editText(s.label, edit, inner)))
            } else {
                val lw = minOf(24, inner)
                val vw = minOf(22, inner - lw)
                val label = cut(s.label, lw).padEnd(lw)
                val value = (if (ctl.ignoredReason(s) != null) cut(cut(tilde(ctl.shownValue(s)), (vw - IGNORED.length).coerceAtLeast(0)) + IGNORED, vw)
                    else cut(tilde(ctl.shownValue(s).ifEmpty { "(unset)" }), vw)).padEnd(vw)
                val key = cut(s.key, inner - lw - vw)
                appendLine(prefix + (if (here) paint(Role.CODE, label + value) else label + value) + paint(Role.F, key))
            }
        }
        val s = settings[cursor]
        if (blanks) appendLine()
        val help = run {
            val base = "${ctl.help(s).ifEmpty { s.key }} · [${ctl.originText(s)}]"
            val tail = if (s.live) "" else " (applies next start)"
            indent + if (2 + base.length + tail.length <= w) base + paint(Role.F, tail) else cut(base + tail, avail)
        }
        val shownMessage = message?.let { m -> indent + cut(m, avail).let { if (m.startsWith("✗")) paint(Role.DEL, it) else it } }
        append(listOfNotNull(help.takeIf { showHelp }, shownMessage, paint(Role.F, cut("↑↓ move · Enter change · d reset · Esc close · changes apply from the next turn", w))).joinToString("\n"))
    }
}

/** The first of [count] visible rows out of [size], keeping [cursor] near the middle. */
internal fun windowStart(cursor: Int, count: Int, size: Int) = (cursor - count / 2).coerceIn(0, size - count)

/** A full-screen menu driven by [runMenu]: keys in, text out. */
interface MenuScreen {
    suspend fun onKey(k: TurnKey)
    /** Esc: true closes the menu, false keeps it (an edit was cancelled). */
    fun onEsc(): Boolean
    fun render(): String
    /** True once a key has completed the menu (a picker's Enter); [runMenu] closes without waiting for Esc. */
    fun finished(): Boolean = false
}

/** Shows [screen] in [liveRegion] until Esc or [MenuScreen.finished] closes it; a resize redraws it without waiting for a key. */
suspend fun runMenu(screen: MenuScreen, input: InputSource, liveRegion: LiveRegion) = coroutineScope {
    val lock = Mutex() // keys and the resize poll both draw
    suspend fun draw() = lock.withLock { liveRegion.update(screen.render()) }
    draw()
    val poll = launch {
        var seen = liveRegion.columns() to liveRegion.rows()
        while (true) {
            delay(200)
            val now = liveRegion.columns() to liveRegion.rows()
            if (now != seen) { seen = now; draw() }
        }
    }
    while (true) {
        // the reader cancels itself from inside the key callback, so its loop ends before its next read and restores the terminal
        val reader = launch reader@{
            input.awaitControlKeys('\u0000', onToggle = {}) { k ->
                lock.withLock { screen.onKey(k); liveRegion.update(screen.render()) }
                if (screen.finished()) this@reader.cancel()
            }
        }
        reader.join()
        if (screen.finished() || screen.onEsc()) break
        draw()
    }
    poll.cancelAndJoin()
    liveRegion.clear()
}

/** 2.0 → `2`, 0.5 → `0.5`: dollars as the user would type them. */
private fun usdText(v: Double): String = v.toBigDecimal().stripTrailingZeros().toPlainString()
