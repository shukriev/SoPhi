package dev.sophi.core.agent

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.ToolRegistry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.slot
import dev.sophi.core.context.CompactionMode
import dev.sophi.core.context.Elider
import dev.sophi.core.context.assertTemplateSafe
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flow

/** A window large enough that no existing test's tiny TokenUsage values ever trip compaction. */
private const val TEST_CONTEXT_WINDOW = 100_000

class AgentLoopTest : FunSpec({
    val provider = mockk<LLMProvider>()
    val sessionManager = mockk<SessionManager>()
    val registry = ToolRegistry()
    val config = AgentConfig(model = "test-model", systemPrompt = "You are helpful.")
    lateinit var loop: AgentLoop

    fun newLoop(
        toolRegistry: ToolRegistry = registry,
        confirmationPolicy: dev.sophi.core.tools.ConfirmationPolicy =
            dev.sophi.core.tools.ConfirmationPolicy.ALLOW_ALL,
        grants: Set<String> = emptySet(),
        loopGuard: LoopGuardPolicy = LoopGuardPolicy.NEVER_CONTINUE,
        contextWindowTokens: Int = TEST_CONTEXT_WINDOW,
        compaction: CompactionMode = CompactionMode.GENERIC,
        onUsage: (TokenUsage, String) -> Unit = { _, _ -> }
    ): AgentLoop = AgentLoop(
        provider, toolRegistry, sessionManager,
        confirmationPolicy = confirmationPolicy,
        grants = grants,
        loopGuard = loopGuard,
        contextWindowTokens = contextWindowTokens,
        compaction = compaction,
        onUsage = onUsage
    )

    beforeTest {
        clearMocks(provider, sessionManager)
        loop = newLoop()
    }

    // ── Text path ──────────────────────────────────────────────────────────────

    test("turn() appends USER then ASSISTANT entries on text response") {
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns LLMResponse.Text("Hello!", TokenUsage(10, 5)).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        val result = loop.turn(session, "Hi", config)

        result.branch() shouldHaveSize 2
        result.branch()[0].role shouldBe EntryRole.USER
        result.branch()[0].content shouldBe "Hi"
        result.branch()[1].role shouldBe EntryRole.ASSISTANT
        result.branch()[1].content shouldBe "Hello!"
    }

    test("turn() calls sessionManager.save() exactly once on text response") {
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns LLMResponse.Text("OK", TokenUsage(1, 1)).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        loop.turn(session, "test", config)

        verify(exactly = 1) { sessionManager.save(any()) }
    }

    test("turn() includes session history in the CompletionRequest messages") {
        val session = AgentSession(id = "s1")
        session.append(EntryRole.USER, "previous question")
        session.append(EntryRole.ASSISTANT, "previous answer")

        var capturedRequest: dev.sophi.ai.api.CompletionRequest? = null
        every { provider.stream(any()) } answers {
            capturedRequest = firstArg()
            LLMResponse.Text("response", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loop.turn(session, "new question", config)

        // 2 history + 1 new user = 3 messages
        capturedRequest!!.messages shouldHaveSize 3
        capturedRequest!!.messages[2].content shouldBe "new question"
    }

    test("turn() passes model and systemPrompt from AgentConfig to CompletionRequest") {
        val session = AgentSession(id = "s1")
        var capturedRequest: dev.sophi.ai.api.CompletionRequest? = null
        every { provider.stream(any()) } answers {
            capturedRequest = firstArg()
            LLMResponse.Text("ok", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loop.turn(session, "test", config)

        capturedRequest!!.model shouldBe "test-model"
        capturedRequest!!.systemPrompt shouldBe "You are helpful."
    }

    test("turn() throws IllegalStateException when provider.stream() fails") {
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns flow<StreamEvent> { throw IllegalStateException("provider down") }

        shouldThrow<IllegalStateException> { loop.turn(session, "test", config) }
    }

    test("turn() does NOT modify session on error") {
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns flow<StreamEvent> { throw IllegalStateException("boom") }

        runCatching { loop.turn(session, "test", config) }

        session.entries.shouldHaveSize(0)  // session unchanged
    }

    test("turn() consumes a StreamEvent.Usage without surfacing it as a TurnEvent") {
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns flow {
            emit(StreamEvent.Content("Hello!"))
            emit(StreamEvent.Usage(TokenUsage(inputTokens = 12, outputTokens = 3)))
        }
        every { sessionManager.save(any()) } just Runs

        val events = mutableListOf<TurnEvent>()
        val result = loop.turn(session, "Hi", config) { if (it !is TurnEvent.RoundUsage) events.add(it) }

        events shouldBe listOf(TurnEvent.Token("Hello!"))
        result.branch().last().content shouldBe "Hello!"
    }

    // ── Tool dispatch ──────────────────────────────────────────────────────────

    test("turn() dispatches a single tool call and loops to get text response") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "calculator"
            override val description = "Calculates"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "42"
        })
        val loopWithTool = newLoop(toolRegistry)

        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("call-1", "calculator", "{}")),
                usage = TokenUsage(10, 0)
            ).toStreamFlow(),
            LLMResponse.Text("The answer is 42", TokenUsage(5, 8)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "What is 6 times 7?", config)

        // USER, ASSISTANT (tool-call round, replay=false), TOOL_RESULT (replay=false), final ASSISTANT
        result.branch() shouldHaveSize 4
        result.branch().last().content shouldBe "The answer is 42"
        coVerify(exactly = 2) { provider.stream(any()) }
    }

    test("turn() includes tool call and result in subsequent CompletionRequest messages") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "ping"
            override val description = "Pings"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "pong"
        })
        val loopWithTool = newLoop(toolRegistry)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(
                    calls = listOf(dev.sophi.ai.api.ToolCall("c1", "ping", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loopWithTool.turn(session, "ping", config)

        // Second request: original user msg + assistant tool-call msg + tool result msg
        capturedRequests[1].messages shouldHaveSize 3
        capturedRequests[1].messages[1].toolCalls!! shouldHaveSize 1  // assistant's tool call
        capturedRequests[1].messages[2].role shouldBe dev.sophi.ai.api.MessageRole.TOOL
        capturedRequests[1].messages[2].content shouldBe "pong"
        capturedRequests[1].messages[2].toolCallId shouldBe "c1"
        capturedRequests[1].messages[2].toolName shouldBe "ping"
    }

    test("turn() returns error string for unknown tool name") {
        val session = AgentSession(id = "s1")
        val emptyRegistry = ToolRegistry()
        val loopNoTools = newLoop(emptyRegistry)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(
                    calls = listOf(dev.sophi.ai.api.ToolCall("c1", "nonexistent", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("fallback", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loopNoTools.turn(session, "test", config)

        val toolResultMsg = capturedRequests[1].messages.last()
        toolResultMsg.content shouldBe "Error: Tool 'nonexistent' not found"
    }

    test("turn() wraps tool execute exception as error string") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "broken"
            override val description = "Always throws"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String =
                throw RuntimeException("disk full")
        })
        val loopWithTool = newLoop(toolRegistry)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(
                    calls = listOf(dev.sophi.ai.api.ToolCall("c1", "broken", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("recovered", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loopWithTool.turn(session, "test", config)

        val toolResultMsg = capturedRequests[1].messages.last()
        toolResultMsg.content shouldBe "Error: disk full"
    }

    test("turn() truncates an oversized tool result before it enters the conversation") {
        // Reproduces the "LLM stream error: Stream failed" bug: an MCP tool we don't control
        // (e.g. a browser snapshot) can return an arbitrarily large result. Built-in tools like
        // BashTool/FetchUrlTool cap their own output, but MCP-provided tools don't — so AgentLoop
        // must cap every tool result at the one point they all pass through, or a single huge
        // result can blow straight past the model's real context window before compaction ever
        // gets a chance to run (compaction only reacts to the *previous* round's usage).
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        val hugeResult = "x".repeat(500_000)
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "snapshot"
            override val description = "Returns a huge snapshot"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = hugeResult
        })
        val loopWithTool = newLoop(toolRegistry)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(
                    calls = listOf(dev.sophi.ai.api.ToolCall("c1", "snapshot", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loopWithTool.turn(session, "snapshot the page", config)

        val toolResultMsg = capturedRequests[1].messages.last()
        toolResultMsg.content.length shouldBeLessThan hugeResult.length
        toolResultMsg.content shouldContain "showing the start and end"
    }

    test("turn() scales the tool-result truncation cap down for a smaller context window") {
        // A fixed cap can't be safe for every profile: on a 200k-token Claude window, 100k chars
        // is a small fraction; on a 32k-token local Ollama window (this app's own default for
        // openai-compat), it's most of the whole budget. The cap must scale with the configured
        // window, not be a flat constant.
        suspend fun truncatedLengthFor(contextWindowTokens: Int): Int {
            val session = AgentSession(id = "s1")
            val toolRegistry = ToolRegistry()
            val hugeResult = "x".repeat(500_000)
            toolRegistry.register(object : dev.sophi.core.tools.Tool {
                override val name = "snapshot"
                override val description = "Returns a huge snapshot"
                override val parametersJson = "{}"
                override suspend fun execute(argumentsJson: String) = hugeResult
            })
            val scopedLoop = newLoop(toolRegistry, contextWindowTokens = contextWindowTokens)

            val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
            every { provider.stream(any()) } answers {
                capturedRequests.add(firstArg())
                if (capturedRequests.size == 1)
                    LLMResponse.ToolUse(
                        calls = listOf(dev.sophi.ai.api.ToolCall("c1", "snapshot", "{}")),
                        usage = TokenUsage(1, 0)
                    ).toStreamFlow()
                else
                    LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
            }
            coEvery { provider.complete(any()) } returns LLMResponse.Text("summary", TokenUsage(1, 1))
            every { sessionManager.save(any()) } just Runs

            scopedLoop.turn(session, "snapshot the page", config)
            return capturedRequests[1].messages.last().content.length
        }

        truncatedLengthFor(8_192) shouldBeLessThan truncatedLengthFor(TEST_CONTEXT_WINDOW)
    }

    test("turn() proactively compacts based on a round's newly-appended tool results, not stale prior-round usage") {
        // Reproduces the recurrence of "LLM stream error: Stream failed" after the per-result cap
        // alone: a single round can call several tools in parallel (e.g. a browsing task firing
        // off a few browser_* calls at once), and their combined results can still blow the budget
        // even though none of them individually hit the truncation cap. The usage this checks was
        // measured for the *request that asked for the tool calls* — sent before any of those
        // results existed — so gating on it alone can never see this coming. The gate must also
        // account for what was just appended.
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        val chunk = "x".repeat(700) // under the per-result cap at this window, so not itself truncated
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "peek"
            override val description = "Returns a chunk"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = chunk
        })
        val loopWithTool = newLoop(toolRegistry, contextWindowTokens = 1000)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(
                    calls = (1..5).map { dev.sophi.ai.api.ToolCall("c$it", "peek", "{}") },
                    usage = TokenUsage(50, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        }
        coEvery { provider.complete(any()) } returns LLMResponse.Text("summary", TokenUsage(1, 1))
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "peek 5 times", config)

        // Only round 1 was ever sent — the projected size after appending its 5 results tripped
        // the gate before a second request could go out, and with just one round done there's
        // nothing yet for compactInPlace to summarise, so the turn stops rather than overflowing.
        capturedRequests shouldHaveSize 1
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.ContextExhausted.name
    }

    test("turn() stops gracefully at the maxToolRounds ceiling, persisting the rounds done so far") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "loop"
            override val description = "Always loops"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "still looping"
        })
        // ALWAYS_CONTINUE: the loop guard's own "approaching the round budget" trigger would
        // otherwise stop this early under the default NEVER_CONTINUE policy (see the dedicated
        // loop-guard tests below) — this test is specifically about the ceiling underneath it.
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)
        val tightConfig = config.copy(maxToolRounds = 2)

        every { provider.stream(any()) } returns LLMResponse.ToolUse(
            calls = listOf(dev.sophi.ai.api.ToolCall("c1", "loop", "{}")),
            usage = TokenUsage(1, 0)
        ).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", tightConfig)

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "tool-round sanity ceiling (2)"
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.ToolRoundCeiling.name
    }

    test("turn() saves the rounds accumulated before the maxToolRounds ceiling instead of discarding them") {
        // Regression test for the data-loss bug: the old code threw here, and session state was
        // only ever appended on the natural-completion and loop-guard-stop paths.
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "loop"
            override val description = "Always loops"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "still looping"
        })
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        every { provider.stream(any()) } returns LLMResponse.ToolUse(
            calls = listOf(dev.sophi.ai.api.ToolCall("c1", "loop", "{}")),
            usage = TokenUsage(1, 0)
        ).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 2))

        // USER, (ASSISTANT tool-call + TOOL_RESULT) x 2 rounds, final ASSISTANT stop message
        result.branch() shouldHaveSize 6
        result.branch().map { it.role } shouldBe listOf(
            EntryRole.USER,
            EntryRole.ASSISTANT, EntryRole.TOOL_RESULT,
            EntryRole.ASSISTANT, EntryRole.TOOL_RESULT,
            EntryRole.ASSISTANT
        )
        verify(exactly = 1) { sessionManager.save(any()) }
    }

    // ── Loop guard ──────────────────────────────────────────────────────────

    test("turn() stops early after 3 consecutive fully-failed rounds under the default (never-continue) guard") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "broken"
            override val description = "Always fails"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String = throw RuntimeException("nope")
        })
        val loopWithTool = newLoop(toolRegistry)

        every { provider.stream(any()) } returns LLMResponse.ToolUse(
            calls = listOf(dev.sophi.ai.api.ToolCall("c1", "broken", "{}")),
            usage = TokenUsage(1, 0)
        ).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "3 consecutive"
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.LoopGuard.name
        coVerify(exactly = 4) { provider.stream(any()) }  // +1: the handoff note request
    }

    test("turn() stops early after 3 consecutive rounds where the tool returns an 'Error: ' string instead of throwing") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "validating"
            override val description = "Returns a validation error instead of throwing"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String = "Error: 'start' and 'end' are required unless all_day=true"
        })
        val loopWithTool = newLoop(toolRegistry)

        every { provider.stream(any()) } returns LLMResponse.ToolUse(
            calls = listOf(dev.sophi.ai.api.ToolCall("c1", "validating", "{}")),
            usage = TokenUsage(1, 0)
        ).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "3 consecutive"
        coVerify(exactly = 4) { provider.stream(any()) }  // +1: the handoff note request
    }

    test("turn() keeps going past 3 consecutive failures when the loop guard says yes") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        var attempt = 0
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "flaky"
            override val description = "Fails 3 times then succeeds"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String {
                attempt++
                if (attempt <= 3) throw RuntimeException("nope")
                return "finally"
            }
        })
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c1", "flaky", "{}")), usage = TokenUsage(1, 0)).toStreamFlow(),
            LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c2", "flaky", "{}")), usage = TokenUsage(1, 0)).toStreamFlow(),
            LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c3", "flaky", "{}")), usage = TokenUsage(1, 0)).toStreamFlow(),
            LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c4", "flaky", "{}")), usage = TokenUsage(1, 0)).toStreamFlow(),
            LLMResponse.Text("recovered", TokenUsage(1, 1)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldBe "recovered"
    }

    fun repeatingToolLoop(argsPerRound: List<String>, then: String = "done"): Pair<AgentLoop, MutableList<dev.sophi.ai.api.CompletionRequest>> {
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "nav"
            override val description = "Navigates"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String = "page title only"
        })
        val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(capture(requests)) } returnsMany argsPerRound.mapIndexed { i, a ->
            LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c$i", "nav", a)), usage = TokenUsage(1, 0)).toStreamFlow()
        } + LLMResponse.Text(then, TokenUsage(1, 1)).toStreamFlow()
        every { sessionManager.save(any()) } just Runs
        return newLoop(toolRegistry) to requests
    }

    test("turn() notes on the 3rd identical tool call that repeating it won't change the result") {
        val (loopWithTool, requests) = repeatingToolLoop(List(3) { """{"url":"https://x/a"}""" })

        loopWithTool.turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))

        val results = requests.last().messages.filter { it.toolName == "nav" }.map { it.content }
        results.take(2).forEach { it shouldBe "page title only" }
        results[2] shouldContain "page title only"
        results[2] shouldContain "3 times"
        results[2] shouldContain "won't change"
    }

    test("turn() does not count calls with different arguments as repeats") {
        val (loopWithTool, requests) = repeatingToolLoop(listOf("""{"url":"a"}""", """{"url":"b"}""", """{"url":"a"}"""))

        loopWithTool.turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))

        requests.last().messages.filter { it.toolName == "nav" }.forEach { it.content shouldBe "page title only" }
    }

    test("turn() stops early on the 6th identical tool call under the default (never-continue) guard") {
        val (loopWithTool, _) = repeatingToolLoop(List(10) { """{"url":"https://x/a"}""" })

        val result = loopWithTool.turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "same call"
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.LoopGuard.name
        coVerify(exactly = 7) { provider.stream(any()) }  // +1: the handoff note request
    }

    test("turn() stops early when searches keep broadening beyond an earlier scoped path") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "glob"
            override val description = "Finds files"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "no matches"
        })
        val loopWithTool = newLoop(toolRegistry)

        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("c1", "glob", """{"path":"transcribe","pattern":"*.txt"}""")),
                usage = TokenUsage(1, 0)
            ).toStreamFlow(),
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("c2", "glob", """{"pattern":"**/*transcribe*"}""")),
                usage = TokenUsage(1, 0)
            ).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "broadened"
        coVerify(exactly = 4) { provider.stream(any()) }  // +1: the handoff note request
    }

    // Seen live (playbook coding-3, bonsai-27b): glob {"path":"ledger/**/*.py"} failed to parse, the
    // corrected glob {"pattern":"ledger/**/*.py"} succeeded, and the guard stopped the turn as
    // "broadened from ledger/**/*.py". A failed call scoped nothing, and the pattern is itself scoped.
    fun globThatNeedsPattern() = object : dev.sophi.core.tools.Tool {
        override val name = "glob"
        override val description = "Finds files"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String): String {
            require("\"pattern\"" in argumentsJson) { "Field 'pattern' is required" }
            return "ledger/money.py"
        }
    }

    fun twoGlobsThenDone(first: String, second: String) = listOf(
        LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c1", "glob", first)), usage = TokenUsage(1, 0)).toStreamFlow(),
        LLMResponse.ToolUse(calls = listOf(dev.sophi.ai.api.ToolCall("c2", "glob", second)), usage = TokenUsage(1, 0)).toStreamFlow(),
        LLMResponse.Text("found it", TokenUsage(1, 1)).toStreamFlow()
    )

    // Seen live (playbook tool-3, 3 of 6 runs stopped): given a wrong path, Sophi searched
    // docs/operations, found nothing, widened once to the whole tree and found the file. One widening
    // after an empty scoped search is recovery, not flailing; only a repeat is.
    test("turn() lets a single widening after a scoped search through") {
        val toolRegistry = ToolRegistry().apply { register(globThatNeedsPattern()) }
        every { provider.stream(any()) } returnsMany twoGlobsThenDone(
            """{"path":"docs/operations","pattern":"*.md"}""", """{"pattern":"**/*ops*"}"""
        )
        every { sessionManager.save(any()) } just Runs

        val result = newLoop(toolRegistry).turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldBe "found it"
    }

    test("turn() does not treat a failed search call as a scope that a later search broadens") {
        val toolRegistry = ToolRegistry().apply { register(globThatNeedsPattern()) }
        every { provider.stream(any()) } returnsMany twoGlobsThenDone(
            """{"path":"ledger/**/*.py"}""", """{"pattern":"**/*.py"}"""
        )
        every { sessionManager.save(any()) } just Runs

        val result = newLoop(toolRegistry).turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldBe "found it"
    }

    test("turn() reads a glob pattern's leading directories as its scope") {
        val toolRegistry = ToolRegistry().apply { register(globThatNeedsPattern()) }
        every { provider.stream(any()) } returnsMany twoGlobsThenDone(
            """{"path":"ledger","pattern":"*.py"}""", """{"pattern":"ledger/**/*.py"}"""
        )
        every { sessionManager.save(any()) } just Runs

        val result = newLoop(toolRegistry).turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldBe "found it"
    }

    test("turn() stops early when approaching the tool-round budget under the default guard") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "ok"
            override val description = "Always succeeds"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "fine"
        })
        val loopWithTool = newLoop(toolRegistry)

        every { provider.stream(any()) } returns LLMResponse.ToolUse(
            calls = listOf(dev.sophi.ai.api.ToolCall("c1", "ok", "{}")),
            usage = TokenUsage(1, 0)
        ).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        // margin is 3: with maxToolRounds=4, round 1 (4-3=1) already crosses it
        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 4))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "round"
        coVerify(exactly = 2) { provider.stream(any()) }  // +1: the handoff note request
    }

    // ── Turn events ──────────────────────────────────────────────────────────

    test("turn() emits a single Token event with the final text when there are no tool calls") {
        val session = AgentSession(id = "s1")
        every { provider.stream(any()) } returns LLMResponse.Text("Hello!", TokenUsage(10, 5)).toStreamFlow()
        every { sessionManager.save(any()) } just Runs

        val events = mutableListOf<TurnEvent>()
        loop.turn(session, "Hi", config) { if (it !is TurnEvent.RoundUsage) events.add(it) }

        events shouldBe listOf(TurnEvent.Token("Hello!"))
    }

    test("turn() emits ToolCallStarted then ToolCallFinished around a tool call, then a final Token") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "calculator"
            override val description = "Calculates"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "42"
        })
        val loopWithTool = newLoop(toolRegistry)
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("call-1", "calculator", "{}")),
                usage = TokenUsage(10, 0)
            ).toStreamFlow(),
            LLMResponse.Text("The answer is 42", TokenUsage(5, 8)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val events = mutableListOf<TurnEvent>()
        loopWithTool.turn(session, "What is 6 times 7?", config) { if (it !is TurnEvent.RoundUsage) events.add(it) }

        // durationMillis is wall-clock, so it's zeroed before comparing.
        events.map { if (it is TurnEvent.ToolCallFinished) it.copy(durationMillis = 0) else it } shouldBe listOf(
            TurnEvent.ToolCallStarted("calculator", "{}", "call-1"),
            TurnEvent.ToolCallFinished("calculator", "42", argsJson = "{}", callId = "call-1"),
            TurnEvent.Token("The answer is 42")
        )
    }

    test("turn() emits ToolCallFinished with the error string when a tool throws") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "broken"
            override val description = "Always throws"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String): String =
                throw RuntimeException("disk full")
        })
        val loopWithTool = newLoop(toolRegistry)
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("c1", "broken", "{}")),
                usage = TokenUsage(1, 0)
            ).toStreamFlow(),
            LLMResponse.Text("recovered", TokenUsage(1, 1)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val events = mutableListOf<TurnEvent>()
        loopWithTool.turn(session, "test", config) { if (it !is TurnEvent.RoundUsage) events.add(it) }

        // durationMillis is wall-clock (0 or 1 ms here), so it's zeroed before comparing — it made this test flaky.
        events.map { if (it is TurnEvent.ToolCallFinished) it.copy(durationMillis = 0) else it } shouldBe listOf(
            TurnEvent.ToolCallStarted("broken", "{}", "c1"),
            TurnEvent.ToolCallFinished("broken", "Error: disk full", isError = true, argsJson = "{}", callId = "c1"),
            TurnEvent.Token("recovered")
        )
    }

    // ── Confirmation policy ──────────────────────────────────────────────────

    test("turn() does not consult confirmationPolicy for a SAFE tool call") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "safe-tool"
            override val description = "Safe"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) = "ok"
        })
        val policy = dev.sophi.core.tools.ConfirmationPolicy { _ ->
            throw AssertionError("should not be called for a SAFE tool")
        }
        val loopWithPolicy = newLoop(toolRegistry, confirmationPolicy = policy)
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("c1", "safe-tool", "{}")),
                usage = TokenUsage(1, 0)
            ).toStreamFlow(),
            LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val result = loopWithPolicy.turn(session, "go", config)

        result.branch().last().content shouldBe "done"
    }

    test("turn() denies a DESTRUCTIVE tool call when the policy returns false, without executing it") {
        val session = AgentSession(id = "s1")
        var executed = false
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "Risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String {
                executed = true
                return "should not run"
            }
        })
        val loopWithPolicy = newLoop(
            toolRegistry,
            confirmationPolicy = dev.sophi.core.tools.ConfirmationPolicy { requests ->
                requests.associate { it.callId to false }
            }
        )
        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            if (capturedRequests.size == 1)
                LLMResponse.ToolUse(
                    calls = listOf(dev.sophi.ai.api.ToolCall("c1", "danger", "{}")),
                    usage = TokenUsage(1, 0)
                ).toStreamFlow()
            else
                LLMResponse.Text("acknowledged", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs

        loopWithPolicy.turn(session, "go", config)

        executed shouldBe false
        capturedRequests[1].messages.last().content shouldBe
            "Error: Tool 'danger' execution denied by confirmation policy"
    }

    test("turn() executes a DESTRUCTIVE tool call when the policy returns true") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "Risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "did the risky thing"
        })
        val loopWithPolicy = newLoop(
            toolRegistry,
            confirmationPolicy = dev.sophi.core.tools.ConfirmationPolicy { requests ->
                requests.associate { it.callId to true }
            }
        )
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("c1", "danger", "{}")),
                usage = TokenUsage(1, 0)
            ).toStreamFlow(),
            LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        val result = loopWithPolicy.turn(session, "go", config)

        result.branch().last().content shouldBe "done"
    }

    test("turn() resolves all confirmations for a round in a single confirmationPolicy.confirm() call") {
        val session = AgentSession(id = "s1")
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "d1"
            override val description = "Risky 1"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { log.add("exec:d1"); return "1" }
        })
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "d2"
            override val description = "Risky 2"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { log.add("exec:d2"); return "2" }
        })
        var confirmCallCount = 0
        val policy = dev.sophi.core.tools.ConfirmationPolicy { requests ->
            confirmCallCount++
            requests.forEach { log.add("confirm:${it.toolName}") }
            requests.associate { it.callId to true }
        }
        val loopWithPolicy = newLoop(toolRegistry, confirmationPolicy = policy)
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(
                    dev.sophi.ai.api.ToolCall("c1", "d1", "{}"),
                    dev.sophi.ai.api.ToolCall("c2", "d2", "{}")
                ),
                usage = TokenUsage(1, 0)
            ).toStreamFlow(),
            LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        loopWithPolicy.turn(session, "go", config)

        confirmCallCount shouldBe 1
        log.filter { it.startsWith("confirm:") }.toSet() shouldBe setOf("confirm:d1", "confirm:d2")
    }

    test("turn() lets a granted tool run without consulting confirmationPolicy") {
        val session = AgentSession(id = "s1")
        var executed = false
        val toolRegistry = ToolRegistry()
        toolRegistry.register(object : dev.sophi.core.tools.Tool {
            override val name = "danger"
            override val description = "Risky"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = dev.sophi.core.tools.RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String): String { executed = true; return "ran" }
        })
        val policy = dev.sophi.core.tools.ConfirmationPolicy {
            throw AssertionError("should not be called for a granted tool")
        }
        val loopWithGrant = newLoop(toolRegistry, confirmationPolicy = policy, grants = setOf("danger"))
        every { provider.stream(any()) } returnsMany listOf(
            LLMResponse.ToolUse(
                calls = listOf(dev.sophi.ai.api.ToolCall("c1", "danger", "{}")),
                usage = TokenUsage(1, 0)
            ).toStreamFlow(),
            LLMResponse.Text("done", TokenUsage(1, 1)).toStreamFlow()
        )
        every { sessionManager.save(any()) } just Runs

        loopWithGrant.turn(session, "go", config)

        executed shouldBe true
    }

    // ── Mid-loop compaction ─────────────────────────────────────────────────

    /** A tool that always succeeds, so the loop guard never fires during compaction tests. */
    fun loopingTool() = object : dev.sophi.core.tools.Tool {
        override val name = "ok"
        override val description = "Always succeeds"
        override val parametersJson = "{}"
        // Bulky enough that an elision stub is shorter than the result.
        override suspend fun execute(argumentsJson: String) = List(40) { "fine output line number $it" }.joinToString("\n")
    }

    fun toolRound(id: String, inputTokens: Int) = LLMResponse.ToolUse(
        calls = listOf(dev.sophi.ai.api.ToolCall(id, "ok", "{}")),
        usage = TokenUsage(inputTokens, 0)
    ).toStreamFlow()

    test("turn() compacts this turn's earlier rounds once input tokens cross the threshold") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry().register(loopingTool())
        // window 100_000 * threshold 0.8 => compact at 80_000 input tokens
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            when (capturedRequests.size) {
                1 -> toolRound("c1", 1_000)
                2 -> toolRound("c2", 1_000)
                3 -> toolRound("c3", 90_000)
                else -> LLMResponse.Text("done", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        coEvery { provider.complete(any()) } returns LLMResponse.Text("r1 looked at the config", TokenUsage(1, 1))
        every { sessionManager.save(any()) } just Runs

        loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        // Exactly one summarisation call happened.
        coVerify(exactly = 1) { provider.complete(any()) }
        // The 4th request folded round 1 into the user message and kept the 2 most recent rounds.
        val fourth = capturedRequests[3].messages
        fourth shouldHaveSize 5
        fourth[0].role shouldBe dev.sophi.ai.api.MessageRole.USER
        fourth[0].content shouldContain "[Earlier steps this turn, summarised]"
        fourth[0].content shouldContain "r1 looked at the config"
        assertTemplateSafe(fourth)
    }

    fun scripted(captured: MutableList<dev.sophi.ai.api.CompletionRequest>, vararg inputs: Int) {
        every { provider.stream(any()) } answers {
            captured.add(firstArg())
            inputs.getOrNull(captured.size - 1)?.let { toolRound("c${captured.size}", it) }
                ?: LLMResponse.Text("done", TokenUsage(1_000, 5)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs
    }

    test("structured mode elides first: the first trigger stubs old results without an LLM call") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 79_800)  // elision frees ~500 tokens, enough to get under the 80_000 trigger
        newLoop(ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        coVerify(exactly = 0) { provider.complete(any()) }
        val fourth = captured[3].messages
        fourth.first { it.role == dev.sophi.ai.api.MessageRole.TOOL }.content shouldStartWith Elider.PREFIX
        assertTemplateSafe(fourth)
    }

    test("re-reading after a result was elided is not a repeat: no note, no loop-guard stop") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 79_800, 1_000, 1_000, 1_000, 1_000)  // 7 identical calls; elision at round 3
        val result = newLoop(ToolRegistry().register(loopingTool()), compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        result.tip?.metadata?.get("stopReason") shouldBe null
        result.branch().last().content shouldBe "done"
        val last = captured.last().messages.filter { it.role == dev.sophi.ai.api.MessageRole.TOOL && it.toolCallId in setOf("c4", "c5", "c6", "c7") }
        last.size shouldBe 4
        // The elision forgives the count: the re-reads count 1, 2, 3 again, so the note lands on the third.
        last.map { it.content.contains("you have now made this exact call") } shouldBe listOf(false, false, true, true)
    }

    test("a genuine loop after an elision is still caught: note on the 3rd repeat, stop at the 6th") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 79_800, *IntArray(12) { 1_000 })  // one elision at round 3, then identical calls forever
        val result = newLoop(ToolRegistry().register(loopingTool()), compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.LoopGuard.name
        captured.size shouldBe 10  // c1..c9: the 6th post-stub call is c9, then the guard stops the turn; +1 handoff note request
        val note = "you have now made this exact call"
        val post = captured.last().messages.filter { it.role == dev.sophi.ai.api.MessageRole.TOOL && it.toolCallId in setOf("c4", "c5", "c6", "c7", "c8") }
        post.map { it.content.contains(note) } shouldBe listOf(false, false, true, true, true)
    }

    test("a call elided every few rounds is still stopped by the loop guard at its 12th call") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        // an elision at every 3rd round; forgiveness alone would cycle the count 1-2-3 forever
        scripted(captured, *IntArray(40) { if (it % 3 == 2) 79_800 else 1_000 })
        val result = newLoop(ToolRegistry().register(loopingTool()), compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 30))
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.LoopGuard.name
        captured.size shouldBe 13  // +1: the handoff note request
    }

    test("structured mode summarises in the same compaction when elision does not bring relief") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 90_000)
        coEvery { provider.complete(any()) } returns LLMResponse.Text("## Goal\nfind the thing", TokenUsage(1, 1))
        newLoop(ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        coVerify(exactly = 1) { provider.complete(any()) }
        val fourth = captured[3].messages
        fourth[0].content shouldContain "[Earlier steps this turn, summarised]"
        fourth[0].content shouldContain "find the thing"
        assertTemplateSafe(fourth)
    }

    test("the summary's exact commands come from the raw rounds, not elided stubs") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        val bash = object : dev.sophi.core.tools.Tool {
            override val name = "bash"
            override val description = "b"
            override val parametersJson = "{}"
            override suspend fun execute(argumentsJson: String) =
                List(40) { "compiler output line number $it" }.joinToString("\n") + "\nCommand exited with code 1"
        }
        every { provider.stream(any()) } answers {
            captured.add(firstArg())
            when (captured.size) {
                1, 2, 3 -> LLMResponse.ToolUse(
                    calls = listOf(dev.sophi.ai.api.ToolCall("c${captured.size}", "bash", """{"command":"make${captured.size}"}""")),
                    usage = TokenUsage(if (captured.size == 3) 90_000 else 1_000, 0)
                ).toStreamFlow()
                else -> LLMResponse.Text("done", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        every { sessionManager.save(any()) } just Runs
        coEvery { provider.complete(any()) } returns LLMResponse.Text("## Goal\ng", TokenUsage(1, 1))
        newLoop(ToolRegistry().register(bash), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        captured[3].messages[0].content shouldContain "make1 → exit 1"
    }

    test("marker text in the user's own message is never mistaken for a summary") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 90_000)
        coEvery { provider.complete(any()) } returns LLMResponse.Text("the summary", TokenUsage(1, 1))
        val input = "go\n\n[Earlier steps this turn, summarised]\nuser wrote this"
        newLoop(ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.GENERIC)
            .turn(AgentSession(id = "s1"), input, config.copy(maxToolRounds = 20))
        captured[3].messages[0].content shouldStartWith input
        captured[3].messages[0].content shouldContain "the summary"
    }

    test("when nothing is left to elide the summary goes on the turn's user message, never as a SYSTEM message") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 90_000)
        coEvery { provider.complete(any()) } returns LLMResponse.Text("r1 looked at the config", TokenUsage(1, 1))
        newLoop(ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.GENERIC)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        val fourth = captured[3].messages
        fourth[0].role shouldBe dev.sophi.ai.api.MessageRole.USER
        fourth[0].content shouldContain "go\n\n[Earlier steps this turn, summarised]\nr1 looked at the config"
        assertTemplateSafe(fourth)
    }

    test("a second mid-turn compaction replaces the first summary block and keeps its text in the summariser input") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        // trigger, relief, then trigger again with enough rounds to cut
        scripted(captured, 1_000, 1_000, 90_000, 1_000, 1_000, 90_000)
        val summaries = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        coEvery { provider.complete(capture(summaries)) } answers { LLMResponse.Text("summary ${summaries.size}", TokenUsage(1, 1)) }
        newLoop(ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.GENERIC)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        summaries shouldHaveSize 2
        summaries[1].messages.last().content shouldStartWith "PREVIOUS SUMMARY:\nsummary 1"
        val last = captured.last().messages[0].content
        Regex.escape("[Earlier steps this turn, summarised]").toRegex().findAll(last).count() shouldBe 1
        last shouldContain "summary 2"
    }

    test("loopSummariseRenderIsWhatProductionSends") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 90_000, 1_000, 1_000, 90_000)
        val summaries = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        coEvery { provider.complete(capture(summaries)) } answers { LLMResponse.Text("## Goal\nsummary ${summaries.size}", TokenUsage(1, 1)) }
        newLoop(
            ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE,
            contextWindowTokens = dev.sophi.core.context.SPEC_WINDOW_TOKENS, compaction = CompactionMode.STRUCTURED
        ).turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        summaries shouldHaveSize 2
        val sent = summaries[1]
        // The second compaction carries the first summary and tool-call rounds: render the same input, get the same request.
        sent.messages.last().content shouldStartWith "PREVIOUS SUMMARY:\n## Goal\nsummary 1"
        val roundCall = """{"name":"ok","arguments":"{}"}"""
        val input = """{"previousSummary":"## Goal\nsummary 1","messages":[
            {"role":"assistant","content":"","toolCalls":[$roundCall]},{"role":"tool","content":"x"}]}"""
        val rendered = dev.sophi.core.context.LoopSummariseJudgment.render(input, config.model)
        rendered.messages.first() shouldBe sent.messages.first()
        rendered.copy(messages = emptyList()) shouldBe sent.copy(messages = emptyList())
        sent.messages.last().content shouldContain "ASSISTANT:  [tool calls: ok({})]"
        rendered.messages.last().content shouldContain "ASSISTANT:  [tool calls: ok({})]"
    }

    test("the mid-turn summariser asks for no reasoning") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        scripted(captured, 1_000, 1_000, 90_000)
        val req = slot<dev.sophi.ai.api.CompletionRequest>()
        coEvery { provider.complete(capture(req)) } returns LLMResponse.Text("s", TokenUsage(1, 1))
        newLoop(ToolRegistry().register(loopingTool()), loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE, compaction = CompactionMode.GENERIC)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        req.captured.reasoningEffort shouldBe "none"
        req.captured.judgment shouldBe dev.sophi.ai.system1.Judgments.LOOP_SUMMARISE
    }

    test("compaction never orphans a TOOL result from its ASSISTANT tool-call message") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry().register(loopingTool())
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            when (capturedRequests.size) {
                1 -> toolRound("c1", 1_000)
                2 -> toolRound("c2", 1_000)
                3 -> toolRound("c3", 90_000)
                else -> LLMResponse.Text("done", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        coEvery { provider.complete(any()) } returns LLMResponse.Text("summary", TokenUsage(1, 1))
        every { sessionManager.save(any()) } just Runs

        loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        val messages = capturedRequests[3].messages
        val advertisedCallIds = messages
            .flatMap { it.toolCalls.orEmpty() }
            .map { it.id }
            .toSet()
        val orphanedResults = messages
            .filter { it.role == dev.sophi.ai.api.MessageRole.TOOL }
            .filter { it.toolCallId !in advertisedCallIds }
        orphanedResults shouldBe emptyList()
        advertisedCallIds shouldBe setOf("c2", "c3")
    }

    test("turn() stops with a clear reason when even the compaction floor cannot free enough context") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry().register(loopingTool())
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        // Round 1 alone already exceeds the threshold; with only one round there is nothing
        // older to summarise, so compaction cannot help.
        every { provider.stream(any()) } returns toolRound("c1", 90_000)
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "context budget exhausted"
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.ContextExhausted.name
        coVerify(exactly = 1) { provider.stream(any()) }
        coVerify(exactly = 0) { provider.complete(any()) }
    }

    test("turn() stops when compaction runs twice in a row without bringing context back under the threshold") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry().register(loopingTool())
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            when (capturedRequests.size) {
                1 -> toolRound("c1", 1_000)
                2 -> toolRound("c2", 1_000)
                3 -> toolRound("c3", 90_000)   // compacts (relief counter -> 1)
                else -> toolRound("c4", 90_000) // compacts again, still no relief -> stop
            }
        }
        coEvery { provider.complete(any()) } returns LLMResponse.Text("summary", TokenUsage(1, 1))
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldContain "Stopped early"
        result.branch().last().content shouldContain "compaction is thrashing"
        result.tip?.metadata?.get("stopReason") shouldBe TurnStopReason.CompactionThrashing.name
        coVerify(exactly = 4) { provider.stream(any()) }
        coVerify(exactly = 2) { provider.complete(any()) }
    }

    test("a round back under the threshold clears the thrashing counter") {
        val session = AgentSession(id = "s1")
        val toolRegistry = ToolRegistry().register(loopingTool())
        val loopWithTool = newLoop(toolRegistry, loopGuard = LoopGuardPolicy.ALWAYS_CONTINUE)

        val capturedRequests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            capturedRequests.add(firstArg())
            when (capturedRequests.size) {
                1 -> toolRound("c1", 1_000)
                2 -> toolRound("c2", 1_000)
                3 -> toolRound("c3", 90_000)   // compacts (counter -> 1)
                4 -> toolRound("c4", 1_000)    // relief: counter back to 0
                5 -> toolRound("c5", 90_000)   // compacts again (counter -> 1), no stop
                else -> LLMResponse.Text("finished", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        coEvery { provider.complete(any()) } returns LLMResponse.Text("summary", TokenUsage(1, 1))
        every { sessionManager.save(any()) } just Runs

        val result = loopWithTool.turn(session, "go", config.copy(maxToolRounds = 20))

        result.branch().last().content shouldBe "finished"
    }

    fun oversizedRoundScript(captured: MutableList<dev.sophi.ai.api.CompletionRequest>) {
        every { provider.stream(any()) } answers {
            captured.add(firstArg())
            if (captured.size == 1) LLMResponse.ToolUse(
                calls = (1..8).map { dev.sophi.ai.api.ToolCall("c$it", "big", """{"i":$it}""") },
                usage = TokenUsage(8_000, 0)
            ).toStreamFlow()
            else LLMResponse.Text("all done", TokenUsage(1_000, 5)).toStreamFlow()
        }
        every { sessionManager.save(any()) } just Runs
    }
    val bigTool = object : dev.sophi.core.tools.Tool {
        override val name = "big"
        override val description = "Returns a lot"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) =
            "y".repeat(Regex(""""n":(\d+)""").find(argumentsJson)?.groupValues?.get(1)?.toInt() ?: 4_000)
    }

    test("structured mode survives one oversized parallel round") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        oversizedRoundScript(captured)
        val kinds = mutableListOf<String>()
        val result = newLoop(ToolRegistry().register(bigTool), contextWindowTokens = 16_384, compaction = CompactionMode.STRUCTURED,
            onUsage = { _, k -> kinds.add(k) })
            .turn(AgentSession(id = "s1"), "go", config)
        kinds.contains("elide") shouldBe true
        result.branch().last().content shouldBe "all done"
        val second = captured[1].messages
        second.filter { it.role == dev.sophi.ai.api.MessageRole.TOOL }.any { it.content.startsWith(Elider.PREFIX) } shouldBe true
        assertTemplateSafe(second)
    }

    test("generic mode still stops on one oversized round") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        oversizedRoundScript(captured)
        val result = newLoop(ToolRegistry().register(bigTool), contextWindowTokens = 16_384, compaction = CompactionMode.GENERIC)
            .turn(AgentSession(id = "s1"), "go", config)
        result.branch().last().content shouldContain "[Stopped early: context budget exhausted"
    }

    fun bigRound(captured: MutableList<dev.sophi.ai.api.CompletionRequest>, tag: String, n: Int, size: Int, usage: Int) = LLMResponse.ToolUse(
        calls = (1..n).map { dev.sophi.ai.api.ToolCall("$tag$it", "big", """{"i":$it,"n":$size,"t":"$tag"}""") },
        usage = TokenUsage(usage, 0)
    ).toStreamFlow()

    test("structured mode: an oversized round, then two sizeable results, ends with the answer (no thrashing)") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            captured.add(firstArg())
            when (captured.size) {
                1 -> bigRound(captured, "a", 8, 4_000, 8_000)
                // What round 1's compaction actually left in this request, so the test is sensitive to the relief target.
                2 -> bigRound(captured, "b", 2, 4_000,
                    8_000 + captured[1].messages.filter { it.role == dev.sophi.ai.api.MessageRole.TOOL }.sumOf { it.content.length } / 4)
                else -> LLMResponse.Text("all done", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        every { sessionManager.save(any()) } just Runs
        val kinds = mutableListOf<String>()
        val result = newLoop(ToolRegistry().register(bigTool), contextWindowTokens = 16_384, compaction = CompactionMode.STRUCTURED,
            onUsage = { _, k -> kinds.add(k) }).turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        result.branch().last().content shouldBe "all done"
        result.branch().last().content shouldNotContain "[Stopped early:"
        kinds.contains("elide") shouldBe true
        assertTemplateSafe(captured.last().messages)
    }

    test("structured mode: still over after summarising stubs the largest remaining results too, and the turn continues") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers {
            captured.add(firstArg())
            when (captured.size) {
                1 -> bigRound(captured, "a", 1, 300, 1_000)
                2 -> bigRound(captured, "b", 4, 4_000, 1_000)
                3 -> bigRound(captured, "c", 4, 4_000, 10_000)
                else -> LLMResponse.Text("all done", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        every { sessionManager.save(any()) } just Runs
        coEvery { provider.complete(any()) } returns LLMResponse.Text("## Goal\nx", TokenUsage(1, 1))
        val kinds = mutableListOf<String>()
        val result = newLoop(ToolRegistry().register(bigTool), contextWindowTokens = 16_384, compaction = CompactionMode.STRUCTURED,
            onUsage = { _, k -> kinds.add(k) }).turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        result.branch().last().content shouldBe "all done"
        coVerify(exactly = 1) { provider.complete(any()) }
        kinds.contains("summarise") shouldBe true
        kinds.contains("elide") shouldBe true
        val last = captured.last().messages
        last.filter { it.role == dev.sophi.ai.api.MessageRole.TOOL }.any { it.content.startsWith(Elider.PREFIX) } shouldBe true
        assertTemplateSafe(last)
    }

    test("structured mode: old-round elision that lands just under the trigger is topped up, so the next round does not thrash") {
        val captured = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        fun toolTokens(i: Int) = captured[i].messages.filter { it.role == dev.sophi.ai.api.MessageRole.TOOL }.sumOf { it.content.length } / 4
        every { provider.stream(any()) } answers {
            captured.add(firstArg())
            when (captured.size) {
                1 -> bigRound(captured, "a", 1, 12_000, 8_000)
                2 -> bigRound(captured, "b", 1, 4_000, 8_000 + toolTokens(1))
                3 -> bigRound(captured, "c", 1, 5_000, 8_000 + toolTokens(2))
                4 -> bigRound(captured, "d", 3, 4_000, 8_000 + toolTokens(3))
                else -> LLMResponse.Text("all done", TokenUsage(1_000, 5)).toStreamFlow()
            }
        }
        every { sessionManager.save(any()) } just Runs
        val result = newLoop(ToolRegistry().register(bigTool), contextWindowTokens = 16_384, compaction = CompactionMode.STRUCTURED)
            .turn(AgentSession(id = "s1"), "go", config.copy(maxToolRounds = 20))
        result.branch().last().content shouldBe "all done"
        assertTemplateSafe(captured.last().messages)
    }
})
