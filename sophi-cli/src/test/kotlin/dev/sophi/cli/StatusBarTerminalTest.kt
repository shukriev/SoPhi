package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.ints.shouldBeGreaterThan
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

    test("a resize writes nothing on the signal thread; the next writer redraws the bar at the new width") {
        val r = Rig()
        r.bar.show(idle); r.written()
        r.term.setSize(Size(40, 24))
        r.term.raise(Terminal.Signal.WINCH)
        r.written() shouldBe ""   // the handler only marks the bar; a draw here could interleave with the main thread's bytes
        r.bar.show(idle)
        val after = r.written()
        after shouldContain "Idle"
        after shouldContain "…"
        after shouldNotContain "/settings"
        r.bar.close()
    }

    test("a live region's update redraws a resized bar first, in the same thread's bytes") {
        val r = Rig()
        r.bar.show(idle); r.written()
        val sink = StringBuilder()
        val live = LiveRegion(sink, width = { 40 }).also { it.beforeWrite = r.bar::redrawIfResized }
        r.term.setSize(Size(40, 24))
        r.term.raise(Terminal.Signal.WINCH)
        live.update("hello")
        val after = r.written()
        after shouldContain "Idle"        // the bar was redrawn by the writer's own update
        after shouldNotContain "/settings"
        sink.toString() shouldBe "hello"
        r.bar.close()
    }

    test("inside readLine a resize leaves the bar redrawn at the new width, not JLine's inverse ellipsis") {
        val out = ByteArrayOutputStream()
        val keys = java.io.PipedOutputStream()
        val term = ExternalTerminal("t", "xterm-256color", java.io.PipedInputStream(keys), out, Charsets.UTF_8).also { it.setSize(Size(100, 24)) }
        val bar = StatusBar(term, true, { "Ask before writes" }, "off")
        val st = SophiTerminal(term).also { it.afterResize = bar::refresh }
        bar.show(idle)
        val line = java.util.concurrent.CompletableFuture.supplyAsync { st.readLine("> ") }
        val until = System.currentTimeMillis() + 5_000
        while (!out.toString(Charsets.UTF_8).endsWith("> ") && System.currentTimeMillis() < until) Thread.sleep(10)
        out.reset()
        term.setSize(Size(40, 24))
        term.raise(Terminal.Signal.WINCH)
        val after = out.toString(Charsets.UTF_8)
        keys.write("\n".toByteArray()); keys.flush()
        line.get(5, java.util.concurrent.TimeUnit.SECONDS)
        // JLine's own redraw of the old text ends in an inverse ellipsis; the last thing written on the bar row must be our plain one.
        val lastDraw = after.substringAfterLast("\u001b[24;1H")
        lastDraw shouldContain "…"
        lastDraw shouldNotContain "\u001b[7m"
        bar.close()
    }

    test("Ctrl-Z then fg (SIGCONT) marks the bar; the next writer redraws it, and close hands the signal back") {
        val r = Rig()
        r.bar.show(idle); r.written()
        r.term.raise(Terminal.Signal.CONT)
        r.written() shouldBe ""   // marked only, nothing drawn on the signal thread
        r.bar.redrawIfResized()
        val drawn = r.written()
        drawn shouldContain "Idle"
        drawn shouldNotContain "\u001b[1;25r"   // Status.reset()'s bare, off-by-one scroll region
        // every scroll-region change sits inside a cursor save/restore, or it homes the cursor
        Regex("\u001b\\[[0-9;]*r").findAll(drawn).forEach { m ->
            drawn.substring(0, m.range.first).let { it.lastIndexOf("\u001b7") shouldBeGreaterThan it.lastIndexOf("\u001b8") }
        }
        r.term.raise(Terminal.Signal.CONT)
        r.bar.close(); r.written()
        r.term.raise(Terminal.Signal.CONT)
        r.written() shouldBe ""
    }

    test("a resize while a prompt waits for a key is redrawn on awaitControlKeys' idle tick") {
        val out = ByteArrayOutputStream()
        val keys = java.io.PipedOutputStream()
        val term = ExternalTerminal("t", "xterm-256color", java.io.PipedInputStream(keys), out, Charsets.UTF_8).also { it.setSize(Size(100, 24)) }
        val bar = StatusBar(term, true, { "Ask before writes" }, "off")
        val st = SophiTerminal(term).also { it.onIdle = bar::redrawIfResized }
        bar.show(idle)
        kotlinx.coroutines.runBlocking {
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { st.awaitControlKeys('t', {}, {}) }
            delay(300)
            out.reset()
            term.setSize(Size(40, 24))
            term.raise(Terminal.Signal.WINCH)
            val until = System.currentTimeMillis() + 3_000
            while (!out.toString(Charsets.UTF_8).contains("Idle") && System.currentTimeMillis() < until) delay(50)
            job.cancelAndJoin()
        }
        val after = out.toString(Charsets.UTF_8)
        after shouldContain "Idle"
        after shouldNotContain "/settings"
        bar.close()
    }

    test("a resize is redrawn on the idle tick while a confirmation is pending too") {
        val out = ByteArrayOutputStream()
        val keys = java.io.PipedOutputStream()
        val term = ExternalTerminal("t", "xterm-256color", java.io.PipedInputStream(keys), out, Charsets.UTF_8).also { it.setSize(Size(100, 24)) }
        val bar = StatusBar(term, true, { "Ask before writes" }, "off")
        val st = SophiTerminal(term).also { it.onIdle = bar::redrawIfResized }
        bar.show(idle)
        kotlinx.coroutines.runBlocking {
            val keysJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { st.awaitControlKeys('t', {}) }
            val ask = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { st.awaitConfirmation(listOf(ConfirmAnswer.YES, ConfirmAnswer.NO)) }
            delay(300)
            out.reset()
            term.setSize(Size(40, 24))
            term.raise(Terminal.Signal.WINCH)
            val until = System.currentTimeMillis() + 3_000
            while (!out.toString(Charsets.UTF_8).contains("Idle") && System.currentTimeMillis() < until) delay(50)
            ask.cancelAndJoin(); keysJob.cancelAndJoin()
        }
        out.toString(Charsets.UTF_8) shouldContain "Idle"
        bar.close()
    }

    test("inside readLine, Ctrl-Z then fg re-pins the bar with a cursor-safe redraw") {
        val out = ByteArrayOutputStream()
        val keys = java.io.PipedOutputStream()
        val term = ExternalTerminal("t", "xterm-256color", java.io.PipedInputStream(keys), out, Charsets.UTF_8).also { it.setSize(Size(100, 24)) }
        val bar = StatusBar(term, true, { "Ask before writes" }, "off")
        val st = SophiTerminal(term).also { it.afterResize = bar::refresh; it.afterResume = bar::resume }
        bar.show(idle)
        val line = java.util.concurrent.CompletableFuture.supplyAsync { st.readLine("> ") }
        val until = System.currentTimeMillis() + 5_000
        while (!out.toString(Charsets.UTF_8).endsWith("> ") && System.currentTimeMillis() < until) Thread.sleep(10)
        out.reset()
        term.raise(Terminal.Signal.CONT)
        val after = out.toString(Charsets.UTF_8)
        keys.write("\n".toByteArray()); keys.flush()
        line.get(5, java.util.concurrent.TimeUnit.SECONDS)
        after shouldContain "Idle"
        after shouldNotContain "\u001b[1;25r"
        bar.close()
    }

    test("a tool name with an escape or a newline cannot reach the pinned row") {
        val line = barLine(idle.copy(activity = Activity.Running("a\u001b[31mb\nc")), 112)
        line shouldNotContain "\u001b"
        line shouldNotContain "\n"
    }
})
