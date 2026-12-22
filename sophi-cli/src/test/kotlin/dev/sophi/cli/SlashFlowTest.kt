package dev.sophi.cli

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Kind
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.RiskLevel
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.mockk
import kotlinx.coroutines.runBlocking

class SlashFlowTest : FunSpec({
    fun plan(id: String, session: String, approvedAt: Long?, status: PlanStatus) = ChangePlan(id, 0, "tidy notes", session, reads = emptyList(),
        steps = listOf(PlanStep(1, "write_file", """{"path":"a.md"}""", RiskLevel.CAUTION, false)), status = status, approvedAtMs = approvedAt)

    test("/flow save turns this chat's newest approved plan into a flow artifact") {
        val store = ArtifactStore(tempdir().toPath())
        val plans = listOf(plan("p1", "s", 1, PlanStatus.DONE), plan("p2", "s", 2, PlanStatus.APPROVED), plan("p3", "other", 3, PlanStatus.DONE),
            plan("p4", "s", null, PlanStatus.PENDING))
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"),
            flowSave = { session, name -> saveLastPlanAsFlow(plans, session, store, name) }) { out += it }
        runBlocking { handler.handle("/flow save Tidy", AgentSession(id = "s")) }
        out.single() shouldStartWith "Saved flow art-"
        val meta = store.list().single()
        meta.kind shouldBe Kind.FLOW
        meta.title shouldBe "Tidy"
        meta.sessionId shouldBe "s"
    }

    test("/flow save with no approved plan says so; /flow alone shows usage") {
        val out = mutableListOf<String>()
        val handler = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "m"),
            flowSave = { session, name -> saveLastPlanAsFlow(emptyList(), session, ArtifactStore(tempdir().toPath()), name) }) { out += it }
        runBlocking { handler.handle("/flow save", AgentSession(id = "s")); handler.handle("/flow", AgentSession(id = "s")) }
        out[0] shouldContain "No approved plan in this chat yet"
        out[1] shouldContain "Usage: /flow save"
    }
})
