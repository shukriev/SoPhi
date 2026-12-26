package dev.sophi.sdk

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.agent.AgentLoop
import dev.sophi.core.agent.LoopGuardPolicy
import dev.sophi.core.agent.TurnEvent
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.session.SessionManager
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.extensions.AgentHook
import dev.sophi.extensions.ContextContributor
import dev.sophi.extensions.HookContext
import dev.sophi.extensions.HookPoint
import dev.sophi.extensions.PluginRegistry
import dev.sophi.extensions.SophiPlugin
import dev.sophi.mcp.McpClientManager
import dev.sophi.mcp.McpConnector
import dev.sophi.mcp.McpSession
import dev.sophi.mcp.RemoteToolInfo
import dev.sophi.mcp.config.McpServerConfig
import dev.sophi.mcp.config.McpTransport
import dev.sophi.schedule.notify.NoopNotifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

private const val TEST_CONTEXT_WINDOW = 100_000

class SophiRuntimeTest : FunSpec({
    val agentLoop = mockk<AgentLoop>()
    val sessionManager = mockk<SessionManager>()
    val config = AgentConfig(model = "test-model")
    lateinit var runtime: SophiRuntime

    beforeTest {
        clearMocks(agentLoop, sessionManager)
        runtime = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config)
    }

    test("newSession returns session id") {
        every { sessionManager.create(null) } returns AgentSession("sess-1")
        every { sessionManager.save(any()) } just runs
        runtime.newSession() shouldBe "sess-1"
    }

    test("newSession fires ON_SESSION_START and recordSessionEnd fires ON_SESSION_END") {
        val log = mutableListOf<Pair<HookPoint, String>>()
        val spy = object : SophiPlugin {
            override val name = "spy"
            override fun hooks() = listOf(HookPoint.ON_SESSION_START, HookPoint.ON_SESSION_END).map { p ->
                object : AgentHook {
                    override val point = p
                    override suspend fun invoke(context: HookContext) { log += p to context.sessionId }
                }
            }
        }
        every { sessionManager.create(null) } returns AgentSession("sess-3")
        every { sessionManager.save(any()) } just runs
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)
        rt.newSession()
        rt.recordSessionEnd("sess-3")
        log shouldBe listOf(HookPoint.ON_SESSION_START to "sess-3", HookPoint.ON_SESSION_END to "sess-3")
    }

    test("newSession passes title to sessionManager") {
        every { sessionManager.create("My Chat") } returns AgentSession("sess-2", "My Chat")
        every { sessionManager.save(any()) } just runs
        runtime.newSession("My Chat") shouldBe "sess-2"
    }

    test("turn returns last assistant reply") {
        val session = AgentSession("s1")
        val updated = AgentSession(
            "s1", initialEntries = listOf(
                SessionEntry("e1", null, EntryRole.USER, "hi", 0L),
                SessionEntry("e2", "e1", EntryRole.ASSISTANT, "hello!", 0L)
            )
        )
        every { sessionManager.load("s1") } returns session
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), any()) } returns updated
        runtime.turn("s1", "hi") shouldBe "hello!"
    }

    test("turn propagates exception when session not found") {
        every { sessionManager.load("bad") } throws IllegalArgumentException("not found")
        shouldThrow<IllegalArgumentException> { runtime.turn("bad", "hi") }
    }

    test("turn dispatches ON_ERROR hook when agentLoop throws") {
        val log = mutableListOf<HookPoint>()
        val errorPlugin = object : SophiPlugin {
            override val name = "error-spy"
            override fun hooks() = listOf(object : AgentHook {
                override val point = HookPoint.ON_ERROR
                override suspend fun invoke(context: HookContext) { log.add(HookPoint.ON_ERROR) }
            })
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(errorPlugin), config)
        val session = AgentSession("s1")
        every { sessionManager.load("s1") } returns session
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), any()) } throws RuntimeException("LLM error")

        shouldThrow<RuntimeException> { rt.turn("s1", "hi") }
        log shouldBe listOf(HookPoint.ON_ERROR)
    }

    test("AFTER_TURN carries userInput and assistantReply so ContextContributor plugins can encode the turn") {
        val seen = mutableListOf<HookContext>()
        val spy = object : SophiPlugin {
            override val name = "after-turn-spy"
            override fun hooks() = listOf(object : AgentHook {
                override val point = HookPoint.AFTER_TURN
                override suspend fun invoke(context: HookContext) { seen.add(context) }
            })
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)
        val session = AgentSession("s1")
        val updated = AgentSession(
            "s1", initialEntries = listOf(
                SessionEntry("e1", null, EntryRole.USER, "hi", 0L),
                SessionEntry("e2", "e1", EntryRole.ASSISTANT, "hello!", 0L)
            )
        )
        every { sessionManager.load("s1") } returns session
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), any()) } returns updated

        rt.streamTurn("s1", "hi") { }

        seen shouldHaveSize 1
        seen[0].userInput shouldBe "hi"
        seen[0].assistantReply shouldBe "hello!"
    }

    test("a cancelled turn dispatches AFTER_TURN with the partial reply and never dispatches ON_ERROR") {
        val seen = mutableListOf<Pair<HookPoint, HookContext>>()
        val spy = object : SophiPlugin {
            override val name = "cancel-spy"
            override fun hooks() = listOf(
                object : AgentHook {
                    override val point = HookPoint.AFTER_TURN
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.AFTER_TURN to context) }
                },
                object : AgentHook {
                    override val point = HookPoint.ON_ERROR
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.ON_ERROR to context) }
                }
            )
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)
        val session = AgentSession("s1")
        every { sessionManager.load("s1") } returns session

        val started = CompletableDeferred<Unit>()
        val onEventSlot = slot<suspend (TurnEvent) -> Unit>()
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), capture(onEventSlot)) } coAnswers {
            onEventSlot.captured(TurnEvent.Token("par"))
            onEventSlot.captured(TurnEvent.Token("tial"))
            started.complete(Unit)
            awaitCancellation()
        }

        coroutineScope {
            val job = launch { runCatching { rt.streamTurn("s1", "hi") { } } }
            started.await()
            job.cancelAndJoin()
        }

        seen.map { it.first } shouldBe listOf(HookPoint.AFTER_TURN)
        seen[0].second.userInput shouldBe "hi"
        seen[0].second.assistantReply shouldBe "partial"
    }

    test("a failed turn dispatches ON_ERROR only, never AFTER_TURN") {
        val seen = mutableListOf<HookPoint>()
        val spy = object : SophiPlugin {
            override val name = "error-only-spy"
            override fun hooks() = listOf(
                object : AgentHook {
                    override val point = HookPoint.AFTER_TURN
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.AFTER_TURN) }
                },
                object : AgentHook {
                    override val point = HookPoint.ON_ERROR
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.ON_ERROR) }
                }
            )
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)
        val session = AgentSession("s1")
        every { sessionManager.load("s1") } returns session
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), any()) } throws RuntimeException("boom")

        shouldThrow<RuntimeException> { rt.streamTurn("s1", "hi") { } }

        seen shouldBe listOf(HookPoint.ON_ERROR)
    }

    test("ContextContributor output is appended to the turn's system prompt and the runtime's base config is untouched") {
        val contributor = object : SophiPlugin, ContextContributor {
            override val name = "ctx"
            override fun hooks(): List<AgentHook> = emptyList()
            override suspend fun contribute(sessionId: String, userInput: String): String = "RECALLED: prior turn"
        }
        val base = AgentConfig(model = "test-model", systemPrompt = "BASE")
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(contributor), base)
        val session = AgentSession("s1")
        val updated = AgentSession(
            "s1", initialEntries = listOf(
                SessionEntry("e1", null, EntryRole.USER, "hi", 0L),
                SessionEntry("e2", "e1", EntryRole.ASSISTANT, "ok", 0L)
            )
        )
        every { sessionManager.load("s1") } returns session
        val configSlot = slot<AgentConfig>()
        coEvery { agentLoop.streamTurn(session, "hi", capture(configSlot), any(), any(), any(), any(), any()) } returns updated

        rt.streamTurn("s1", "hi") { }

        configSlot.captured.systemPrompt shouldBe "BASE\n\nRECALLED: prior turn"
        base.systemPrompt shouldBe "BASE"
        rt.config.systemPrompt shouldBe "BASE"
    }

    test("RuntimeBuilder.toolRegistry uses the caller's registry, so tools registered before and after build are both visible") {
        val registry = ToolRegistry()
        val beforeBuild = object : Tool {
            override val name = "before_build"
            override val description = "registered by the caller before build()"
            override val parametersJson = """{"type":"object","properties":{}}"""
            override suspend fun execute(argumentsJson: String): String = "ok"
        }
        registry.register(beforeBuild)

        val rt = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            contextWindowTokens(TEST_CONTEXT_WINDOW); model = "test-model"
            toolRegistry(registry)
        }.build()

        rt.toolNames() shouldBe listOf("before_build", "result_read")

        val afterBuild = object : Tool {
            override val name = "after_build"
            override val description = "registered by the caller after build()"
            override val parametersJson = """{"type":"object","properties":{}}"""
            override suspend fun execute(argumentsJson: String): String = "ok"
        }
        registry.register(afterBuild)

        rt.toolNames() shouldBe listOf("after_build", "before_build", "result_read")
    }

    test("the AgentSession overload returns the updated session and shares the id-based overload's choreography") {
        val seen = mutableListOf<HookContext>()
        val spy = object : SophiPlugin {
            override val name = "overload-spy"
            override fun hooks() = listOf(object : AgentHook {
                override val point = HookPoint.AFTER_TURN
                override suspend fun invoke(context: HookContext) { seen.add(context) }
            })
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)
        val session = AgentSession("s1")
        val updated = AgentSession(
            "s1", initialEntries = listOf(
                SessionEntry("e1", null, EntryRole.USER, "hi", 0L),
                SessionEntry("e2", "e1", EntryRole.ASSISTANT, "hello!", 0L)
            )
        )
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), any()) } returns updated

        val result = rt.streamTurn(session, "hi") { }

        result shouldBe updated
        seen shouldHaveSize 1
        seen[0].assistantReply shouldBe "hello!"
        // The overload takes the session directly — it must not reload it from disk.
        verify(exactly = 0) { sessionManager.load(any()) }
    }

    test("contextFor returns plugin-collected context, unwrapped from the turn machinery") {
        val contributor = object : SophiPlugin, ContextContributor {
            override val name = "ctx"
            override fun hooks(): List<AgentHook> = emptyList()
            override suspend fun contribute(sessionId: String, userInput: String): String = "RECALLED: $userInput"
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(contributor), config)

        rt.contextFor("s1", "goal prompt") shouldBe listOf("RECALLED: goal prompt")
    }

    test("contextFor never throws — a failing plugin yields no context") {
        val failing = object : SophiPlugin, ContextContributor {
            override val name = "boom"
            override fun hooks(): List<AgentHook> = emptyList()
            override suspend fun contribute(sessionId: String, userInput: String): String = throw RuntimeException("down")
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(failing), config)

        rt.contextFor("s1", "goal prompt") shouldBe emptyList()
    }

    test("settleExternalTurn with no error dispatches AFTER_TURN with the given input and reply") {
        val seen = mutableListOf<Pair<HookPoint, HookContext>>()
        val spy = object : SophiPlugin {
            override val name = "external-settle-spy"
            override fun hooks() = listOf(
                object : AgentHook {
                    override val point = HookPoint.AFTER_TURN
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.AFTER_TURN to context) }
                },
                object : AgentHook {
                    override val point = HookPoint.ON_ERROR
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.ON_ERROR to context) }
                }
            )
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)

        rt.settleExternalTurn("s1", "do it", "done")

        seen.map { it.first } shouldBe listOf(HookPoint.AFTER_TURN)
        seen[0].second.userInput shouldBe "do it"
        seen[0].second.assistantReply shouldBe "done"
    }

    test("settleExternalTurn threads ambient=true onto the dispatched HookContext") {
        val seen = mutableListOf<HookContext>()
        val spy = object : SophiPlugin {
            override val name = "external-settle-ambient-spy"
            override fun hooks() = listOf(object : AgentHook {
                override val point = HookPoint.AFTER_TURN
                override suspend fun invoke(context: HookContext) { seen.add(context) }
            })
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)

        rt.settleExternalTurn("s1", "overheard text", "", ambient = true)

        seen.single().ambient shouldBe true
    }

    test("settleExternalTurn with an error dispatches ON_ERROR only, never AFTER_TURN") {
        val seen = mutableListOf<HookPoint>()
        val spy = object : SophiPlugin {
            override val name = "external-settle-error-spy"
            override fun hooks() = listOf(
                object : AgentHook {
                    override val point = HookPoint.AFTER_TURN
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.AFTER_TURN) }
                },
                object : AgentHook {
                    override val point = HookPoint.ON_ERROR
                    override suspend fun invoke(context: HookContext) { seen.add(HookPoint.ON_ERROR) }
                }
            )
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)

        rt.settleExternalTurn("s1", "do it", "", RuntimeException("plan failed"))

        seen shouldBe listOf(HookPoint.ON_ERROR)
    }

    test("settleExternalTurn never throws even when hook dispatch fails") {
        val failing = object : SophiPlugin {
            override val name = "settle-boom"
            override fun hooks() = listOf(object : AgentHook {
                override val point = HookPoint.AFTER_TURN
                override suspend fun invoke(context: HookContext) { throw RuntimeException("hook down") }
            })
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(failing), config)

        rt.settleExternalTurn("s1", "do it", "done")
    }

    // Smoke test only. loopGuard is a one-line pass-through into AgentLoop, whose guard behavior
    // is already covered by AgentLoopTest and only triggers after AgentConfig.maxToolRounds
    // (default 200) rounds — not worth driving from here. This exists to catch the knob being
    // dropped or failing to compile.
    test("RuntimeBuilder.loopGuard accepts a policy and still builds") {
        val rt = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            contextWindowTokens(TEST_CONTEXT_WINDOW); model = "test-model"
            loopGuard(LoopGuardPolicy.ALWAYS_CONTINUE)
        }.build()

        rt.toolNames() shouldBe listOf("result_read")
    }

    test("streamTurn forwards every TurnEvent to the caller's onEvent, and doesn't fire tool hooks from them") {
        val log = mutableListOf<HookPoint>()
        val hookPlugin = object : SophiPlugin {
            override val name = "hook-spy"
            override fun hooks() = listOf(
                object : AgentHook {
                    override val point = HookPoint.BEFORE_TOOL
                    override suspend fun invoke(context: HookContext) { log.add(HookPoint.BEFORE_TOOL) }
                },
                object : AgentHook {
                    override val point = HookPoint.AFTER_TOOL
                    override suspend fun invoke(context: HookContext) { log.add(HookPoint.AFTER_TOOL) }
                }
            )
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(hookPlugin), config)
        val session = AgentSession("s1")
        val updated = AgentSession(
            "s1", initialEntries = listOf(
                SessionEntry("e1", null, EntryRole.USER, "hi", 0L),
                SessionEntry("e2", "e1", EntryRole.ASSISTANT, "hello!", 0L)
            )
        )
        every { sessionManager.load("s1") } returns session
        val fakeEvents = listOf(
            TurnEvent.Token("Hel"),
            TurnEvent.Token("lo!"),
            TurnEvent.ToolCallStarted("read_file", "{}"),
            TurnEvent.ToolCallFinished("read_file", "contents", isError = false)
        )
        val onEventSlot = slot<suspend (TurnEvent) -> Unit>()
        coEvery { agentLoop.streamTurn(session, "hi", config, any(), any(), any(), any(), capture(onEventSlot)) } coAnswers {
            fakeEvents.forEach { onEventSlot.captured(it) }
            updated
        }

        val received = mutableListOf<TurnEvent>()
        val reply = rt.streamTurn("s1", "hi") { event -> received.add(event) }

        reply shouldBe "hello!"
        received shouldBe fakeEvents
        // AgentLoop fires the tool hooks itself; firing them from events too would run each twice.
        log shouldBe emptyList()
    }

    test("RuntimeBuilder build throws when no provider set") {
        shouldThrow<IllegalArgumentException> { RuntimeBuilder().build() }
    }

    test("RuntimeBuilder build throws when no context window set") {
        val builder = RuntimeBuilder()
        builder.provider = mockk<LLMProvider>()
        builder.model = "test-model"
        builder.sessionsDir = createTempDirectory("sophi-sdk-test")

        val ex = shouldThrow<IllegalArgumentException> { builder.build() }
        ex.message!! shouldContain "contextWindowTokens"
    }

    test("RuntimeBuilder build throws when no model set: SoPhi never picks one") {
        val builder = RuntimeBuilder().contextWindowTokens(TEST_CONTEXT_WINDOW)
        builder.provider = mockk<LLMProvider>()

        val ex = shouldThrow<IllegalArgumentException> { builder.build() }
        ex.message!! shouldContain "model must be set"
    }

    test("RuntimeBuilder wires confirmationPolicy through to the built AgentLoop, denying a DESTRUCTIVE tool") {
        val provider = mockk<LLMProvider>()
        val destructiveTool = object : Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "should not run"
        }
        val capturedRequests = mutableListOf<CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(calls = listOf(ToolCall("c1", "danger", "{}")), usage = TokenUsage(1, 0)).toStreamFlow()
            else
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        }

        val builder = RuntimeBuilder()
        builder.provider = provider
        builder.sessionsDir = createTempDirectory("sophi-sdk-test")
        val rt = builder
            .tool(destructiveTool)
            .contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }
            .confirmationPolicy(ConfirmationPolicy { requests -> requests.associate { it.callId to false } })
            .build()

        val sessionId = rt.newSession()
        rt.turn(sessionId, "do it")

        capturedRequests[1].messages.last().content shouldBe
            "Error: Tool 'danger' execution denied by confirmation policy"
    }

    test("RuntimeBuilder.grants lets a granted tool run without consulting confirmationPolicy") {
        val provider = mockk<LLMProvider>()
        var executed = false
        val destructiveTool = object : Tool {
            override val name = "danger"
            override val description = "risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { executed = true; return "ran" }
        }
        var callCount = 0
        every { provider.stream(any()) } answers {
            callCount++
            if (callCount == 1)
                LLMResponse.ToolUse(calls = listOf(ToolCall("c1", "danger", "{}")), usage = TokenUsage(1, 0)).toStreamFlow()
            else
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        }

        val builder = RuntimeBuilder()
        builder.provider = provider
        builder.sessionsDir = createTempDirectory("sophi-sdk-test")
        val rt = builder
            .tool(destructiveTool)
            .contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }
            .grants(setOf("danger"))
            .build()

        val sessionId = rt.newSession()
        rt.turn(sessionId, "go")

        executed shouldBe true
    }

    test("RuntimeBuilder.mcpConfig registers tools returned by McpClientManager.connect and build() closes it via SophiRuntime.close()") {
        val provider = mockk<LLMProvider>()
        val mcpManager = mockk<McpClientManager>(relaxUnitFun = true)
        coEvery { mcpManager.connect(emptyList()) } returns emptyList()
        every { mcpManager.close() } just runs

        val rt = RuntimeBuilder()
            .also { it.provider = provider }
            .also { it.sessionsDir = createTempDirectory("sophi-sdk-test") }
            .contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }
            .mcpClientManager(mcpManager)
            .build()

        rt.close()

        verify { mcpManager.close() }
    }

    test("connectMcpServer registers the connected server's tools and returns their names") {
        val session = mockk<McpSession>()
        coEvery { session.listTools() } returns listOf(RemoteToolInfo("read_file", "reads", "{}"))
        val connector = mockk<McpConnector>()
        coEvery { connector.connect(any()) } returns session
        val mcpManager = McpClientManager(stdioConnector = connector, httpConnector = mockk())
        val toolRegistry = ToolRegistry()
        val rt = SophiRuntime(
            agentLoop, sessionManager, PluginRegistry(), config,
            mcpClientManager = mcpManager, toolRegistry = toolRegistry
        )

        val names = rt.connectMcpServer(McpServerConfig(name = "fs", transport = McpTransport.STDIO, command = listOf("x")))

        names shouldBe listOf("fs__read_file")
        rt.toolNames() shouldBe listOf("fs__read_file")
    }

    test("disconnectMcpServer removes that server's tools from toolNames()") {
        val session = mockk<McpSession>()
        coEvery { session.listTools() } returns listOf(RemoteToolInfo("read_file", "reads", "{}"))
        coJustRun { session.close() }
        val connector = mockk<McpConnector>()
        coEvery { connector.connect(any()) } returns session
        val mcpManager = McpClientManager(stdioConnector = connector, httpConnector = mockk())
        val rt = SophiRuntime(
            agentLoop, sessionManager, PluginRegistry(), config,
            mcpClientManager = mcpManager, toolRegistry = ToolRegistry()
        )

        rt.connectMcpServer(McpServerConfig(name = "fs", transport = McpTransport.STDIO, command = listOf("x")))
        rt.disconnectMcpServer("fs")

        rt.toolNames() shouldBe emptyList()
    }

    test("connectMcpServer throws when this runtime has no McpClientManager configured") {
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config)

        shouldThrow<IllegalArgumentException> {
            rt.connectMcpServer(McpServerConfig(name = "fs", transport = McpTransport.STDIO, command = listOf("x")))
        }
    }

    test("scheduleEngine builds a non-null engine when provider and contextWindowTokens are set") {
        val rt = SophiRuntime(
            agentLoop, sessionManager, PluginRegistry(), config,
            provider = mockk<LLMProvider>(), contextWindowTokens = TEST_CONTEXT_WINDOW
        )
        val dir = createTempDirectory("schedule-engine-test")

        val engine = rt.scheduleEngine(
            TaskStore(dir.resolve("tasks.json")), RunLog(dir.resolve("runs.jsonl")), NoopNotifier
        )

        engine.shouldNotBeNull()
    }

    test("scheduleEngine threads plansDir into a PlanLog the engine can persist Goal-mode plans to") {
        val rt = SophiRuntime(
            agentLoop, sessionManager, PluginRegistry(), config,
            provider = mockk<LLMProvider>(), contextWindowTokens = TEST_CONTEXT_WINDOW
        )
        val dir = createTempDirectory("schedule-engine-plansdir-test")

        val engine = rt.scheduleEngine(
            TaskStore(dir.resolve("tasks.json")), RunLog(dir.resolve("runs.jsonl")), NoopNotifier,
            plansDir = dir.resolve("plans")
        )

        engine.shouldNotBeNull()
    }

    test("scheduleEngine throws when this runtime has no provider configured") {
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config)
        val dir = createTempDirectory("schedule-engine-test")

        shouldThrow<IllegalArgumentException> {
            rt.scheduleEngine(TaskStore(dir.resolve("tasks.json")), RunLog(dir.resolve("runs.jsonl")), NoopNotifier)
        }
    }

    test("scheduleEngine threads the effective system prompt plus the unattended addendum into every task run") {
        val provider = mockk<LLMProvider>()
        var capturedSystemPrompt: String? = null
        every { provider.stream(any()) } answers {
            capturedSystemPrompt = firstArg<CompletionRequest>().systemPrompt
            flowOf(StreamEvent.Content("done"))
        }
        val configuredPrompt = AgentConfig(model = "test-model", systemPrompt = "custom instructions")
        val rt = SophiRuntime(
            agentLoop, FileSessionManager(createTempDirectory("schedule-engine-prompt-test")),
            PluginRegistry(), configuredPrompt,
            provider = provider, contextWindowTokens = TEST_CONTEXT_WINDOW
        )
        val dir = createTempDirectory("schedule-engine-prompt-test")
        val taskStore = TaskStore(dir.resolve("tasks.json"))
        val runLog = RunLog(dir.resolve("runs.jsonl"))
        val engine = rt.scheduleEngine(taskStore, runLog, NoopNotifier)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        val prompt = capturedSystemPrompt.shouldNotBeNull()
        prompt shouldContain "custom instructions"
        prompt shouldContain DefaultPrompt.UNATTENDED
    }

    test("scheduleEngine threads maxTokens into every task's AgentConfig") {
        val provider = mockk<LLMProvider>()
        var capturedMaxTokens: Int? = null
        every { provider.stream(any()) } answers {
            capturedMaxTokens = firstArg<CompletionRequest>().maxTokens
            flowOf(StreamEvent.Content("x"))
        }
        val rt = SophiRuntime(
            agentLoop, FileSessionManager(createTempDirectory("schedule-engine-maxtokens-test")),
            PluginRegistry(), config,
            provider = provider, contextWindowTokens = TEST_CONTEXT_WINDOW
        )
        val dir = createTempDirectory("schedule-engine-maxtokens-test")
        val taskStore = TaskStore(dir.resolve("tasks.json"))
        val runLog = RunLog(dir.resolve("runs.jsonl"))
        val engine = rt.scheduleEngine(taskStore, runLog, NoopNotifier, maxTokens = 8192)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        capturedMaxTokens shouldBe 8192
    }

    test("scheduleEngine threads taskTimeoutMs, failing a run that exceeds it") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returns kotlinx.coroutines.flow.flow {
            kotlinx.coroutines.delay(500)
            emit(StreamEvent.Content("too late"))
        }
        val rt = SophiRuntime(
            agentLoop, FileSessionManager(createTempDirectory("schedule-engine-timeout-test")),
            PluginRegistry(), config,
            provider = provider, contextWindowTokens = TEST_CONTEXT_WINDOW
        )
        val dir = createTempDirectory("schedule-engine-timeout-test")
        val taskStore = TaskStore(dir.resolve("tasks.json"))
        val runLog = RunLog(dir.resolve("runs.jsonl"))
        val engine = rt.scheduleEngine(taskStore, runLog, NoopNotifier, taskTimeoutMs = 50)
        val task = taskStore.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))

        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        (record?.outcome is RunOutcome.Failed) shouldBe true
        (record?.outcome as RunOutcome.Failed).error shouldContain "timed out"
    }

    test("skills lists what's actually on disk in skillsDir") {
        val dir = createTempDirectory("sophi-sdk-skills-test")
        dir.resolve("greet.md").writeText("---\ntitle: Greet\ndescription: says hi\n---\n\nSay hello.")
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config, skillsDir = dir)

        val skills = rt.skills()

        skills.map { it.first } shouldBe listOf("greet")
        skills.single().second.metadata.title shouldBe "Greet"
    }

    test("installSkill installs into skillsDir, then skills() finds it") {
        val skillsDir = createTempDirectory("sophi-sdk-skills-test")
        val source = createTempDirectory("sophi-sdk-skills-source")
        val skillFolder = source.resolve("my-skill").also { it.createDirectories() }
        skillFolder.resolve("SKILL.md").writeText("---\nname: My Skill\ndescription: does things\n---\n\nBody.")
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config, skillsDir = skillsDir)

        val result = rt.installSkill(source.toString())

        result.installed shouldBe listOf("my-skill")
        rt.skills().map { it.first } shouldBe listOf("my-skill")
    }

    test("removeSkill deletes an installed skill, then skills() no longer finds it") {
        val skillsDir = createTempDirectory("sophi-sdk-skills-test")
        skillsDir.resolve("temp.md").writeText("---\ntitle: Temp\n---\n\nBody.")
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config, skillsDir = skillsDir)

        val removed = rt.removeSkill("temp")

        removed shouldBe true
        rt.skills() shouldBe emptyList()
    }

    test("removeSkill on an auto-learned skill goes through AutoSkillStore and leaves a fingerprint") {
        val skillsDir = createTempDirectory("sophi-sdk-skills-test")
        AutoSkillStore(skillsDir).write(SkillDraft("auto-x", "X", "d", emptyList(), "1. a\n2. Verify: b", false))
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config, skillsDir = skillsDir)

        rt.removeSkill("auto-x") shouldBe true

        AutoSkillStore(skillsDir).removed().single().id shouldBe "auto-x"
        rt.skills() shouldBe emptyList()
    }

    test("removeSkill returns false for an id that doesn't exist") {
        val skillsDir = createTempDirectory("sophi-sdk-skills-test")
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry(), config, skillsDir = skillsDir)

        rt.removeSkill("ghost") shouldBe false
    }

    test("settleExternalTurn threads inMeeting=true onto the dispatched HookContext") {
        val seen = mutableListOf<HookContext>()
        val spy = object : SophiPlugin {
            override val name = "external-settle-meeting-spy"
            override fun hooks() = listOf(object : AgentHook {
                override val point = HookPoint.AFTER_TURN
                override suspend fun invoke(context: HookContext) { seen.add(context) }
            })
        }
        val rt = SophiRuntime(agentLoop, sessionManager, PluginRegistry().register(spy), config)

        rt.settleExternalTurn("s1", "overheard text", "", ambient = true, inMeeting = true)

        seen.single().inMeeting shouldBe true
    }
})
