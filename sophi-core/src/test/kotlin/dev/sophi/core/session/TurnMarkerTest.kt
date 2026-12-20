package dev.sophi.core.session

import dev.sophi.core.agent.TurnEvent
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists

class TurnMarkerTest : FunSpec({
    lateinit var manager: FileSessionManager
    lateinit var dir: java.nio.file.Path

    beforeTest {
        dir = createTempDirectory("sophi-turn-marker")
        manager = FileSessionManager(dir)
    }

    fun marker(updatedAfterStartMs: Long = 120_000, pid: Long = 4242) = TurnMarker(
        request = "rename the report", startedAt = 2_000, updatedAt = 1_000 + updatedAfterStartMs,
        pid = pid, processStartedAt = 1_000,
        inFlight = listOf(TurnMarker.Call("c2", "write_file", """{"path":"b.md"}""")),
        finished = listOf(TurnMarker.Call("c1", "read_file", """{"path":"a.md"}""")),
    )

    test("a marker round-trips through the file manager and is removed with the session") {
        manager.markTurn("s1", marker())
        manager.turnMarkers() shouldBe mapOf("s1" to marker())
        manager.delete("s1")
        dir.resolve("s1.turn.json").exists() shouldBe false
        manager.turnMarkers() shouldBe emptyMap()
    }

    test("markTurn(null) clears it, and markers don't show up as sessions") {
        manager.markTurn("s1", marker())
        manager.list().shouldBeEmpty()
        manager.markTurn("s1", null)
        manager.turnMarkers() shouldBe emptyMap()
    }

    test("trackTurn keeps the in-flight call while it runs and clears the marker when the turn ends") {
        var seen: TurnMarker? = null
        trackTurn(manager, "s1", "do it") { onEvent ->
            onEvent(TurnEvent.ToolCallStarted("read_file", "{}", "c1"))
            onEvent(TurnEvent.ToolCallFinished("read_file", "ok", callId = "c1"))
            onEvent(TurnEvent.ToolCallStarted("write_file", "{\"x\":1}", "c2"))
            seen = manager.turnMarkers()["s1"]
        }
        seen!!.request shouldBe "do it"
        seen!!.inFlight shouldBe listOf(TurnMarker.Call("c2", "write_file", "{\"x\":1}"))
        seen!!.finished shouldBe listOf(TurnMarker.Call("c1", "read_file", "{}"))
        seen!!.pid shouldBe ProcessHandle.current().pid()
        manager.turnMarkers() shouldBe emptyMap()
    }

    test("trackTurn clears the marker when the turn fails too: only a dead process leaves one") {
        shouldThrow<IllegalStateException> { trackTurn(manager, "s1", "x") { error("boom") } }
        manager.turnMarkers() shouldBe emptyMap()
    }

    test("only markers whose process is gone count as interrupted") {
        manager.markTurn("dead", marker(pid = 1))
        manager.markTurn("alive", marker(pid = 2))
        val list = manager.interruptedTurns(alive = { pid, _ -> pid == 2L })
        list shouldHaveSize 1
        list.single().sessionId shouldBe "dead"
    }

    test("this process's own running turn is not interrupted") {
        manager.markTurn("mine", marker().copy(pid = ThisProcess.pid, processStartedAt = ThisProcess.startedAt))
        manager.interruptedTurns().shouldBeEmpty()
    }

    test("crash loop: the process died within 60 s of starting") {
        marker(updatedAfterStartMs = 59_000).crashLoop shouldBe true
        marker(updatedAfterStartMs = 61_000).crashLoop shouldBe false
    }

    test("the continuation repeats the request, names the call in flight and says to check it, not repeat it") {
        val text = marker().continuation()
        text shouldContain "rename the report"
        text shouldContain "write_file"
        text shouldContain "b.md"
        text shouldContain "read_file"
        text shouldContain "check"
        val none = marker().copy(inFlight = emptyList(), finished = emptyList()).continuation()
        none shouldNotContain "in the middle of"
    }
})
