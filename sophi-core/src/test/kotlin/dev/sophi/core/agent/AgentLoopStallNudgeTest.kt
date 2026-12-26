package dev.sophi.core.agent

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

private const val NUDGE = "You stopped without answering or calling a tool. Continue the task with your next tool call, " +
    "or tell the user what is blocking you."

class AgentLoopStallNudgeTest : FunSpec({
    val ok = object : Tool {
        override val name = "ok"; override val description = ""; override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "fine"
    }
    val call: Flow<StreamEvent> = flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "ok", "{}"))))
    val empty: Flow<StreamEvent> = flowOf(StreamEvent.Reasoning("hmm"), StreamEvent.Finish("stop"))
    val text: Flow<StreamEvent> = flowOf(StreamEvent.Content("all done"))

    fun run(rounds: List<Flow<StreamEvent>>, captured: MutableList<CompletionRequest> = mutableListOf()): AgentSession {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } answers { captured.add(firstArg()); rounds[captured.size - 1] }
        val loop = AgentLoop(provider, ToolRegistry().register(ok), mockk<SessionManager>(relaxed = true),
            loopGuard = LoopGuardPolicy.NEVER_CONTINUE, contextWindowTokens = 100_000)
        val session = AgentSession("s")
        kotlinx.coroutines.runBlocking { loop.streamTurn(session, "go", AgentConfig(model = "m")) {} }
        return session
    }

    fun stop(s: AgentSession) = s.branch().last().metadata["stopReason"]

    test("one empty reply after a tool round gets the nudge") {
        val captured = mutableListOf<CompletionRequest>()
        val s = run(listOf(call, empty, text), captured)
        captured.size shouldBe 3
        captured[2].messages.last { it.role == MessageRole.USER }.content shouldBe NUDGE
        captured[2].messages.none { it.role == MessageRole.ASSISTANT && it.content.isBlank() && it.toolCalls.isNullOrEmpty() } shouldBe true
        s.branch().last().content shouldBe "all done"
    }

    test("a second empty reply ends the turn") {
        stop(run(listOf(call, empty, empty))) shouldBe TurnStopReason.EmptyResponse.name
    }

    test("empty on round 0 still ends at once") {
        val captured = mutableListOf<CompletionRequest>()
        stop(run(listOf(empty), captured)) shouldBe TurnStopReason.EmptyResponse.name
        captured.size shouldBe 1
    }

    test("finish reason length still ends at once") {
        val length = flowOf(StreamEvent.Reasoning("hmm"), StreamEvent.Finish("length"))
        val captured = mutableListOf<CompletionRequest>()
        stop(run(listOf(call, length), captured)) shouldBe TurnStopReason.OutputTruncated.name
        captured.size shouldBe 2
    }
})
