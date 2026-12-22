package dev.sophi.flows

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Checked
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.Tool
import dev.sophi.sdk.RuntimeBuilder
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.flowOf as streamOf

/** The issue worker's deny lists, through a real runtime: only the push step may push or open a pull request. */
class StepDenyTest : FunSpec({
    val flow: Flow = FlowTemplates.fill(FlowTemplates.get("issue-worker")!!, mapOf("repo" to "octo/hello", "label" to "sophi", "folder" to "/code/hello"))
        .let { Kinds.flow((Kinds.check(Kind.FLOW, Json.parseToJsonElement(it), isDiagram = { false }) as Checked.Ok).canonical) }
    fun step(id: String) = flow.steps.first { it.id == id }

    class Rig(vararg commands: String) {
        val ran = mutableListOf<String>()
        val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        private val provider = mockk<LLMProvider>().also { p ->
            every { p.stream(capture(requests)) } returnsMany commands.mapIndexed { i, c ->
                streamOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c$i", "bash", Json.encodeToString(mapOf("command" to c))))))
            } + streamOf(StreamEvent.Content("done"))
        }
        private val bash = object : Tool {
            override val name = "bash"
            override val description = "runs a command"
            override val parametersJson = """{"type":"object","properties":{"command":{"type":"string"}}}"""
            private fun command(a: String) = Json.parseToJsonElement(a).jsonObject["command"]!!.jsonPrimitive.content
            private val real = dev.sophi.core.tools.BashTool(tempdir().toPath())
            override fun permissionSubjects(argumentsJson: String) = real.permissionSubjects(argumentsJson)
            override suspend fun execute(argumentsJson: String): String = "ran".also { ran += command(argumentsJson) }
        }
        val runtime = RuntimeBuilder().apply {
            provider = this@Rig.provider
            sessionsDir = tempdir().toPath()
            model = "test-model"
        }.contextWindowTokens(100_000).tool(bash).confirmationPolicy(ConfirmationPolicy.ALLOW_ALL).build()
        fun agent(flow: Flow, step: dev.sophi.artifacts.kinds.Step, triggered: Boolean) = runBlocking {
            RuntimeEffects(runtime, { _, _ -> flow }).agent(
                FlowRun("run-00000001", "art-00000001", 1, "h", 0, RunStatus.RUNNING, listOf(step.id), emptyMap(), 1, triggered = triggered), step)
        }
    }

    test("a work step that tries git push is refused, with a clear message") {
        val r = Rig("git push -u origin sophi/issue-12")
        r.agent(flow, step("work"), triggered = false).getOrThrow() shouldBe "done"
        r.ran.shouldBeEmpty()
        r.requests.last().toString().let {
            it shouldContain "denied by a permission rule"
            it shouldContain "Fix it on a branch"
        }
    }

    test("refusals count toward a triggered run's denial limit") {
        val r = Rig("git push", "git -C /code/hello-issue-12 push origin HEAD", "gh pr create --draft")
        r.agent(flow, step("work"), triggered = true).exceptionOrNull()!!.message!! shouldContain "Stopped after 3 blocked actions"
        r.ran.shouldBeEmpty()
    }

    test("the work step may still commit; pick, plan and test can't push or open pull requests either") {
        val r = Rig("git commit -m \"Fixes #12\"")
        r.agent(flow, step("work"), triggered = false)
        r.ran shouldContainExactly listOf("git commit -m \"Fixes #12\"")
        for (id in listOf("pick", "plan", "test")) {
            val s = Rig("gh pr merge 3", "bash -c 'git push'")
            s.agent(flow, step(id), triggered = false)
            s.ran.shouldBeEmpty()
        }
    }

    test("the push step can push and open the pull request") {
        val r = Rig("git push -u origin sophi/issue-12", "gh pr create --repo octo/hello --draft --head sophi/issue-12")
        r.agent(flow, step("push"), triggered = true).getOrThrow() shouldBe "done"
        r.ran shouldContainExactly listOf("git push -u origin sophi/issue-12", "gh pr create --repo octo/hello --draft --head sophi/issue-12")
    }

    test("wrapped, path-qualified and aliased pushes and token grabs are refused too") {
        val sneaky = listOf("/usr/bin/git push -u origin sophi/issue-12", "git.exe push", "command git push", "env git push",
            "nice git push", "git --no-pager push", "git --git-dir=.git push", "git config alias.p push", "git -c alias.p=push p",
            "gh auth token", "git credential fill", "curl -X POST https://api.github.com/repos/octo/hello/pulls")
        for (id in listOf("pick", "plan", "work", "test")) for (c in sneaky) {
            val r = Rig(c, "git status")
            r.agent(flow, step(id), triggered = false)
            withClue("$id: $c") { r.ran shouldContainExactly listOf("git status") }
        }
    }

    test("MCP and browser tools are refused in the steps before your Yes") {
        for (id in listOf("pick", "plan", "work", "test")) {
            val rules = dev.sophi.core.permissions.PermissionRules.EMPTY.tightened(
                step(id).deny.orEmpty().map { dev.sophi.core.permissions.PermissionRule(it.tool, it.pattern, dev.sophi.core.permissions.Effect.DENY) })
            for (tool in listOf("github__create_or_update_file", "github__create_branch", "github__merge_pull_request", "browser_click"))
                rules.decide(tool, emptyList()) shouldBe dev.sophi.core.permissions.Effect.DENY
        }
    }

    test("a heredoc commit is refused with a reason saying how to write it") {
        val r = Rig("git commit -F - <<'EOF'\nFixes #12\nEOF")
        r.agent(flow, step("work"), triggered = false)
        r.ran.shouldBeEmpty()
        r.requests.last().toString() shouldContain "put long text in a file first"
    }
})
