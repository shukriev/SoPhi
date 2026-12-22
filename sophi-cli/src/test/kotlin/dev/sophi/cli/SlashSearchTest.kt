package dev.sophi.cli

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.FileSessionManager
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking

class SlashSearchTest : FunSpec({
    test("/search finds past sessions") {
        val sessions = FileSessionManager(tempdir().toPath())
        sessions.save(AgentSession("past", title = "Ledger chat").apply { append(EntryRole.USER, "we chose Postgres") })
        val out = mutableListOf<String>()
        val handler = SlashHandler(sessions, null, AgentConfig(model = "m")) { out += it }
        runBlocking {
            handler.handle("/search postgres", AgentSession(id = "s"))
            out.joinToString("\n") shouldContain "Ledger chat"
            out.clear()
            handler.handle("/search", AgentSession(id = "s"))
        }
        out.single() shouldBe "Usage: /search <words>"
    }

    test("/search shows report hits after session hits") {
        val sessions = FileSessionManager(tempdir().toPath())
        sessions.save(AgentSession("past", title = "Heron chat").apply { append(EntryRole.USER, "herons nest where?") })
        val reports = dev.sophi.core.reports.ReportStore(tempdir().toPath())
        reports.save("Heron census", "research", "Herons nest in reeds.", emptyList(), null, "m")
        val out = mutableListOf<String>()
        val handler = SlashHandler(sessions, null, AgentConfig(model = "m"), reports = reports) { out += it }
        runBlocking { handler.handle("/search herons", AgentSession(id = "s")) }
        val text = out.joinToString("\n")
        text shouldContain "Heron chat"
        text shouldContain "report "
        (text.indexOf("Heron chat") < text.indexOf("report ")) shouldBe true
    }

    test("/search with only report hits still prints them") {
        val reports = dev.sophi.core.reports.ReportStore(tempdir().toPath())
        reports.save("Heron census", "research", "Herons nest in reeds.", emptyList(), null, "m")
        val out = mutableListOf<String>()
        val handler = SlashHandler(FileSessionManager(tempdir().toPath()), null, AgentConfig(model = "m"), reports = reports) { out += it }
        runBlocking { handler.handle("/search herons", AgentSession(id = "s")) }
        out.joinToString("\n") shouldContain "report "
    }

    test("/search with no hits says so, naming reports only when there is a report store") {
        val out = mutableListOf<String>()
        val sessions = FileSessionManager(tempdir().toPath())
        runBlocking {
            SlashHandler(sessions, null, AgentConfig(model = "m")) { out += it }.handle("/search nothing", AgentSession(id = "s"))
            SlashHandler(sessions, null, AgentConfig(model = "m"), reports = dev.sophi.core.reports.ReportStore(tempdir().toPath())) { out += it }
                .handle("/search nothing", AgentSession(id = "s"))
        }
        out shouldBe listOf("No sessions mention: nothing", "No past sessions or reports mention: nothing")
    }
})
