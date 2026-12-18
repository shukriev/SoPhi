package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.jline.terminal.Size
import org.jline.terminal.Terminal
import org.jline.terminal.impl.ExternalTerminal
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** The bar against real JLine output (an xterm-256color ExternalTerminal), not synthetic lines. */
class StatusBarTerminalTest : FunSpec({
    val idle = BarState(Activity.Idle, "Ask before writes", "off", null, null)
    class Rig(cols: Int = 80, rows: Int = 24) {
        val out = ByteArrayOutputStream()
        val term = ExternalTerminal("t", "xterm-256color", ByteArrayInputStream(ByteArray(0)), out, Charsets.UTF_8).also { it.setSize(Size(cols, rows)) }
        val bar = StatusBar(term, true, { "Ask before writes" }, "off")
        fun written(): String = out.toString(Charsets.UTF_8).also { out.reset() }
    }

    test("off clears the bar's row and gives the screen back; on again pins the last row once more") {
        val r = Rig()
        r.bar.show(idle); r.written()
        r.bar.close()
        val off = r.written()
        off shouldContain "\u001b[1;24r"   // region back to the full screen
        off shouldContain "\u001b[K"       // the old row is cleared
        r.bar.enabled = true
        r.written() shouldContain "\u001b[1;23r"   // the last row is reserved again
        r.bar.close()
    }

    test("a resize redraws the bar at the new width") {
        val r = Rig()
        r.bar.show(idle); r.written()
        r.term.setSize(Size(40, 24))
        r.term.raise(Terminal.Signal.WINCH)
        val after = r.written()
        after shouldContain "Idle"
        after shouldContain "…"
        after shouldNotContain "/settings"
        r.bar.close()
    }

    test("a tool name with an escape or a newline cannot reach the pinned row") {
        val line = barLine(idle.copy(activity = Activity.Running("a\u001b[31mb\nc")), 112)
        line shouldNotContain "\u001b"
        line shouldNotContain "\n"
    }
})
