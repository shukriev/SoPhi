package dev.sophi.core.agent

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.flowOf
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_CONTEXT_WINDOW = 100_000

class AgentLoopStreamTest : FunSpec({
    val provider = mockk<LLMProvider>()
    val sessionManager = mockk<SessionManager>(relaxed = true)
    val config = AgentConfig(model = "test-model")

    beforeTest { clearMocks(provider, sessionManager) }

    fun newLoop(
        registry: ToolRegistry = ToolRegistry(),
        confirmationPolicy: ConfirmationPolicy = ConfirmationPolicy.ALLOW_ALL,
        loopGuard: LoopGuardPolicy = LoopGuardPolicy.NEVER_CONTINUE
    ): AgentLoop = AgentLoop(
        provider, registry, sessionManager,
        confirmationPolicy = confirmationPolicy,
        loopGuard = loopGuard,
        contextWindowTokens = TEST_CONTEXT_WINDOW
    )

    test("streamTurn() emits a Token event per Content chunk and persists the final answer") {
        val loop = newLoop()
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("Hello"), StreamEvent.Content(" World"))

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "hi", config) { events.add(it) }

        events shouldBe listOf(TurnEvent.Token("Hello"), TurnEvent.Token(" World"))
        val branch = session.branch()
        branch shouldHaveSize 2
        branch[0].role shouldBe EntryRole.USER
        branch[1].role shouldBe EntryRole.ASSISTANT
        branch[1].content shouldBe "Hello World"
    }

    test("streamTurn() emits a ReasoningToken event per Reasoning chunk, not counted as content") {
        val loop = newLoop()
        val session = AgentSession(id = "s2")
        every { provider.stream(any()) } returns flowOf(
            StreamEvent.Reasoning("thinking..."), StreamEvent.Content("answer")
        )

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "hi", config) { events.add(it) }

        events shouldBe listOf(TurnEvent.ReasoningToken("thinking..."), TurnEvent.Token("answer"))
        session.branch().last().content shouldBe "answer"
    }

    test("streamTurn() executes a tool call from ToolCallsReady, loops, then persists the final answer") {
        val tool = object : Tool {
            override val name = "get_weather"
            override val description = "Weather"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "sunny"
        }
        val registry = ToolRegistry().register(tool)
        val loop = newLoop(registry)
        val session = AgentSession(id = "s3")
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) {
                flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("call_1", "get_weather", "{}"))))
            } else {
                flowOf(StreamEvent.Content("It's sunny"))
            }
        }

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "weather?", config) { events.add(it) }

        events.filterIsInstance<TurnEvent.ToolCallStarted>() shouldHaveSize 1
        events.filterIsInstance<TurnEvent.ToolCallFinished>() shouldHaveSize 1
        events.last() shouldBe TurnEvent.Token("It's sunny")
        session.branch().last().content shouldBe "It's sunny"
    }

    test("streamTurn() dispatches multiple tool calls from one round concurrently") {
        val inFlight = AtomicInteger(0)
        val maxObserved = AtomicInteger(0)
        val slowTool = object : Tool {
            override val name = "slow"
            override val description = ""
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String {
                val now = inFlight.incrementAndGet()
                maxObserved.updateAndGet { maxOf(it, now) }
                kotlinx.coroutines.delay(30)
                inFlight.decrementAndGet()
                return "done"
            }
        }
        val registry = ToolRegistry().register(slowTool)
        val loop = newLoop(registry)
        val session = AgentSession(id = "s4")
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) {
                flowOf(StreamEvent.ToolCallsReady(listOf(
                    ToolCall("call_a", "slow", "{}"), ToolCall("call_b", "slow", "{}")
                )))
            } else {
                flowOf(StreamEvent.Content("both done"))
            }
        }

        loop.streamTurn(session, "go", config) {}

        (maxObserved.get() >= 2) shouldBe true
    }

    test("streamTurn() denies a DESTRUCTIVE tool call the confirmation policy rejects") {
        val destructiveTool = object : Tool {
            override val name = "delete_file"
            override val description = ""
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "deleted"
        }
        val registry = ToolRegistry().register(destructiveTool)
        val loop = newLoop(registry, confirmationPolicy = ConfirmationPolicy.DENY_ALL)
        val session = AgentSession(id = "s5")
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("call_1", "delete_file", "{}"))))
            else flowOf(StreamEvent.Content("ok"))
        }

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "delete it", config) { events.add(it) }

        val finished = events.filterIsInstance<TurnEvent.ToolCallFinished>().single()
        finished.isError shouldBe true
        finished.result shouldBe "Error: Tool 'delete_file' execution denied by confirmation policy"
    }

    test("a confirmation request says what the call touches, so a host can name it") {
        val fetch = object : Tool {
            override val name = "fetch_url"
            override val description = ""
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override fun effects(argumentsJson: String) = setOf(dev.sophi.core.tools.EffectKind.NETWORK)
            override suspend fun execute(argumentsJson: String) = "HTTP 200"
        }
        val asked = mutableListOf<dev.sophi.core.tools.ConfirmationRequest>()
        val loop = newLoop(ToolRegistry().register(fetch), confirmationPolicy = ConfirmationPolicy { r -> asked += r; r.associate { it.callId to true } })
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("call_1", "fetch_url", "{}"))))
            else flowOf(StreamEvent.Content("ok"))
        }
        loop.streamTurn(AgentSession(id = "s-net"), "fetch it", config) { }
        asked.single().effects shouldBe setOf(dev.sophi.core.tools.EffectKind.NETWORK)
    }

    test("streamTurn() emits ConfirmationStarted/ConfirmationFinished around a confirm() call for a non-SAFE tool, before ToolCallStarted") {
        val destructiveTool = object : Tool {
            override val name = "delete_file"
            override val description = ""
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "deleted"
        }
        val registry = ToolRegistry().register(destructiveTool)
        val loop = newLoop(registry, confirmationPolicy = ConfirmationPolicy.ALLOW_ALL)
        val session = AgentSession(id = "s6")
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("call_1", "delete_file", "{}"))))
            else flowOf(StreamEvent.Content("ok"))
        }

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "delete it", config) { events.add(it) }

        val startedIdx = events.indexOfFirst { it is TurnEvent.ConfirmationStarted }
        val finishedIdx = events.indexOfFirst { it is TurnEvent.ConfirmationFinished }
        val toolStartedIdx = events.indexOfFirst { it is TurnEvent.ToolCallStarted }
        startedIdx shouldBe 0
        (events[startedIdx] as TurnEvent.ConfirmationStarted).toolNames shouldBe listOf("delete_file")
        (finishedIdx > startedIdx) shouldBe true
        (toolStartedIdx > finishedIdx) shouldBe true
    }

    test("streamTurn() does not emit ConfirmationStarted/ConfirmationFinished for a SAFE tool call") {
        val safeTool = object : Tool {
            override val name = "read_file"
            override val description = ""
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "contents"
        }
        val registry = ToolRegistry().register(safeTool)
        val loop = newLoop(registry)
        val session = AgentSession(id = "s7")
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("call_1", "read_file", "{}"))))
            else flowOf(StreamEvent.Content("ok"))
        }

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "read it", config) { events.add(it) }

        events.filterIsInstance<TurnEvent.ConfirmationStarted>() shouldBe emptyList()
        events.filterIsInstance<TurnEvent.ConfirmationFinished>() shouldBe emptyList()
    }

    test("streamTurn() stops gracefully at the maxToolRounds ceiling instead of throwing") {
        val tool = object : Tool {
            override val name = "loop_tool"
            override val description = ""
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "again"
        }
        val registry = ToolRegistry().register(tool)
        // ALWAYS_CONTINUE: see the equivalent AgentLoopTest.kt comment — the default guard would
        // otherwise stop this early via its own round-budget trigger before the ceiling.
        val loop = newLoop(registry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)
        val session = AgentSession(id = "s6")
        val limitedConfig = AgentConfig(model = "test-model", maxToolRounds = 1)
        every { provider.stream(any()) } returns flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("call_1", "loop_tool", "{}"))))

        val events = mutableListOf<TurnEvent>()
        loop.streamTurn(session, "loop forever", limitedConfig) { events.add(it) }

        session.branch().last().content shouldBe "[Stopped early: reached the tool-round sanity ceiling (1)]"
        events.last() shouldBe TurnEvent.Token("[Stopped early: reached the tool-round sanity ceiling (1)]")
    }

    test("streamTurn() propagates a stream failure as an error, with no fallback") {
        val loop = newLoop()
        val session = AgentSession(id = "s7")
        every { provider.stream(any()) } returns flow { throw RuntimeException("stream error") }

        try {
            loop.streamTurn(session, "hi", config) {}
            error("expected an exception")
        } catch (e: Exception) {
            e.message shouldBe "stream error"
        }
    }

    // ── Loop guard ──────────────────────────────────────────────────────────

    test("streamTurn() stops early after 3 consecutive fully-failed rounds under the default guard") {
        val tool = object : Tool {
            override val name = "broken"
            override val description = ""
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String = throw RuntimeException("nope")
        }
        val registry = ToolRegistry().register(tool)
        val loop = newLoop(registry)
        val session = AgentSession(id = "s8")
        every { provider.stream(any()) } returns flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "broken", "{}"))))

        loop.streamTurn(session, "go", config.copy(maxToolRounds = 20)) {}

        session.branch().last().content shouldContain "Stopped early"
        session.branch().last().content shouldContain "3 consecutive"
        coVerify(exactly = 4) { provider.stream(any()) }  // +1: the handoff note request
    }

    test("streamTurn() stops early when searches keep broadening beyond an earlier scoped path") {
        val tool = object : Tool {
            override val name = "glob"
            override val description = ""
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "no matches"
        }
        val registry = ToolRegistry().register(tool)
        val loop = newLoop(registry)
        val session = AgentSession(id = "s9")
        var round = 0
        every { provider.stream(any()) } answers {
            round++
            if (round == 1) flowOf(StreamEvent.ToolCallsReady(
                listOf(ToolCall("c1", "glob", """{"path":"transcribe","pattern":"*.txt"}"""))
            ))
            else flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c2", "glob", """{"pattern":"**/*transcribe*"}"""))))
        }

        loop.streamTurn(session, "go", config.copy(maxToolRounds = 20)) {}

        session.branch().last().content shouldContain "Stopped early"
        session.branch().last().content shouldContain "broadened"
        coVerify(exactly = 4) { provider.stream(any()) }  // +1: the handoff note request
    }

    test("streamTurn() stops early when approaching the tool-round budget under the default guard") {
        val tool = object : Tool {
            override val name = "ok"
            override val description = ""
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "fine"
        }
        val registry = ToolRegistry().register(tool)
        val loop = newLoop(registry)
        val session = AgentSession(id = "s10")
        every { provider.stream(any()) } returns flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "ok", "{}"))))

        loop.streamTurn(session, "go", config.copy(maxToolRounds = 4)) {}

        session.branch().last().content shouldContain "Stopped early"
        session.branch().last().content shouldContain "round"
        coVerify(exactly = 2) { provider.stream(any()) }  // +1: the handoff note request
    }

    test("streamTurn() stops early and says so when reasoning burns the whole output budget") {
        val loop = newLoop()
        val session = AgentSession(id = "s11")
        every { provider.stream(any()) } returns flowOf(
            StreamEvent.Reasoning("Let me take a snapshot to see the full page structure"),
            StreamEvent.Finish("length")
        )

        loop.streamTurn(session, "create a test client", config.copy(maxTokens = 4096)) {}

        val tip = session.branch().last()
        tip.content shouldContain "Stopped early"
        tip.content shouldContain "4096-token output budget"
        tip.metadata["stopReason"] shouldBe TurnStopReason.OutputTruncated.name
    }

    test("streamTurn() stops early on an empty round even when no finish reason is reported") {
        val loop = newLoop()
        val session = AgentSession(id = "s12")
        every { provider.stream(any()) } returns flowOf(StreamEvent.Reasoning("hmm"))

        loop.streamTurn(session, "go", config) {}

        val tip = session.branch().last()
        tip.content shouldContain "no text and no tool call"
        tip.metadata["stopReason"] shouldBe TurnStopReason.EmptyResponse.name
    }

    test("a turn the user stops keeps what it did, closes the unanswered tool call, and stops the tool") {
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        var toolCancelled = false
        val slow = object : Tool {
            override val name = "slow"
            override val description = "waits"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String {
                started.complete(Unit)
                try { kotlinx.coroutines.awaitCancellation() } finally { toolCancelled = true }
            }
        }
        val loop = newLoop(ToolRegistry().apply { register(slow) })
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "slow", "{}"))))

        kotlinx.coroutines.runBlocking {
            val job = launch { loop.streamTurn(session, "do it", config) {} }
            started.await()
            job.cancelAndJoin()
        }

        toolCancelled shouldBe true
        val branch = session.branch()
        branch.map { it.role } shouldBe listOf(EntryRole.USER, EntryRole.ASSISTANT, EntryRole.TOOL_RESULT, EntryRole.ASSISTANT)
        branch[2].content shouldContain "Stopped by the user"
        branch[3].content shouldBe "[Stopped by the user]"
        coVerify { sessionManager.save(session) }
    }

    test("a reply that only announces an action gets one nudge to act, and then the tool runs") {
        val ran = AtomicInteger(0)
        val tool = object : Tool {
            override val name = "browser_open"
            override val description = "opens"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "opened".also { ran.incrementAndGet() }
        }
        val loop = newLoop(ToolRegistry().apply { register(tool) })
        val session = AgentSession(id = "s1")
        val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(capture(requests)) } returnsMany listOf(
            flowOf(StreamEvent.Content("I'll open Gmail and search for Trello emails now.")),
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "browser_open", "{}")))),
            flowOf(StreamEvent.Content("Opened it.")),
        )
        loop.streamTurn(session, "delete them", config) {}
        ran.get() shouldBe 1
        requests[1].messages.last().content shouldContain "didn't call a tool"
        session.branch().last().content shouldContain "Opened it."
    }

    test("no nudge for a question or a real answer, and at most one per turn") {
        val tool = object : Tool {
            override val name = "t"; override val description = "d"; override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "ok"
        }
        listOf("Which folder should I move them to?", "Archived 12 Trello emails.", "Archived 12 emails. Let me know if you want more.").forEach { reply ->
            val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
            every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content(reply))
            newLoop(ToolRegistry().apply { register(tool) }).streamTurn(AgentSession(id = "q"), "go", config) {}
            requests shouldHaveSize 1
        }
        val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content("Let me do that now."))
        newLoop(ToolRegistry().apply { register(tool) }).streamTurn(AgentSession(id = "once"), "go", config) {}
        requests shouldHaveSize 2
    }

    test("a text tool call with text after it is not run: one nudge per turn, the unrun text is not kept") {
        val tool = object : Tool {
            override val name = "read_file"; override val description = "d"; override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "ok"
        }
        val unrun = "<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"a\"}}</tool_call>\n### Summary: it says hi"
        val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(capture(requests)) } returnsMany listOf(
            flowOf(StreamEvent.Content(unrun)),
            flowOf(StreamEvent.Content("The file says hello.")),
        )
        val session = AgentSession(id = "u1")
        newLoop(ToolRegistry().apply { register(tool) }).streamTurn(session, "read a", config) {}
        requests shouldHaveSize 2
        requests[1].messages.last().content shouldBe UNRUN_CALL_NUDGE
        session.branch().map { it.content } shouldBe listOf("read a", "The file says hello.")

        val again = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(capture(again)) } returns flowOf(StreamEvent.Content(unrun))
        val twice = AgentSession(id = "u2")
        newLoop(ToolRegistry().apply { register(tool) }).streamTurn(twice, "read a", config) {}
        again shouldHaveSize 2
        twice.branch().last().content shouldBe unrun

        val noTools = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(capture(noTools)) } returns flowOf(StreamEvent.Content(unrun))
        newLoop().streamTurn(AgentSession(id = "u3"), "read a", config) {}
        noTools shouldHaveSize 1
    }
})
