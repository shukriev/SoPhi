package dev.sophi.cli

import com.github.ajalt.clikt.testing.test
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.InterruptedTurn
import dev.sophi.core.session.TurnMarker
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class ResumeCommandTest : FunSpec({
    val now = 10_000_000L
    fun turn(id: String, processAge: Long = 120_000, inFlight: Boolean = true, taskId: String? = null) = InterruptedTurn(id, TurnMarker(
        request = "rename the report\nand mail it", startedAt = now - 3 * 3_600_000, updatedAt = 1_000 + processAge,
        pid = 999_999_999L, processStartedAt = 1_000,
        inFlight = if (inFlight) listOf(TurnMarker.Call("c1", "write_file", "{}")) else emptyList(), taskId = taskId,
    ))

    test("the start line counts interrupted sessions and points at sophi resume; nothing when there are none") {
        interruptedStartLine(0).shouldBeNull()
        interruptedStartLine(1) shouldBe "1 interrupted session (SoPhi stopped mid-turn) — sophi resume to see it"
        interruptedStartLine(2) shouldBe "2 interrupted sessions (SoPhi stopped mid-turn) — sophi resume to see them"
    }

    test("the listing names each session, its request, the call in flight and a crash loop") {
        val text = interruptedListing(listOf(turn("s1"), turn("s2", processAge = 5_000, inFlight = false, taskId = "task_1")), { if (it == "s1") "Report" else null }, now)
        text shouldContain "s1"
        text shouldContain "Report"
        text shouldContain "3 h ago"
        text shouldContain "rename the report"
        text shouldNotContain "and mail it" // first line only
        text shouldContain "in the middle of: write_file"
        text shouldContain "scheduled"
        text shouldContain "within a minute of starting"
        text shouldContain "sophi resume <id>"
        interruptedListing(emptyList(), { null }, now) shouldBe "No interrupted sessions."
    }

    test("sophi resume lists, and --forget drops one") {
        val dir = tempdir().toPath()
        val sessions = FileSessionManager(dir)
        sessions.markTurn("s1", turn("s1").marker)
        ResumeCommand().test("--sessions-dir $dir").output shouldContain "rename the report"
        ResumeCommand().test("--sessions-dir $dir --forget s1").output shouldContain "Forgot"
        sessions.turnMarkers() shouldBe emptyMap()
        ResumeCommand().test("--sessions-dir $dir").output shouldContain "No interrupted sessions."
    }

    test("a turn resumed too often is listed with the note, and sophi resume <id> refuses it") {
        val dir = tempdir().toPath()
        val m = turn("s1").marker.copy(resumes = TurnMarker.MAX_RESUMES)
        interruptedListing(listOf(InterruptedTurn("s1", m)), { null }, now) shouldContain TurnMarker.NOT_RESUMABLE_NOTE
        FileSessionManager(dir).markTurn("s1", m)
        val r = ResumeCommand().test("--sessions-dir $dir s1")
        r.statusCode shouldBe 1
        r.output shouldContain TurnMarker.NOT_RESUMABLE_NOTE
        r.output shouldContain "--forget s1"
    }
})
