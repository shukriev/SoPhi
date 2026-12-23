package dev.sophi.cli

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.BashSandbox
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.DockerSandbox
import dev.sophi.core.tools.SandboxMode
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

private val ROWS = listOf(
    CLI_SETTINGS.single { it.key == "sandbox" },
    CLI_SETTINGS.single { it.key == "network" },
    CLI_SETTINGS.single { it.key == "auto" },
    CLI_SETTINGS.single { it.key == "max-tokens" },
)

class SettingsMenuTest : FunSpec({
    class Fixture(root: Path = tempdir().toPath(), godMode: Boolean = false) {
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        val sandbox = BashSandbox(root)
        val toggle = if (godMode) null else ToggleableConfirmationPolicy(ConfirmationPolicy.ALLOW_ALL, ConfirmationPolicy.DENY_ALL, autoModeEnabled = false)
        val controller = SettingsController(
            store, argv = emptyList(), thisRun = mapOf("max-tokens" to "4096"), help = mapOf("network" to "Let sandboxed bash use the network"),
            bashSandbox = sandbox, autoToggle = toggle, settings = ROWS,
        )
        val menu = SettingsMenu(controller)
        suspend fun keys(vararg k: TurnKey) = k.forEach { menu.onKey(it) }
    }

    test("Down moves the cursor, render marks it and shows its help") {
        val f = Fixture()
        f.menu.render().lines().first { it.startsWith("  › ") } shouldContain "Sandbox"
        f.keys(TurnKey.Down)
        val text = f.menu.render()
        text.lines().first { it.startsWith("  › ") } shouldContain "Network"
        text shouldContain "Let sandboxed bash use the network"
    }

    test("the menu is grouped: title with the file, group headers, label value key columns, help with origin, footer") {
        val f = SettingsController(CliSettingsStore(Path.of("/x/settings.json")) {}, emptyList(), mapOf("max-tokens" to "4096"), emptyMap(), null, null)
        val menu = SettingsMenu(f)
        val lines = menu.render().lines()
        lines[0] shouldBe "Settings  " + f.store.file
        lines[1] shouldBe ""
        lines[2] shouldBe "  MODEL"
        lines[3] shouldContain "  › Model"
        lines.last() shouldBe "↑↓ move · Enter change · d reset · Esc close · changes apply from the next turn"
        lines.single { "[default]" in it } shouldBe "  model · [default]"
        lines.filter { it.startsWith("    ") && "Provider" in it }.single().let { it.indexOf("Provider") shouldBe 4; it shouldContain "provider" }
        lines.none { it.length > 112 } shouldBe true
        runBlocking { repeat(f.settings.indexOfFirst { it.key == "sandbox" }) { menu.onKey(TurnKey.Down) } }
        menu.render().lines().let { l -> l.indexOf("  SAFETY") shouldBe l.indexOfFirst { "Sandbox" in it } - 1 }
    }

    test("the menu never throws or overflows at 1 to 40 columns, browsing or editing") {
        val ctl = SettingsController(CliSettingsStore(Path.of("/x/settings.json")) {}, emptyList(), emptyMap(), emptyMap(), null, null)
        for (w in 1..40) runBlocking {
            val menu = SettingsMenu(ctl, { w })
            menu.render().lines().forEach { (plainWidth(it) <= w) shouldBe true }
            repeat(4) { menu.onKey(TurnKey.Down) } // context-window-tokens-ish: an editable row
            menu.onKey(TurnKey.Enter)
            "abcdefghijklmnopqrstuvwxyz0123456789".forEach { menu.onKey(TurnKey.Text(it)) }
            menu.render().lines().forEach { (plainWidth(it) <= w) shouldBe true }
        }
    }

    test("editing keeps the cursor and the newest characters visible at 24 columns") {
        val ctl = SettingsController(CliSettingsStore(Path.of("/x/settings.json")) {}, emptyList(), emptyMap(), emptyMap(), null, null)
        val menu = SettingsMenu(ctl, { 24 })
        runBlocking {
            menu.onKey(TurnKey.Enter) // model: text
            ('a'..'z').forEach { menu.onKey(TurnKey.Text(it)) }
            "0123456789ABCD".forEach { menu.onKey(TurnKey.Text(it)) }
        }
        val row = menu.render().lines().first { it.startsWith("  › ") }
        row.endsWith("_") shouldBe true
        row shouldContain "…"
        row shouldContain "ABCD_"
        (row.length <= 24) shouldBe true
    }

    test("label, value and key columns line up on every setting row, the cursor row and on/off values included") {
        val ctl = SettingsController(CliSettingsStore(Path.of("/x/settings.json")) {}, emptyList(), mapOf("max-tokens" to "4096", "guardian" to "true", "trust-read-only-hints" to "false"), emptyMap(), null, null)
        val menu = SettingsMenu(ctl)
        runBlocking { repeat(CLI_SETTINGS.indexOfFirst { it.key == "trust-read-only-hints" } - 1) { menu.onKey(TurnKey.Down) } } // guardian is on screen, off the cursor
        val rows = menu.render().lines().drop(2).filter { l -> CLI_SETTINGS.any { l.endsWith(it.key) && (l.startsWith("    ") || l.startsWith("  › ")) && !l.startsWith("    ·") } }
        (rows.size >= 10) shouldBe true
        rows.forEach { r ->
            val s = CLI_SETTINGS.filter { r.endsWith(it.key) }.maxBy { it.key.length }
            r.substring(4, 28).trimEnd() shouldBe s.label
            r.substring(28, 50).trimEnd() shouldBe ctl.shown(s).ifEmpty { "(unset)" }
            r.substring(50) shouldBe s.key
        }
        rows.any { it.substring(28, 50).trimEnd() == "on" } shouldBe true
        rows.any { it.startsWith("  › ") } shouldBe true
    }

    test("Enter on a Bool flips it, applies it live and saves it") {
        val f = Fixture()
        runBlocking { f.keys(TurnKey.Down, TurnKey.Enter) }
        f.sandbox.network shouldBe false
        f.store.saved() shouldBe mapOf("network" to "false")
        f.menu.render() shouldContain "Network"
    }

    test("Enter on a Choice cycles to the next value") {
        val f = Fixture()
        runBlocking { f.keys(TurnKey.Enter) }
        if (dev.sophi.core.tools.nativeSandboxProblem(dev.sophi.core.tools.HostOs.current, network = true) == null) {
            f.sandbox.mode shouldBe SandboxMode.NATIVE
            f.store.saved()["sandbox"] shouldBe "native"
        }
    }

    test("Int edit: Enter, Backspace x4, type 42, Enter saves 42 and marks next start") {
        val f = Fixture()
        runBlocking {
            f.keys(TurnKey.Down, TurnKey.Down, TurnKey.Down, TurnKey.Enter)
            f.menu.render() shouldContain "4096_"
            f.keys(TurnKey.Backspace, TurnKey.Backspace, TurnKey.Backspace, TurnKey.Backspace, TurnKey.Text('4'), TurnKey.Text('2'), TurnKey.Enter)
        }
        f.store.saved() shouldBe mapOf("max-tokens" to "42")
        f.menu.render() shouldContain "[saved]"
    }

    test("a bad Int shows the error and saves nothing") {
        val f = Fixture()
        runBlocking { f.keys(TurnKey.Down, TurnKey.Down, TurnKey.Down, TurnKey.Enter, TurnKey.Text('x'), TurnKey.Enter) }
        f.menu.render() shouldContain "✗ max-tokens is a whole number"
        f.store.saved() shouldBe emptyMap()
    }

    test("Esc during an edit cancels it and keeps the menu open; a second Esc closes") {
        val f = Fixture()
        runBlocking { f.keys(TurnKey.Down, TurnKey.Down, TurnKey.Down, TurnKey.Enter, TurnKey.Text('9')) }
        f.menu.onEsc() shouldBe false
        f.menu.render() shouldNotContain "_"
        f.menu.onEsc() shouldBe true
        f.store.saved() shouldBe emptyMap()
    }

    test("a refused switch shows the reason and keeps the old value") {
        val f = Fixture(root = tempdir().toPath().resolve("a:b").createDirectories())
        runBlocking { f.controller.commit(ROWS[0], "docker") } shouldBe "a workspace path with ':' can't be mounted in Docker"
        f.sandbox.mode shouldBe SandboxMode.OFF
        f.store.saved() shouldBe emptyMap()
    }

    test("status-bar commits to the bar and reset turns it back on") {
        val bar = StatusBar(org.jline.terminal.impl.DumbTerminal(java.io.ByteArrayInputStream(ByteArray(0)), java.io.ByteArrayOutputStream()), true, { "m" }, "off")
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        val ctl = SettingsController(store, emptyList(), emptyMap(), emptyMap(), null, null, statusBar = bar)
        val row = CLI_SETTINGS.single { it.key == "status-bar" }
        runBlocking { ctl.commit(row, "false") } shouldBe null
        bar.enabled shouldBe false
        ctl.current(row) shouldBe "false"
        runBlocking { ctl.reset(row) } shouldBe null
        bar.enabled shouldBe true
        runBlocking { SettingsController(store, emptyList(), emptyMap(), emptyMap(), null, null).commit(row, "false") } shouldBe "the status bar isn't available in this terminal"
    }

    test("d resets to the default") {
        val f = Fixture()
        runBlocking { f.keys(TurnKey.Down, TurnKey.Enter) }
        f.sandbox.network shouldBe false
        runBlocking { f.keys(TurnKey.Text('d')) }
        f.sandbox.network shouldBe true
        f.store.saved() shouldBe emptyMap()
    }

    test("an empty text value resets the setting") {
        val f = Fixture()
        val system = CLI_SETTINGS.single { it.key == "system" }
        runBlocking { f.controller.commit(system, "be brief") } shouldBe null
        runBlocking { f.controller.commit(system, "") } shouldBe null
        f.store.saved() shouldBe emptyMap()
    }

    test("starting a container says keys wait until it's done").config(enabled = dev.sophi.core.tools.SeatbeltSandbox.available) {
        val f = Fixture(root = tempdir().toPath().resolve("a:b").createDirectories())
        f.sandbox.set(SandboxMode.SEATBELT) shouldBe null
        val shown = mutableListOf<String>()
        val menu = SettingsMenu(f.controller) { shown += it }
        runBlocking { menu.onKey(TurnKey.Enter) }
        shown.single() shouldContain "keys wait until it's done"
    }

    test("auto under god mode reports it is fixed") {
        val f = Fixture(godMode = true)
        runBlocking { f.controller.commit(ROWS[2], "true") } shouldBe "auto mode is fixed under --god-mode"
    }

    test("/settings opens the menu: Down Enter Esc saves once and closes") {
        val f = Fixture()
        val input = ScriptedInputSource(emptyList())
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"),
            settings = SettingsController(f.store, emptyList(), emptyMap(), emptyMap(), f.sandbox, f.toggle, ROWS, interactive = true),
            input = input) { out += it }
        runBlocking {
            val job = async { handler.handle("/settings", AgentSession(id = "s")) }
            input.type(TurnKey.Down, TurnKey.Enter)
            repeat(20) { yield() }
            input.signalEsc()
            job.await()
        }
        f.store.saved() shouldBe mapOf("network" to "false")
    }

    test("/settings max-tokens 2048 saves it and says it applies next start") {
        val f = Fixture()
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"), settings = f.controller) { out += it }
        runBlocking { handler.handle("/settings max-tokens 2048", AgentSession(id = "s")) }
        f.store.saved() shouldBe mapOf("max-tokens" to "2048")
        out.joinToString("\n") shouldContain "next start"
    }

    test("/settings sandbox docker with a ':' workspace reports the reason and saves nothing") {
        val f = Fixture(root = tempdir().toPath().resolve("a:b").createDirectories())
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"), settings = f.controller) { out += it }
        runBlocking { handler.handle("/settings sandbox docker", AgentSession(id = "s")) }
        out.joinToString("\n") shouldContain "can't be mounted in Docker"
        f.store.file.exists() shouldBe false
    }

    test("/settings without a terminal lists every setting") {
        val f = Fixture()
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"), settings = f.controller) { out += it }
        runBlocking { handler.handle("/settings", AgentSession(id = "s")) }
        out.joinToString("\n") shouldContain "max-tokens"
    }

    class ModelFixture(switchResult: String? = null) {
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        var model = "a"
        val switched = mutableListOf<String>()
        val meter = dev.sophi.sdk.CostMeter({ m ->
            dev.sophi.sdk.ModelInfo("anthropic", m, null, null, 1_000_000.0, 0.0, null, false, false, false, null)
        }, maxUsd = 0.5)
        val modelRow = CLI_SETTINGS.single { it.key == "model" }
        val budgetRow = CLI_SETTINGS.single { it.key == "max-cost-usd" }
        val controller = SettingsController(
            store, argv = emptyList(), thisRun = emptyMap(), help = emptyMap(),
            bashSandbox = null, autoToggle = null, settings = listOf(modelRow, budgetRow),
            costMeter = meter, currentModel = { model },
            switchModel = { id -> switchResult ?: null.also { switched += id; model = id } },
        )
    }

    test("a model switch goes through switchModel and is saved") {
        val f = ModelFixture()
        runBlocking { f.controller.commit(f.modelRow, "b") } shouldBe null
        f.switched shouldBe listOf("b")
        f.store.saved()["model"] shouldBe "b"
        f.controller.current(f.modelRow) shouldBe "b"
    }

    test("a failed switch saves nothing") {
        val f = ModelFixture(switchResult = "b isn't on the server")
        runBlocking { f.controller.commit(f.modelRow, "b") } shouldBe "b isn't on the server"
        f.store.saved().containsKey("model") shouldBe false
    }

    test("resetting model removes it from the file without switching") {
        val f = ModelFixture()
        runBlocking { f.controller.commit(f.modelRow, "b") }
        runBlocking { f.controller.reset(f.modelRow) } shouldBe null
        f.store.saved().containsKey("model") shouldBe false
        f.switched shouldBe listOf("b")
        f.model shouldBe "b"
    }

    test("raising max-cost-usd lets the next turn run") {
        val f = ModelFixture()
        f.meter.record("a", dev.sophi.ai.api.TokenUsage(1, 0))
        (f.meter.overBudget() != null) shouldBe true
        f.controller.current(f.budgetRow) shouldBe "0.5"
        runBlocking { f.controller.commit(f.budgetRow, "2") } shouldBe null
        f.meter.overBudget() shouldBe null
        f.store.saved()["max-cost-usd"] shouldBe "2"
        runBlocking { f.controller.commit(f.budgetRow, "0") } shouldBe null
        f.meter.maxUsd shouldBe null
    }

    test("/model shows the live model and window, and /model <id> switches") {
        val f = ModelFixture()
        var window = 32_000
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "a"),
            settings = f.controller, contextWindowTokens = window,
            live = { AgentConfig(model = f.model) to window }) { out += it }
        runBlocking {
            handler.handle("/model", AgentSession(id = "s"))
            window = 16_000
            handler.handle("/model b", AgentSession(id = "s"))
            handler.handle("/model", AgentSession(id = "s"))
        }
        out.first() shouldContain "model: a (32000 tokens)"
        f.switched shouldBe listOf("b")
        out.last() shouldContain "model: b (16000 tokens)"
    }

    fun bare(json: String? = null, thisRun: Map<String, String> = emptyMap()): SettingsController {
        val file = tempdir().toPath().resolve("settings.json")
        json?.let { file.toFile().writeText(it) }
        return SettingsController(CliSettingsStore(file) {}, emptyList(), thisRun, emptyMap(), null, null)
    }

    test("the menu fits the terminal height: at 16 rows at most 15 lines for every cursor position, and 3..24 never throws") {
        for (h in 3..24) {
            val menu = SettingsMenu(bare(), { 80 }, { h })
            runBlocking {
                repeat(CLI_SETTINGS.size) {
                    val lines = menu.render().lines()
                    lines.count { it.startsWith("  › ") } shouldBe 1
                    (lines.size <= maxOf(h - 1, 5)) shouldBe true
                    if (h == 16) (lines.size <= 15) shouldBe true
                    menu.onKey(TurnKey.Down)
                }
            }
        }
    }

    test("a newline typed or pasted while editing is dropped") {
        val ctl = bare()
        val menu = SettingsMenu(ctl)
        runBlocking {
            repeat(CLI_SETTINGS.indexOfFirst { it.key == "base-url" }) { menu.onKey(TurnKey.Down) }
            menu.onKey(TurnKey.Enter)
            listOf('a', '\n', '\r', 'b').forEach { menu.onKey(TurnKey.Text(it)) }
            menu.onKey(TurnKey.Enter)
        }
        ctl.store.saved()["base-url"] shouldBe "ab"
        runBlocking { ctl.commit(CLI_SETTINGS.single { it.key == "base-url" }, "  http://x \n") } shouldBe null
        ctl.store.saved()["base-url"] shouldBe "http://x"
    }

    test("a saved value that fails validation is shown as ignored, with the reason in the help line") {
        val ctl = bare("""{"context-window-tokens":"abc"}""")
        val menu = SettingsMenu(ctl)
        runBlocking { repeat(CLI_SETTINGS.indexOfFirst { it.key == "context-window-tokens" }) { menu.onKey(TurnKey.Down) } }
        val lines = menu.render().lines()
        lines.first { it.startsWith("  › ") } shouldContain "abc (ignored)"
        lines.first { "[saved, ignored: " in it } shouldContain "context-window-tokens is a whole number"
    }

    test("Enter on an empty number resets it like an empty text") {
        val ctl = bare("""{"max-tokens":"5","max-cost-usd":"2"}""")
        val tokens = CLI_SETTINGS.single { it.key == "max-tokens" }
        runBlocking { ctl.commit(tokens, "") } shouldBe null
        ctl.store.saved() shouldBe mapOf("max-cost-usd" to "2")
        runBlocking { ctl.commit(tokens, "99999999999") } shouldBe "max-tokens is too large"
        runBlocking { ctl.commit(CLI_SETTINGS.single { it.key == "hub-port" }, "70000") } shouldNotBe null
    }

    test("only the cursor row gets the marker, at every width, below 4 columns too") {
        for (w in 1..4) {
            val rows = SettingsMenu(bare(), { w }).render().lines().filter { it.contains("›") || it.isNotBlank() }
            rows.count { it.contains("›") } shouldBe (if (w >= 3) 1 else 0)
        }
        SettingsMenu(bare(), { 4 }).render().lines().filter { it.startsWith(" ") && !it.startsWith("  ›") && it.isNotBlank() }.none { "›" in it } shouldBe true
    }

    // set(DOCKER) refuses without a running Docker, so there is no Docker mode to test
    test("d on network in Docker mode says a container starts, like Enter does").config(enabled = DockerSandbox.available) {
        val root = tempdir().toPath()
        val sb = BashSandbox(root)
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        val ctl = SettingsController(store, emptyList(), emptyMap(), emptyMap(), sb, null)
        val shown = mutableListOf<String>()
        val menu = SettingsMenu(ctl) { shown += it }
        // only the message before the reset is under test
        runBlocking {
            repeat(CLI_SETTINGS.indexOfFirst { it.key == "network" }) { menu.onKey(TurnKey.Down) }
            sb.set(SandboxMode.DOCKER)
            menu.onKey(TurnKey.Text('d'))
        }
        shown.firstOrNull().orEmpty() shouldContain "Starting a container"
    }

    test("the menu redraws on its own when the terminal is resized") {
        val width = java.util.concurrent.atomic.AtomicInteger(60)
        val out = StringBuffer()
        val region = LiveRegion(out, { 30 }) { width.get() }
        val input = ScriptedInputSource(emptyList())
        runBlocking {
            val job = launch(kotlinx.coroutines.Dispatchers.Default) { runMenu(SettingsMenu(bare(), { region.columns() }, { region.rows() }), input, region) }
            kotlinx.coroutines.withTimeout(5000) {
                while ("Settings" !in out) kotlinx.coroutines.delay(20)
                val before = out.split("Settings").size
                width.set(40)
                while (out.split("Settings").size == before) kotlinx.coroutines.delay(20)
            }
            input.signalEsc()
            job.join()
        }
    }

    test("runMenu returns when the screen finishes after a key, without Esc") {
        val out = StringBuffer()
        val region = LiveRegion(out, { 30 }) { 60 }
        val screen = object : MenuScreen {
            var done = false
            override suspend fun onKey(k: TurnKey) { if (k == TurnKey.Enter) done = true }
            var escAsked = false
            override fun onEsc(): Boolean { escAsked = true; return true }
            override fun render() = "PICKER"
            override fun finished() = done
        }
        var cancelled = false
        val input = object : InputSource by ScriptedInputSource(emptyList()) {
            override suspend fun awaitControlKeys(toggleKey: Char, onToggle: suspend () -> Unit, onKey: (suspend (TurnKey) -> Unit)?) {
                try {
                    onKey!!(TurnKey.Down); onKey(TurnKey.Enter)
                    kotlinx.coroutines.awaitCancellation()
                } finally { cancelled = true }
            }
        }
        runBlocking { kotlinx.coroutines.withTimeout(1000) { runMenu(screen, input, region) } }
        ("PICKER" in out) shouldBe true
        out.toString().endsWith("PICKER\r\u001b[2K") shouldBe true // cleared last
        screen.escAsked shouldBe false
        cancelled shouldBe true
    }

    test("with a message showing, heights 3..24 still stay within the five-line floor") {
        for (h in 3..24) {
            val menu = SettingsMenu(bare(), { 80 }, { h })
            runBlocking {
                repeat(CLI_SETTINGS.indexOfFirst { it.key == "context-window-tokens" }) { menu.onKey(TurnKey.Down) }
                listOf(TurnKey.Enter, TurnKey.Text('x'), TurnKey.Enter).forEach { menu.onKey(it) }
            }
            val lines = menu.render().lines()
            lines.any { "✗" in it } shouldBe true
            (lines.size <= maxOf(h - 1, 5)) shouldBe true
        }
    }

    test("a 20-character invalid saved value still shows the ignored marker inside the value column") {
        val ctl = bare("""{"context-window-tokens":"abcdefghijklmnopqrst"}""")
        val menu = SettingsMenu(ctl)
        runBlocking { repeat(CLI_SETTINGS.indexOfFirst { it.key == "context-window-tokens" }) { menu.onKey(TurnKey.Down) } }
        val row = menu.render().lines().first { it.startsWith("  › ") }
        row.substring(28, 50) shouldContain "(ignored)"
        row.substring(50) shouldBe "context-window-tokens"
    }

    test("a live setting with an invalid saved value shows the saved value as ignored, not the running one") {
        val ctl = SettingsController(CliSettingsStore(tempdir().toPath().resolve("settings.json").also { it.toFile().writeText("""{"sandbox":"bogus"}""") }) {},
            emptyList(), emptyMap(), emptyMap(), BashSandbox(tempdir().toPath()), null)
        val menu = SettingsMenu(ctl)
        runBlocking { repeat(ctl.settings.indexOfFirst { it.key == "sandbox" }) { menu.onKey(TurnKey.Down) } }
        val row = menu.render().lines().first { "Sandbox" in it }
        row shouldContain "bogus (ignored)"
        row shouldNotContain "off"
    }
})
