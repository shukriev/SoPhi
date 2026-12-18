package dev.sophi.cli

import dev.sophi.core.tools.BashSandbox
import dev.sophi.sdk.CostMeter
import dev.sophi.core.tools.DEFAULT_DOCKER_IMAGE
import dev.sophi.core.tools.SandboxMode
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    fun origin(s: Setting): String = when {
        s.key !in touched -> origin(s.key, argv, store)
        s.key in store.saved() -> "saved"
        else -> "default"
    }

    /** Changed in this session and only takes effect when `sophi` starts again. */
    fun pendingRestart(s: Setting): Boolean = !s.live && s.key in touched

    /** Applies [raw] (live settings) and saves it; the reason when it doesn't fit or can't apply, and then nothing changed. */
    suspend fun commit(s: Setting, raw: String): String? {
        if (s.kind == SettingKind.Text && raw.isBlank()) return reset(s)
        store.validate(s, raw)?.let { return it }
        store.cannotSave()?.let { return it }
        val value = store.normalise(s, raw)
        if (s.live) apply(s.key, value)?.let { return it }
        store.save(s.key, value)?.let { return it }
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
    fun shown(s: Setting): String = current(s).let { if (s.kind == SettingKind.Bool) if (it == "true") "on" else if (it == "false") "off" else it else it }

    fun row(s: Setting): String {
        val value = shown(s)
        return "${s.key.padEnd(24)}${value.ifEmpty { "(unset)" }.padEnd(30)} [${origin(s)}]" + if (pendingRestart(s)) " (next start)" else ""
    }
}

/** The `/settings` screen as a state machine: keys in, text out. [redraw] shows a status before a slow commit. */
class SettingsMenu(private val ctl: SettingsController, private val width: () -> Int = { 112 }, private val home: String = System.getProperty("user.home").orEmpty(), private val redraw: (String) -> Unit = {}) {
    private val settings = ctl.settings
    private var cursor = 0
    private var editing: StringBuilder? = null
    private var message: String? = null

    suspend fun onKey(k: TurnKey) {
        val s = settings[cursor]
        val edit = editing
        if (edit != null) {
            when (k) {
                is TurnKey.Text -> edit.append(k.ch)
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
            TurnKey.Text('d') -> ctl.reset(s)?.let { message = "✗ $it" }
            else -> {}
        }
    }

    /** Esc: cancels an edit (false, the menu stays) or closes the menu (true). */
    fun onEsc(): Boolean {
        if (editing == null) return true
        editing = null
        return false
    }

    private suspend fun commit(s: Setting, value: String) {
        if (ctl.startsContainer(s, value)) { message = "Starting a container (the first run pulls the image; keys wait until it's done)…"; redraw(render()) }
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

    fun render(): String = buildString {
        val w = minOf(width(), 112).coerceAtLeast(0)
        val indent = " ".repeat(minOf(2, w))
        val avail = (w - 2).coerceAtLeast(0)
        appendLine(paint(Role.P, cut("Settings", w)) + (if (w >= 11) "  " + paint(Role.F, cut(tilde(ctl.store.file.toString()), w - 10)) else ""))
        appendLine()
        val first = (cursor - VISIBLE_ROWS / 2).coerceIn(0, (settings.size - VISIBLE_ROWS).coerceAtLeast(0))
        var group: String? = null
        settings.subList(first, (first + VISIBLE_ROWS).coerceAtMost(settings.size)).forEachIndexed { i, s ->
            if (s.group != group) { group = s.group; appendLine(paint(Role.F, cut("  ${s.group}", w))) }
            val here = first + i == cursor
            val edit = editing
            val inner = (w - 4).coerceAtLeast(0)
            val prefix = if (w < 4) "  › ".take(w) else "  " + (if (here) paint(Role.P, "›") else " ") + " "
            if (here && edit != null) {
                appendLine(prefix + paint(Role.CODE, editText(s.label, edit, inner)))
            } else {
                val lw = minOf(24, inner)
                val vw = minOf(22, inner - lw)
                val label = cut(s.label, lw).padEnd(lw)
                val value = cut(tilde(ctl.shown(s).ifEmpty { "(unset)" }), vw).padEnd(vw)
                val key = cut(s.key, inner - lw - vw)
                appendLine(prefix + (if (here) paint(Role.CODE, label + value) else label + value) + paint(Role.F, key))
            }
        }
        val s = settings[cursor]
        appendLine()
        val base = "${ctl.help(s).ifEmpty { s.key }} · [${ctl.origin(s)}]"
        val tail = if (s.live) "" else " (applies next start)"
        append(indent)
        if (2 + base.length + tail.length <= w) append(base).append(paint(Role.F, tail))
        else append(cut(base + tail, avail))
        message?.let { m ->
            append("\n").append(indent)
            append(cut(m, avail).let { if (m.startsWith("✗")) paint(Role.DEL, it) else it })
        }
        append("\n").append(paint(Role.F, cut("↑↓ move · Enter change · d reset · Esc close · changes apply from the next turn", w)))
    }
}

/** Shows [menu] in [liveRegion] until Esc closes it. */
suspend fun runSettingsMenu(menu: SettingsMenu, input: InputSource, liveRegion: LiveRegion) {
    liveRegion.update(menu.render())
    while (true) {
        input.awaitControlKeys('\u0000', onToggle = {}) { k -> menu.onKey(k); liveRegion.update(menu.render()) }
        if (menu.onEsc()) break
        liveRegion.update(menu.render())
    }
    liveRegion.clear()
}

/** 2.0 → `2`, 0.5 → `0.5`: dollars as the user would type them. */
private fun usdText(v: Double): String = v.toBigDecimal().stripTrailingZeros().toPlainString()
