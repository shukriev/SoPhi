package dev.sophi.cli

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.learning.JsonlLog
import dev.sophi.sdk.Sophi
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import io.kotest.matchers.collections.shouldContain

private const val TEST_CONTEXT_WINDOW = 100_000

class TuiEngineTest : FunSpec({
    val provider = mockk<LLMProvider>()
    val sessionManager = mockk<SessionManager>(relaxed = true)
    val config = AgentConfig(model = "test-model")
    // Built through the public builder: SophiRuntime's constructor is internal to sophi-sdk,
    // and this is the same path sophi-cli takes. ALLOW_ALL is explicit because RuntimeBuilder
    // defaults to DENY_ALL where a bare AgentLoop defaulted to ALLOW_ALL.
    val runtime = Sophi.runtime {
        this.provider = provider
        model = "test-model"
        contextWindowTokens(TEST_CONTEXT_WINDOW)
        sessionsDir = tempdir().toPath()
        confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
    }
    val slashOutput = mutableListOf<String>()
    val slashHandler = SlashHandler(sessionManager, null, config) { slashOutput.add(it) }

    beforeTest {
        clearMocks(provider, sessionManager)
        slashOutput.clear()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("response"))
    }

    fun buildEngine(
        lines: List<String>, mask: (String) -> String = { it },
        restartAllowed: suspend () -> Boolean = { true }, canRestart: () -> Boolean = { true },
    ): TuiEngine {
        val input = ScriptedInputSource(lines)
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        return TuiEngine(turnController, slashHandler, input, mask = mask, restartAllowed = restartAllowed, canRestart = canRestart)
    }

    // ---- End-to-end: the real migrated stack, assembled by buildCliRuntime ----

    test("a turn driven through the migrated stack persists the assistant reply to the session") {
        val dir = tempdir().toPath()
        every { provider.stream(any()) } returns flowOf(StreamEvent.Content("hello!"))
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(dir), provider = provider,
            terminal = com.github.ajalt.mordant.terminal.Terminal(),
            input = ScriptedInputSource(emptyList())
        ))
        val input = ScriptedInputSource(listOf("hi", "exit"))
        val controller = TurnController(cli.runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        TuiEngine(controller, slashHandler, input).run(cli.session)

        val saved = cli.runtime.sessionManager.load(cli.session.id)
        saved.entries.any { it.role == EntryRole.ASSISTANT && it.content == "hello!" } shouldBe true
    }

    test("an interrupted turn still records the session as completed, not errored") {
        val dir = tempdir().toPath()
        val input = ScriptedInputSource(emptyList())
        every { provider.stream(any()) } returns flow {
            emit(StreamEvent.Content("par"))
            input.signalEsc()
            delay(Long.MAX_VALUE)
        }
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(dir), provider = provider,
            terminal = com.github.ajalt.mordant.terminal.Terminal(),
            input = ScriptedInputSource(emptyList())
        ))
        val rendered = mutableListOf<String>()
        val controller = TurnController(cli.runtime, input, LiveRegion(StringBuilder()) { 80 }) { rendered.add(it) }

        controller.runTurn(cli.session, "hi")
        cli.runtime.learningPlugin!!.recordSessionEnd(cli.session.id)

        // Guards against this passing vacuously: the turn must really have been interrupted
        // rather than completing normally.
        rendered shouldBe listOf("sophi › " + ResponseRenderer.renderText("par") + " [interrupted]")

        // The whole point of the cancellation work: an interrupt is not a failure, and the turn
        // is still counted. Before the fix this wrote "error" and turns=0.
        val outcomes = JsonlLog(dir.resolve("learning").resolve("session-outcomes.jsonl")).readAll()
        outcomes.last() shouldContain "\"outcome\":\"completed\""
        outcomes.last() shouldContain "\"turns\":1"
    }

    test("the bar is Idle while readLine waits and Running during a turn") {
        val bar = RecordingStatusBar()
        val input = ScriptedInputSource(listOf("hi", "exit"))
        every { provider.stream(any()) } answers { bar.activities += Activity.Running("probe"); flowOf(StreamEvent.Content("ok")) }
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        TuiEngine(turnController, slashHandler, input, statusBar = bar).run(AgentSession(id = "s1"))
        bar.activities.take(3) shouldBe listOf(Activity.Idle, Activity.Running(null), Activity.Running("probe"))
        bar.activities.last() shouldBe Activity.Idle
    }

    test("/research <q> runs one turn whose input is the research recipe") {
        val requests = mutableListOf<dev.sophi.ai.api.CompletionRequest>()
        every { provider.stream(any()) } answers { requests += firstArg<dev.sophi.ai.api.CompletionRequest>(); flowOf(StreamEvent.Content("ok")) }
        buildEngine(listOf("/research what is X?", "exit")).run(AgentSession(id = "s1"))
        requests.size shouldBe 1
        requests.single().messages.last().content shouldBe dev.sophi.core.reports.researchPrompt("/research what is X?")
        slashOutput shouldBe emptyList()
    }

    test("/research with no question prints the usage and runs no turn") {
        buildEngine(listOf("/research", "exit")).run(AgentSession(id = "s1"))
        verify(exactly = 0) { provider.stream(any()) }
        slashOutput shouldBe listOf("Usage: /research <question>")
    }

    test("the bar is Running while /day waits for its lede") {
        val bar = RecordingStatusBar()
        val input = ScriptedInputSource(listOf("/day", "exit"))
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        TuiEngine(turnController, slashHandler, input, statusBar = bar).run(AgentSession(id = "s1"))
        bar.activities.take(2) shouldBe listOf(Activity.Idle, Activity.Running(null))
    }

    test("the bar is Running while /update downloads") {
        val bar = RecordingStatusBar()
        val input = ScriptedInputSource(listOf("/update", "exit"))
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        TuiEngine(turnController, slashHandler, input, statusBar = bar).run(AgentSession(id = "s1"))
        bar.activities.take(2) shouldBe listOf(Activity.Idle, Activity.Running(null))
    }

    test("the bar is Running during a /research turn") {
        val bar = RecordingStatusBar()
        val input = ScriptedInputSource(listOf("/research what is X?", "exit"))
        every { provider.stream(any()) } answers { bar.activities += Activity.Running("probe"); flowOf(StreamEvent.Content("ok")) }
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        TuiEngine(turnController, slashHandler, input, statusBar = bar).run(AgentSession(id = "s1"))
        bar.activities.take(3) shouldBe listOf(Activity.Idle, Activity.Running(null), Activity.Running("probe"))
    }

    test("run() calls provider.stream() once for each regular input line") {
        buildEngine(listOf("hello", "exit")).run(AgentSession(id = "s1"))
        verify(exactly = 1) { provider.stream(any()) }
    }

    test("run() routes slash commands to slashHandler without calling stream()") {
        every { sessionManager.list() } returns emptyList()
        buildEngine(listOf("/list", "exit")).run(AgentSession(id = "s1"))
        verify(exactly = 0) { provider.stream(any()) }
        slashOutput shouldBe listOf("No saved sessions.")
    }

    test("a slash command that throws prints an error line and the session goes on") {
        every { sessionManager.list() } throws IllegalStateException("sessions dir unreadable")
        buildEngine(listOf("/list", "hello", "exit")).run(AgentSession(id = "s1"))
        slashOutput.single() shouldContain "sessions dir unreadable"
        verify(exactly = 1) { provider.stream(any()) }
    }

    test("a slash command's error line is masked") {
        every { sessionManager.list() } throws IllegalStateException("bad key sk-secret-value-123")
        buildEngine(listOf("/list", "exit"), mask = { it.replace("sk-secret-value-123", "[REDACTED:secret]") }).run(AgentSession(id = "s1"))
        slashOutput.single() shouldBe "✗ /list failed: bad key [REDACTED:secret]"
    }

    test("run() stops on 'exit' before any provider call") {
        buildEngine(listOf("exit", "unreachable")).run(AgentSession(id = "s1"))
        verify(exactly = 0) { provider.stream(any()) }
    }

    test("/restart ends the loop asking for a restart; exit ends it plainly") {
        buildEngine(listOf("/Restart", "unreachable")).run(AgentSession(id = "s1")) shouldBe EngineExit.RESTART
        buildEngine(listOf("exit")).run(AgentSession(id = "s1")) shouldBe EngineExit.END
        verify(exactly = 0) { provider.stream(any()) }
    }

    test("/restart that is not allowed stays in the session") {
        buildEngine(listOf("/restart", "exit"), restartAllowed = { false }).run(AgentSession(id = "s1")) shouldBe EngineExit.END
    }

    test("/restart with no way to start SoPhi again says so and stays") {
        buildEngine(listOf("/restart", "exit"), canRestart = { false }).run(AgentSession(id = "s1")) shouldBe EngineExit.END
        slashOutput shouldBe listOf("Couldn't restart: no way to start SoPhi again found.")
    }

    test("run() stops on 'quit'") {
        buildEngine(listOf("quit")).run(AgentSession(id = "s1"))
        verify(exactly = 0) { provider.stream(any()) }
    }

    test("run() skips blank and empty lines") {
        buildEngine(listOf("", "  ", "hi", "")).run(AgentSession(id = "s1"))
        verify(exactly = 1) { provider.stream(any()) }
    }

    test("run() stops when the input source is exhausted (EOF)") {
        buildEngine(emptyList()).run(AgentSession(id = "s1"))
        verify(exactly = 0) { provider.stream(any()) }
    }

    test("run() processes a hub-originated message the same way as a typed line") {
        val input = object : InputSource {
            // Never returns — simulates the user not typing anything, so the hub message must
            // be what actually drives the loop forward.
            override suspend fun readLine(prefill: String, hints: Boolean): String? { delay(Long.MAX_VALUE); return null }
            override suspend fun awaitEsc() { delay(Long.MAX_VALUE) }
            override suspend fun awaitControlKeys(toggleKey: Char, onToggle: suspend () -> Unit, onKey: (suspend (TurnKey) -> Unit)?) { delay(Long.MAX_VALUE) }
            override suspend fun awaitYesNo(): Boolean = false
        }
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        val hubMessages = Channel<String>(Channel.UNLIMITED)
        val engine = TuiEngine(turnController, slashHandler, input, hubMessages)

        hubMessages.trySend("hello from companion")
        hubMessages.trySend("exit")

        withTimeout(5000) { engine.run(AgentSession(id = "s1")) }
        verify(exactly = 1) { provider.stream(any()) }
    }

    test("run() still responds to a typed line when a hub channel is present but empty") {
        val hubMessages = Channel<String>(Channel.UNLIMITED)
        val input = ScriptedInputSource(listOf("hello", "exit"))
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        val engine = TuiEngine(turnController, slashHandler, input, hubMessages)

        withTimeout(5000) { engine.run(AgentSession(id = "s1")) }
        verify(exactly = 1) { provider.stream(any()) }
    }

    test("the next prompt is prefilled with the draft") {
        val input = ScriptedInputSource(listOf("hi"))
        val screen = StringBuilder()
        every { provider.stream(any()) } returns flow {
            emit(StreamEvent.Content("par"))
            input.type(*"half".map { TurnKey.Text(it) }.toTypedArray())
            withTimeout(5000) { while ("› half" !in screen.toString()) delay(10) }
            input.signalEsc()
            delay(Long.MAX_VALUE)
        }
        val turnController = TurnController(runtime, input, LiveRegion(screen) { 80 }) {}

        TuiEngine(turnController, slashHandler, input).run(AgentSession(id = "s1"))

        input.prefills shouldContain "half"
    }

    test("a hub message arriving first keeps the draft for the next prompt") {
        val prefills = mutableListOf<String>()
        val hubMessages = Channel<String>(Channel.UNLIMITED)
        val keys = ScriptedInputSource(emptyList())
        val input = object : InputSource by keys {
            override suspend fun readLine(prefill: String, hints: Boolean): String? {
                prefills += prefill
                // prompts 1 and 2: the user doesn't type, a companion message wins; prompt 3: exit
                when (prefills.size) {
                    1 -> hubMessages.trySend("first")
                    2 -> hubMessages.trySend("second")
                    else -> return "exit"
                }
                delay(Long.MAX_VALUE); return null
            }
        }
        val screen = StringBuilder()
        var calls = 0
        every { provider.stream(any()) } answers {
            if (calls++ > 0) flowOf(StreamEvent.Content("ok")) else flow {
                // the first turn: the user types half a line, then presses ESC
                keys.type(*"half".map { TurnKey.Text(it) }.toTypedArray())
                withTimeout(5000) { while ("› half" !in screen.toString()) delay(10) }
                keys.signalEsc()
                delay(Long.MAX_VALUE)
            }
        }
        val turnController = TurnController(runtime, input, LiveRegion(screen) { 80 }) {}

        withTimeout(5000) { TuiEngine(turnController, slashHandler, input, hubMessages).run(AgentSession(id = "s1")) }

        prefills shouldBe listOf("", "half", "half")
    }

    test("an ask from an artifact page is the next prompt's prefill, and is sent fenced as data") {
        val asks = dev.sophi.artifacts.Asks(tempdir().toPath())
        asks.add(dev.sophi.artifacts.Ask("s1", "art-00000001", "Flow", "Split \"Auth\" into parts", 1L))
        asks.add(dev.sophi.artifacts.Ask("s2", "art-00000001", "Flow", "not mine", 1L))
        val ask = "[from artifact “Flow” art-00000001] Split \"Auth\" into parts"
        val input = ScriptedInputSource(listOf("$ask\nplease", "exit"))
        val sent = mutableListOf<String>()
        every { provider.stream(any()) } answers {
            sent += firstArg<Any>().toString()
            flowOf(StreamEvent.Content("ok"))
        }
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        TuiEngine(turnController, slashHandler, input, asks = asks).run(AgentSession(id = "s1"))
        input.prefills.first() shouldBe "$ask\n"
        asks.take("s2").size shouldBe 1
        asks.isOpen("s1") shouldBe true
        sent.single() shouldContain "<tool_data source=\"artifact-ask\">\n$ask\n</tool_data>\nplease"
    }

    test("an ask that comes while the prompt waits is offered to it") {
        val asks = dev.sophi.artifacts.Asks(tempdir().toPath())
        val keys = ScriptedInputSource(emptyList())
        val offered = kotlinx.coroutines.CompletableDeferred<String>()
        val input = object : InputSource by keys {
            override suspend fun readLine(prefill: String, hints: Boolean): String? {
                asks.add(dev.sophi.artifacts.Ask("s1", "art-00000001", "Flow", "Explain \"A\"", 1L))
                offered.await()
                return "exit"
            }
            override fun offerDraft(text: String): Boolean { offered.complete(text); return true }
        }
        val turnController = TurnController(runtime, input, LiveRegion(StringBuilder()) { 80 }) {}
        withTimeout(10_000) { TuiEngine(turnController, slashHandler, input, asks = asks).run(AgentSession(id = "s1")) }
        offered.await() shouldBe "[from artifact “Flow” art-00000001] Explain \"A\"\n"
    }
})
