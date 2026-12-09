package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.concurrent.CountDownLatch

/** Fake providers for SophiJavaTest: Java cannot build a Flow or a suspend function. */
object JavaFakes {
    /** Answers every request with [text]. */
    @JvmStatic fun replying(text: String): LLMProvider = object : LLMProvider {
        override val name = "fake"
        override suspend fun complete(request: CompletionRequest) = LLMResponse.Text(text, TokenUsage(1, 1))
        override fun stream(request: CompletionRequest) = LLMResponse.Text(text, TokenUsage(1, 1)).toStreamFlow()
    }

    /** Counts [started] down when a request arrives, then never answers until cancelled. */
    @JvmStatic fun hanging(started: CountDownLatch): LLMProvider = object : LLMProvider {
        override val name = "fake"
        override suspend fun complete(request: CompletionRequest): LLMResponse { started.countDown(); awaitCancellation() }
        override fun stream(request: CompletionRequest): Flow<StreamEvent> = flow { started.countDown(); awaitCancellation() }
    }
}
