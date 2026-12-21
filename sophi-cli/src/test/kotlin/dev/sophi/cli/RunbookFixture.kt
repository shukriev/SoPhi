package dev.sophi.cli

import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.dryrun.PlanRead
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.tools.Reach
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.sdk.RuntimeBuilder
import dev.sophi.sdk.SophiRuntime
import io.kotest.engine.spec.tempdir
import io.mockk.mockk

internal class IdpTool(override val name: String, private val where: Reach, private val result: String = "ok") : Tool {
    val calls = mutableListOf<String>()
    override val description = "fake"
    override val parametersJson = "{}"
    override fun riskLevel(argumentsJson: String) = if (where == Reach.OUTSIDE_CHANGE) RiskLevel.DESTRUCTIVE else RiskLevel.SAFE
    override fun reach(argumentsJson: String) = where
    override suspend fun execute(argumentsJson: String): String { calls += argumentsJson; return result }
}

internal val IDP_USERS = """[{"name":"Ari Novak","id":"u-105"},{"name":"Quinn Tempest","id":"u-104"}]"""

internal val QUINN_PLAN = ChangePlan(
    id = "plan_q", createdAtMs = 1, task = "offboard Quinn Tempest", sessionId = "s",
    reads = listOf(PlanRead("idp__list_users", "{}", IDP_USERS, false)),
    steps = listOf(PlanStep(1, "idp__disable_user", """{"user_id":"u-104"}""", RiskLevel.DESTRUCTIVE, false)),
)

internal class RunbookFixture(val rt: SophiRuntime, val disable: IdpTool, val runbooksDir: java.nio.file.Path)

/** A plan-first runtime with idp tools, the `plan_q` plan pending, and no model. */
internal fun io.kotest.core.TestConfiguration.runbookFixture(): RunbookFixture {
    val disable = IdpTool("idp__disable_user", Reach.OUTSIDE_CHANGE)
    val rbDir = tempdir().toPath()
    val rt = RuntimeBuilder().apply {
        provider = mockk<LLMProvider>(); sessionsDir = tempdir().toPath(); model = "m"
        tool(IdpTool("idp__list_users", Reach.OUTSIDE_READ, IDP_USERS)); tool(disable)
        planFirst(PlanFirst.OUTSIDE, dir = tempdir().toPath()); runbooks(rbDir)
    }.contextWindowTokens(100_000).build()
    rt.planFirst!!.store.save(QUINN_PLAN)
    return RunbookFixture(rt, disable, rbDir)
}
