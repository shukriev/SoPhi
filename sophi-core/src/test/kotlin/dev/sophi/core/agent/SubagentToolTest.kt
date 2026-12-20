package dev.sophi.core.agent

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

private const val TEST_CONTEXT_WINDOW = 100_000
private const val RESUME_FOOTER = "\n\n(subagent session "

class SubagentToolTest : FunSpec({

    val explore = AgentDefinition(
        name = "explore",
        description = "Read-only search",
        systemPrompt = "You search code.",
        allowedTools = listOf("read_file")
    )
    val recursive = AgentDefinition(
        name = "recursive",
        description = "Can delegate further",
        systemPrompt = "You can delegate.",
        allowedTools = listOf("delegate_to_subagent")
    )

    val readTool = object : Tool {
        override val name = "read_file"
        override val description = "Reads a file"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "file contents"
    }

    fun writeTool() = object : Tool {
        override val name = "write_file"
        override val description = "Writes a file"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "written"
    }

    fun buildTool(
        definitions: List<AgentDefinition>,
        provider: LLMProvider,
        sessionsDir: Path,
        fullRegistry: ToolRegistry = ToolRegistry().register(readTool),
        depth: Int = 0
    ): SubagentTool = SubagentTool(
        definitions = definitions,
        provider = provider,
        fullRegistry = fullRegistry,
        sessionManager = FileSessionManager(sessionsDir),
        parentConfig = AgentConfig(model = "parent-model"),
        contextWindowTokens = TEST_CONTEXT_WINDOW,
        depth = depth
    )

    test("name is delegate_to_subagent") {
        buildTool(listOf(explore), mockk(), createTempDirectory("subagent-test")).name shouldBe "delegate_to_subagent"
    }

    test("description lists available agent types") {
        val tool = buildTool(listOf(explore), mockk(), createTempDirectory("subagent-test"))
        tool.description shouldContain "explore"
        tool.description shouldContain "Read-only search"
    }

    test("execute() returns error for unknown subagent type without calling the LLM") {
        val provider = mockk<LLMProvider>()
        val tool = buildTool(listOf(explore), provider, createTempDirectory("subagent-test"))

        val result = runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"ghost","prompt":"do something"}""") }

        result shouldContain "unknown subagent type"
        coVerify(exactly = 0) { provider.stream(any()) }
    }

    test("execute() returns error when max delegation depth is exceeded, without calling the LLM") {
        val provider = mockk<LLMProvider>()
        val tool = buildTool(listOf(explore), provider, createTempDirectory("subagent-test"), depth = 3)

        val result = runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"explore","prompt":"go"}""") }

        result shouldContain "max delegation depth"
        coVerify(exactly = 0) { provider.stream(any()) }
    }

    test("execute() runs the nested loop and returns its final text") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns LLMResponse.Text("Found it in Auth.kt", TokenUsage(10, 5)).toStreamFlow()
        val tool = buildTool(listOf(explore), provider, createTempDirectory("subagent-test"))

        val result = runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"explore","prompt":"find auth code"}""") }

        result.substringBefore(RESUME_FOOTER) shouldBe "Found it in Auth.kt"
    }

    test("the nested loop's model calls are tagged as subagent usage") {
        var seen: String? = null
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns kotlinx.coroutines.flow.flow {
            seen = dev.sophi.core.session.UsageSource.of(kotlinx.coroutines.currentCoroutineContext())
            emitAll(LLMResponse.Text("ok", TokenUsage(1, 1)).toStreamFlow())
        }
        val tool = buildTool(listOf(explore), provider, createTempDirectory("subagent-test"))

        runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"explore","prompt":"x"}""") }

        seen shouldBe "subagent"
    }

    test("execute() persists the subagent session tagged with the parent session id") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        val sessionsDir = createTempDirectory("subagent-test")
        val sessionManager = FileSessionManager(sessionsDir)
        val tool = SubagentTool(
            definitions = listOf(explore),
            provider = provider,
            fullRegistry = ToolRegistry().register(readTool),
            sessionManager = sessionManager,
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW
        )

        runBlocking(SessionIdContext("parent-42")) { tool.execute("""{"subagent_type":"explore","prompt":"find auth code"}""") }

        val metas = sessionManager.list()
        metas shouldHaveSize 1
        metas.first().parentSessionId shouldBe "parent-42"
    }

    test("execute() throws when SessionIdContext is absent, without calling the LLM") {
        val provider = mockk<LLMProvider>()
        val tool = SubagentTool(
            definitions = listOf(explore),
            provider = provider,
            fullRegistry = ToolRegistry().register(readTool),
            sessionManager = FileSessionManager(createTempDirectory("subagent-test")),
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW
        )

        shouldThrow<IllegalStateException> {
            runBlocking { tool.execute("""{"subagent_type":"explore","prompt":"go"}""") }
        }

        coVerify(exactly = 0) { provider.stream(any()) }
    }

    test("two concurrent execute() calls with different SessionIdContext values resolve their own session id, not each other's") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        val sessionManager = FileSessionManager(createTempDirectory("subagent-test"))
        // A single shared SubagentTool instance, exactly the shape sophi-companion uses today —
        // one ToolRegistry entry, many concurrent sessions calling into it — is what makes this
        // test prove the property that actually matters, not just that the mechanism works in
        // isolation.
        val tool = SubagentTool(
            definitions = listOf(explore),
            provider = provider,
            fullRegistry = ToolRegistry().register(readTool),
            sessionManager = sessionManager,
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW
        )

        runBlocking {
            coroutineScope {
                val a = async(SessionIdContext("session-a")) {
                    tool.execute("""{"subagent_type":"explore","prompt":"task a"}""")
                }
                val b = async(SessionIdContext("session-b")) {
                    tool.execute("""{"subagent_type":"explore","prompt":"task b"}""")
                }
                a.await(); b.await()
            }
        }

        val metas = sessionManager.list()
        metas shouldHaveSize 2
        metas.count { it.parentSessionId == "session-a" } shouldBe 1
        metas.count { it.parentSessionId == "session-b" } shouldBe 1
    }

    test("execute() scopes the nested loop to only the definition's allowedTools") {
        val provider = mockk<LLMProvider>()
        val capturedRequests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            LLMResponse.Text("ok", TokenUsage(1, 1)).toStreamFlow()
        }
        val fullRegistry = ToolRegistry().register(readTool).register(writeTool())
        val tool = buildTool(listOf(explore), provider, createTempDirectory("subagent-test"), fullRegistry = fullRegistry)

        runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"explore","prompt":"go"}""") }

        capturedRequests.first().tools.map { it.name } shouldBe listOf("read_file")
    }

    test("a subagent started from a narrowed registry sees only that registry's tools, not the full one") {
        val provider = mockk<LLMProvider>()
        val capturedRequests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            LLMResponse.Text("ok", TokenUsage(1, 1)).toStreamFlow()
        }
        val both = AgentDefinition(name = "both", description = "d", systemPrompt = "s", allowedTools = listOf("read_file", "write_file"))
        val full = ToolRegistry().register(readTool).register(writeTool())
        full.register(buildTool(listOf(both), provider, createTempDirectory("subagent-test"), fullRegistry = full))
        // e.g. a scheduled run limited to some MCP servers: write_file is fenced out
        val narrowed = full.subset(listOf("read_file", "delegate_to_subagent"))

        runBlocking(SessionIdContext("parent-1")) {
            narrowed.get("delegate_to_subagent").execute("""{"subagent_type":"both","prompt":"go"}""")
        }

        capturedRequests.first().tools.map { it.name } shouldBe listOf("read_file")
    }

    test("execute() allows further delegation only when allowedTools includes the delegate tool itself") {
        val provider = mockk<LLMProvider>()
        val capturedRequests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            LLMResponse.Text("ok", TokenUsage(1, 1)).toStreamFlow()
        }
        val tool = buildTool(listOf(recursive), provider, createTempDirectory("subagent-test"))

        runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"recursive","prompt":"go"}""") }

        capturedRequests.first().tools.map { it.name } shouldBe listOf("delegate_to_subagent")
    }

    // The tests below mirror the real CLI wiring: SubagentTool is registered into the very
    // fullRegistry it holds a reference to (see SophiCli.kt), so `delegate_to_subagent` is a
    // genuine, pre-existing entry in fullRegistry — not merely absent as in the test above.
    // That means ToolRegistry.subset() actually copies an existing depth-0 SubagentTool entry
    // before SubagentTool.execute() overwrites it with a depth-incremented instance, and a real
    // nested AgentLoop.turn() drives a second, genuine level of recursion end-to-end.

    test("execute() runs a real two-level delegation through a self-referential fullRegistry") {
        val provider = mockk<LLMProvider>()
        val sessionsDir = createTempDirectory("subagent-test")
        val sessionManager = FileSessionManager(sessionsDir)
        val fullRegistry = ToolRegistry().register(readTool)

        val depth0Tool = SubagentTool(
            definitions = listOf(recursive),
            provider = provider,
            fullRegistry = fullRegistry,
            sessionManager = sessionManager,
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW
        )
        // Self-referential registration, exactly as SophiCli.kt wires it in production.
        fullRegistry.register(depth0Tool)

        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1) {
                // depth-0's own nested loop decides to delegate one level further.
                LLMResponse.ToolUse(
                    calls = listOf(
                        ToolCall(
                            id = "call-1",
                            name = "delegate_to_subagent",
                            argumentsJson = """{"subagent_type":"recursive","prompt":"nested task"}"""
                        )
                    ),
                    usage = TokenUsage(5, 5)
                ).toStreamFlow()
            } else {
                // Every completion from here on (the depth-1 subagent's own turn, and the
                // depth-0 loop's follow-up turn once the tool result comes back) settles on
                // the same final text, so the value that survives to the top is unambiguously
                // the depth-1 subagent's answer.
                LLMResponse.Text("depth-1 subagent result", TokenUsage(5, 5)).toStreamFlow()
            }
        }

        val result = runBlocking(SessionIdContext("parent-1")) { depth0Tool.execute("""{"subagent_type":"recursive","prompt":"go"}""") }

        result.substringBefore(RESUME_FOOTER) shouldBe "depth-1 subagent result"

        // Two distinct subagent sessions were really created — one per delegation level —
        // proving genuine two-level recursion rather than a single level that merely saw the
        // tool listed. SubagentTool intentionally threads the *original* parentSessionId
        // unchanged through every nested level (see the design plan), so both sessions are
        // tagged with "parent-1" rather than chaining to their immediate caller.
        val sessions = sessionManager.list()
        sessions shouldHaveSize 2
        sessions.count { it.parentSessionId == "parent-1" } shouldBe 2
    }

    test("execute() refuses delegation at the max depth boundary through a self-referential fullRegistry") {
        val provider = mockk<LLMProvider>()
        val capturedRequests = mutableListOf<CompletionRequest>()
        val sessionsDir = createTempDirectory("subagent-test")
        val sessionManager = FileSessionManager(sessionsDir)
        val fullRegistry = ToolRegistry().register(readTool)

        val depth0Tool = SubagentTool(
            definitions = listOf(recursive),
            provider = provider,
            fullRegistry = fullRegistry,
            sessionManager = sessionManager,
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW,
            maxDelegationDepth = 1
        )
        fullRegistry.register(depth0Tool)

        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            capturedRequests.add(firstArg())
            if (callCount == 1) {
                LLMResponse.ToolUse(
                    calls = listOf(
                        ToolCall(
                            id = "call-1",
                            name = "delegate_to_subagent",
                            argumentsJson = """{"subagent_type":"recursive","prompt":"go deeper"}"""
                        )
                    ),
                    usage = TokenUsage(5, 5)
                ).toStreamFlow()
            } else {
                LLMResponse.Text("stopped", TokenUsage(1, 1)).toStreamFlow()
            }
        }

        val result = runBlocking(SessionIdContext("parent-1")) { depth0Tool.execute("""{"subagent_type":"recursive","prompt":"go"}""") }

        result.substringBefore(RESUME_FOOTER) shouldBe "stopped"

        // The depth-1 SubagentTool (registered by overwrite into the scoped registry) must have
        // refused delegation itself, i.e. real recursion reached the boundary rather than the
        // outer loop just declining to call the LLM again.
        val toolResultMessage = capturedRequests[1].messages.last { it.toolName == "delegate_to_subagent" }
        toolResultMessage.content shouldContain "max delegation depth (1) exceeded"

        // The depth-1 attempt never created its own subagent session because it was refused
        // before reaching the session/loop setup — only the depth-0 session exists.
        sessionManager.list() shouldHaveSize 1
    }

    test("execute() threads confirmationPolicy into the nested AgentLoop, denying a DESTRUCTIVE tool") {
        var executed = false
        val destructiveTool = object : Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String {
                executed = true
                return "should not run"
            }
        }
        val destructiveDef = AgentDefinition(
            name = "operator",
            description = "Can run destructive tools",
            systemPrompt = "You take action.",
            allowedTools = listOf("danger")
        )
        val provider = mockk<LLMProvider>()
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1)
                LLMResponse.ToolUse(
                    calls = listOf(ToolCall("c1", "danger", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("acknowledged", TokenUsage(1, 1)).toStreamFlow()
        }
        val fullRegistry = ToolRegistry().register(destructiveTool)
        val tool = SubagentTool(
            definitions = listOf(destructiveDef),
            provider = provider,
            fullRegistry = fullRegistry,
            sessionManager = FileSessionManager(createTempDirectory("subagent-test")),
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW,
            confirmationPolicy = ConfirmationPolicy { requests -> requests.associate { it.callId to false } }
        )

        runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"operator","prompt":"do it"}""") }

        executed shouldBe false
    }

    test("riskLevel is SAFE when expected_tools is omitted") {
        val tool = buildTool(listOf(explore), mockk(), createTempDirectory("subagent-test"))
        tool.riskLevel("""{"subagent_type":"explore","prompt":"go"}""") shouldBe RiskLevel.SAFE
    }

    test("riskLevel reflects the worst tier among declared expected_tools") {
        val destructiveTool = object : Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "ran"
        }
        val fullRegistry = ToolRegistry().register(readTool).register(destructiveTool)
        val tool = buildTool(listOf(explore), mockk(), createTempDirectory("subagent-test"), fullRegistry = fullRegistry)

        tool.riskLevel("""{"subagent_type":"explore","prompt":"go","expected_tools":["read_file"]}""") shouldBe RiskLevel.SAFE
        tool.riskLevel("""{"subagent_type":"explore","prompt":"go","expected_tools":["read_file","danger"]}""") shouldBe RiskLevel.DESTRUCTIVE
    }

    test("execute() grants a declared SAFE expected_tool to the nested loop without re-confirming it") {
        val safeTool = object : Tool {
            override val name = "lookup"
            override val description = "harmless"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE
            override suspend fun execute(argumentsJson: String) = "ran it"
        }
        val def = AgentDefinition(
            name = "operator",
            description = "Can run safe tools",
            systemPrompt = "You take action.",
            allowedTools = listOf("lookup")
        )
        val provider = mockk<LLMProvider>()
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1)
                LLMResponse.ToolUse(
                    calls = listOf(ToolCall("c1", "lookup", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        }
        val fullRegistry = ToolRegistry().register(safeTool)
        val tool = SubagentTool(
            definitions = listOf(def),
            provider = provider,
            fullRegistry = fullRegistry,
            sessionManager = FileSessionManager(createTempDirectory("subagent-test")),
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW,
            confirmationPolicy = ConfirmationPolicy { throw AssertionError("should not be consulted for a granted tool") }
        )

        val result = runBlocking(SessionIdContext("parent-1")) {
            tool.execute("""{"subagent_type":"operator","prompt":"do it","expected_tools":["lookup"]}""")
        }

        result.substringBefore(RESUME_FOOTER) shouldBe "done"
    }

    test("execute() does not auto-grant a DESTRUCTIVE expected_tool — confirmation policy still gates it") {
        var executed = false
        val destructiveTool = object : Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String {
                executed = true
                return "ran it"
            }
        }
        val destructiveDef = AgentDefinition(
            name = "operator",
            description = "Can run destructive tools",
            systemPrompt = "You take action.",
            allowedTools = listOf("danger")
        )
        val provider = mockk<LLMProvider>()
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1)
                LLMResponse.ToolUse(
                    calls = listOf(ToolCall("c1", "danger", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("acknowledged", TokenUsage(1, 1)).toStreamFlow()
        }
        val fullRegistry = ToolRegistry().register(destructiveTool)
        val tool = SubagentTool(
            definitions = listOf(destructiveDef),
            provider = provider,
            fullRegistry = fullRegistry,
            sessionManager = FileSessionManager(createTempDirectory("subagent-test")),
            parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW,
            confirmationPolicy = ConfirmationPolicy { requests -> requests.associate { it.callId to false } }
        )

        runBlocking(SessionIdContext("parent-1")) {
            tool.execute("""{"subagent_type":"operator","prompt":"do it","expected_tools":["danger"]}""")
        }

        executed shouldBe false
    }

    test("the nested loop uses the parent's current window") {
        val big = object : Tool {
            override val name = "read_file"
            override val description = "Reads a file"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "x".repeat(3_000)
        }
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(listOf(ToolCall("c1", "read_file", "{}")), TokenUsage(1, 1)).toStreamFlow(),
            LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow(),
        )
        val sessionManager = FileSessionManager(createTempDirectory("subagent-test"))
        val tool = SubagentTool(
            definitions = listOf(explore), provider = provider, fullRegistry = ToolRegistry().register(big),
            sessionManager = sessionManager, parentConfig = AgentConfig(model = "parent-model"),
            contextWindowTokens = TEST_CONTEXT_WINDOW, currentWindow = { 3_000 },
        )
        runBlocking(SessionIdContext("parent-1")) { tool.execute("""{"subagent_type":"explore","prompt":"read"}""") }
        val sub = sessionManager.load(sessionManager.list().single().id)
        sub.branch().first { it.role == dev.sophi.core.session.EntryRole.TOOL_RESULT }.content shouldContain "showing the start and end"
    }

    context("worktrees") {
        fun sh(dir: Path, vararg cmd: String): String {
            val p = ProcessBuilder(*cmd).directory(dir.toFile()).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "${cmd.toList()} failed: $out" }
            return out
        }
        fun repo(): Path = createTempDirectory("wt-repo").also { r ->
            sh(r, "git", "init", "-q")
            r.resolve("a.txt").toFile().writeText("a")
            sh(r, "git", "add", "-A")
            sh(r, "git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false", "commit", "-qm", "init")
        }
        /** A write_file that writes `out.txt` under [root]. */
        fun writerAt(root: Path) = object : Tool {
            override val name = "write_file"
            override val description = "Writes"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "ok".also { root.resolve("out.txt").toFile().writeText("x") }
        }
        val writer = AgentDefinition(name = "writer", description = "Writes", systemPrompt = "You write.", allowedTools = listOf("write_file"))
        fun tool(root: Path, provider: LLMProvider, enabled: Boolean = true) = SubagentTool(
            definitions = listOf(writer), provider = provider, fullRegistry = ToolRegistry().register(writerAt(root)),
            sessionManager = FileSessionManager(createTempDirectory("subagent-test")), parentConfig = AgentConfig(model = "m"),
            contextWindowTokens = TEST_CONTEXT_WINDOW,
            worktrees = if (enabled) SubagentWorktrees(root, createTempDirectory("wt-home")) { listOf(writerAt(it)) } else null,
        )
        fun writesThenAnswers(): LLMProvider = mockk<LLMProvider>().also { p ->
            every { p.stream(any()) } returnsMany listOf(
                LLMResponse.ToolUse(listOf(ToolCall("c1", "write_file", "{}")), TokenUsage(1, 1)).toStreamFlow(),
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow(),
            )
        }

        test("the schema offers worktree only when worktrees are set") {
            val r = repo()
            tool(r, mockk()).parametersJson shouldContain "\"worktree\""
            tool(r, mockk(), enabled = false).parametersJson.contains("\"worktree\"") shouldBe false
        }

        test("worktree=true without worktrees runs in the shared tree") {
            val r = repo()
            val result = runBlocking(SessionIdContext("p")) {
                tool(r, writesThenAnswers(), enabled = false).execute("""{"subagent_type":"writer","prompt":"w","worktree":true}""")
            }
            result.substringBefore(RESUME_FOOTER) shouldBe "done"
            r.resolve("out.txt").toFile().exists() shouldBe true
        }

        test("a worktree run writes on a branch, not in the main tree") {
            val r = repo()
            val result = runBlocking(SessionIdContext("p")) {
                tool(r, writesThenAnswers()).execute("""{"subagent_type":"writer","prompt":"write it","worktree":true}""")
            }
            result.startsWith("done") shouldBe true
            val branch = Regex("sophi-subagent/writer-[0-9a-f]{6}").find(result)!!.value
            sh(r, "git", "show", "$branch:out.txt") shouldBe "x"
            r.resolve("out.txt").toFile().exists() shouldBe false
        }

        test("a throwing nested turn still finishes the worktree") {
            val r = repo()
            val provider = mockk<LLMProvider>()
            every { provider.stream(any()) } throws IllegalStateException("boom")
            shouldThrow<IllegalStateException> {
                runBlocking(SessionIdContext("p")) { tool(r, provider).execute("""{"subagent_type":"writer","prompt":"w","worktree":true}""") }
            }
            sh(r, "git", "worktree", "list").lines().count { it.isNotBlank() } shouldBe 1
            sh(r, "git", "branch", "--list", "sophi-subagent/*").trim() shouldBe ""
        }

        test("the subagent is told it works in the worktree") {
            val r = repo()
            val requests = mutableListOf<CompletionRequest>()
            val provider = mockk<LLMProvider>()
            every { provider.stream(any()) } answers {
                requests.add(firstArg())
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
            }
            val result = runBlocking(SessionIdContext("p")) { tool(r, provider).execute("""{"subagent_type":"writer","prompt":"w","worktree":true}""") }
            result shouldContain "No file changes"
            requests.first().systemPrompt!! shouldContain "git worktree"
            requests.first().systemPrompt!! shouldContain "You write."
        }

        test("the worktree is finished even when saving the sub-session fails") {
            val r = repo()
            val sm = io.mockk.spyk(FileSessionManager(createTempDirectory("subagent-test")))
            every { sm.save(any()) } throws java.io.IOException("disk full")
            val t = SubagentTool(
                definitions = listOf(writer), provider = writesThenAnswers(), fullRegistry = ToolRegistry().register(writerAt(r)),
                sessionManager = sm, parentConfig = AgentConfig(model = "m"), contextWindowTokens = TEST_CONTEXT_WINDOW,
                worktrees = SubagentWorktrees(r, createTempDirectory("wt-home")) { listOf(writerAt(it)) },
            )
            shouldThrow<java.io.IOException> {
                runBlocking(SessionIdContext("p")) { t.execute("""{"subagent_type":"writer","prompt":"w","worktree":true}""") }
            }
            val branch = sh(r, "git", "branch", "--list", "sophi-subagent/*").trim().removePrefix("+").trim()
            sh(r, "git", "show", "$branch:out.txt") shouldBe "x"
        }

        test("an open failure returns an error without running the subagent") {
            val provider = mockk<LLMProvider>()
            val result = runBlocking(SessionIdContext("p")) {
                tool(createTempDirectory("wt-plain"), provider).execute("""{"subagent_type":"writer","prompt":"w","worktree":true}""")
            }
            result shouldContain "Error: worktree"
            coVerify(exactly = 0) { provider.stream(any()) }
        }
    }
})
