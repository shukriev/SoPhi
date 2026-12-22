package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.session.SessionIdContext
import dev.sophi.core.tools.Tool
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

class RuntimeTurnSessionIdTest : FunSpec({
    test("a tool knows its session even when the caller didn't set SessionIdContext (rpc mode)") {
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "who", "{}")))),
            flowOf(StreamEvent.Content("done")),
        )
        var seen: String? = "unset"
        val runtime = RuntimeBuilder().apply {
            this.provider = provider
            sessionsDir = tempdir().toPath()
            model = "test-model"
        }.contextWindowTokens(100_000).tool(object : Tool {
            override val name = "who"
            override val description = "session id"
            override val parametersJson = """{"type":"object","properties":{}}"""
            override suspend fun execute(argumentsJson: String): String {
                seen = currentCoroutineContext()[SessionIdContext]?.sessionId
                return "ok"
            }
        }).confirmationPolicy(dev.sophi.core.tools.ConfirmationPolicy.ALLOW_ALL).build()
        val id = runBlocking { runtime.newSession() }
        runBlocking { runtime.turn(id, "go") }
        seen shouldBe id
    }
})
