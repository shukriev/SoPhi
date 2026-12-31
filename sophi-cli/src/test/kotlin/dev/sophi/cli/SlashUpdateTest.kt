package dev.sophi.cli

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

class SlashUpdateTest : FunSpec({
    afterTest { PendingInstall.msi = null }

    fun run(update: (suspend ((String) -> Unit) -> UpdateOutcome)?): List<String> {
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"), update = update) { out += it }
        runBlocking { handler.handle("/update", AgentSession(id = "s")) }
        return out
    }

    test("/update prints every outcome line") {
        run { UpdateOutcome(listOf("a", "b")) } shouldBe listOf("a", "b")
    }

    test("a failed update reads as a warning, a good one is plain") {
        withDslPalette { run { UpdateOutcome(listOf("nope"), failed = true) } shouldBe listOf(paint(Role.WARN, "nope")) }
        withDslPalette { run { UpdateOutcome(listOf("ok")) } shouldBe listOf("ok") }
    }

    test("progress prints before the outcome lines") {
        run { progress -> progress("Downloading x…"); UpdateOutcome(listOf("done")) } shouldBe listOf("Downloading x…", "done")
    }

    test("a pending msi is remembered for /restart") {
        val p = Path.of("/tmp/sophi.msi")
        run { UpdateOutcome(listOf("a"), pendingMsi = p) }
        PendingInstall.msi shouldBe p
    }

    test("without an updater it says so") {
        run(null) shouldBe listOf("Updating isn't available here.")
    }
})
