package dev.sophi.flows

import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.tools.RiskLevel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json

class FromPlanTest : FunSpec({
    test("a 3-step plan becomes tool steps in order, minus dropped ones, between a manual start and an end") {
        val plan = ChangePlan("p1", 0, "tidy notes", "s1", reads = emptyList(), steps = listOf(
            PlanStep(1, "write_file", """{"path":"a.md","content":"A"}""", RiskLevel.CAUTION, false),
            PlanStep(2, "bash", """{"command":"rm b.md"}""", RiskLevel.DESTRUCTIVE, false),
            PlanStep(3, "github__create_issue", """{"title":"Notes tidied"}""", RiskLevel.CAUTION, false),
        ), status = PlanStatus.APPROVED, dropped = setOf(2))
        val f = flowFromPlan(plan, "Tidy notes")
        f.name shouldBe "Tidy notes"
        f.start.type shouldBe "manual"
        f.steps.map { it.id } shouldBe listOf("step1", "step3", "end")
        f.steps[0].tool shouldBe "write_file"
        f.steps[0].args.toString() shouldBe """{"path":"a.md","content":"A"}"""
        f.steps[0].label shouldBe "1. write_file"
        f.links.map { it.from to it.to } shouldBe listOf("step1" to "step3", "step3" to "end")
        Kinds.check(Kind.FLOW, Json.encodeToJsonElement(Flow.serializer(), f), isDiagram = { false }).shouldBeInstanceOf<Checked.Ok>()
    }
})
