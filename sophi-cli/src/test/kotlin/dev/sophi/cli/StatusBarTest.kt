package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.jline.terminal.impl.DumbTerminal
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking

/** A bar that records the states it is given instead of drawing. */
class RecordingStatusBar(initial: BarState = BarState(Activity.Idle, "Ask before writes", "off", null, null)) :
    StatusBar(DumbTerminal(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream()), true, { "Ask before writes" }, "off") {
    private var state = initial
    val activities = mutableListOf<Activity>()
    override fun update(change: (BarState) -> BarState) { state = change(state); activities += state.activity }
}

class StatusBarTest : FunSpec({
    val s = BarState(Activity.Running("plan 3 of 6"), "Ask before writes", "off", 18, 32_768)

    test("running") {
        barLine(s, 112) shouldBe "● Running · plan 3 of 6 · Ask before writes · Plan first · off · Context · 18% of 32k · /settings"
    }
    test("needs you and idle; no context part before the first round") {
        barLine(s.copy(activity = Activity.NeedsYou("permission")), 112) shouldStartWith "● Needs you · permission · "
        barLine(s.copy(activity = Activity.Idle, contextPct = null), 112) shouldBe "● Idle · Ask before writes · Plan first · off · /settings"
    }
    test("never wider than its width") {
        listOf(1, 10, 30).forEach { w -> plainWidth(barLine(s, w)) shouldBeLessThanOrEqual w }
    }
    test("every width from 0 to 40 fits and never throws") {
        (0..40).forEach { w ->
            listOf(s, s.copy(activity = Activity.NeedsYou("3 actions")), s.copy(activity = Activity.Idle, contextPct = null)).forEach {
                plainWidth(barLine(it, w)) shouldBeLessThanOrEqual w
            }
        }
    }
    test("a tool event never replaces Needs you") {
        val ny = s.copy(activity = Activity.NeedsYou("answer"))
        ny.runningTool("bash") shouldBe ny
        s.runningTool("bash") shouldBe s.copy(activity = Activity.Running("bash"))
        s.runningTool(null) shouldBe s.copy(activity = Activity.Running(null))
    }
    test("asking shows Needs you, then Running(null); restore puts back what it found, even when cancelled") {
        val bar = RecordingStatusBar(s)
        runBlocking { bar.asking("plan") { } }
        bar.activities shouldBe listOf(Activity.NeedsYou("plan"), Activity.Running(null))
        bar.activities.clear()
        runBlocking { bar.asking("plan", restore = true) { } }
        bar.activities shouldBe listOf(Activity.NeedsYou("plan"), Activity.Running(null))
        val idle = RecordingStatusBar()
        runCatching { runBlocking { idle.asking("plan", restore = true) { throw kotlinx.coroutines.CancellationException("x") } } }
        idle.activities shouldBe listOf(Activity.NeedsYou("plan"), Activity.Idle)
    }
    test("a dumb terminal gets no bar and show does nothing") {
        StatusBar(DumbTerminal(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream()), true, { "m" }, "off").show(s)
    }
    test("a disabled bar ignores show and update, and enabling it again on a dumb terminal still does not throw") {
        val bar = StatusBar(DumbTerminal(ByteArrayInputStream(ByteArray(0)), ByteArrayOutputStream()), false, { "m" }, "off")
        bar.show(s); bar.update { it }
        bar.enabled = true; bar.show(s)
        bar.enabled = false; bar.close()
    }
})
