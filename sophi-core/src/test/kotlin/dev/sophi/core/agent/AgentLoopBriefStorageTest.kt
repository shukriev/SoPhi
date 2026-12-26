package dev.sophi.core.agent

import dev.sophi.ai.api.ImageRef
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.brief.BRIEF_KEY
import dev.sophi.core.brief.TaskBrief
import dev.sophi.core.brief.toJson
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionManager
import dev.sophi.core.session.images
import dev.sophi.core.tools.ToolRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf

class AgentLoopBriefStorageTest : FunSpec({
    val config = AgentConfig(model = "test-model", systemPrompt = "You are helpful.")
    val json = TaskBrief(kind = "task", goal = "book").toJson()

    fun loop(empty: Boolean): AgentLoop {
        val provider = mockk<LLMProvider>()
        val sm = mockk<SessionManager>()
        every { provider.stream(any()) } answers {
            if (empty) flowOf(StreamEvent.Reasoning("hmm")) else LLMResponse.Text("ok", TokenUsage(1, 1)).toStreamFlow()
        }
        every { sm.save(any()) } just Runs
        return AgentLoop(provider, ToolRegistry(), sm, contextWindowTokens = 100_000)
    }

    test("userMetadata lands on the saved user entry, images kept") {
        val shot = ImageRef("/tmp/sophi-test-shot.png")
        val s = loop(false).turn(AgentSession(id = "s"), "go", config, images = listOf(shot), userMetadata = mapOf(BRIEF_KEY to json))
        val user = s.branch().first { it.role == EntryRole.USER }
        user.metadata[BRIEF_KEY] shouldBe json
        user.images() shouldBe listOf(shot)
    }

    test("finishEarly paths keep userMetadata") {
        val s = loop(true).turn(AgentSession(id = "s"), "go", config, userMetadata = mapOf(BRIEF_KEY to json))
        s.branch().last().metadata["stopReason"] shouldBe TurnStopReason.EmptyResponse.name
        s.branch().first { it.role == EntryRole.USER }.metadata[BRIEF_KEY] shouldBe json
    }
})
