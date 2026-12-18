package dev.sophi.sdk

import dev.sophi.core.agent.TurnEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.future
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CompletableFuture
import java.util.function.Consumer

/**
 * [SophiRuntime] for Java callers: each operation returns a [CompletableFuture]. Cancelling a turn's
 * future cancels the turn, which is saved as stopped by the user. [close] cancels running turns and
 * closes [runtime], waiting up to 5 s for them to save themselves as stopped.
 */
public class SophiJava(public val runtime: SophiRuntime) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    public fun newSession(title: String?): CompletableFuture<String> = scope.future { runtime.newSession(title) }

    public fun turn(sessionId: String, input: String): CompletableFuture<String> =
        scope.future { runtime.turn(sessionId, input) }

    /** Like [turn], handing each [TurnEvent] to [onEvent] as it happens, on a background thread. */
    public fun turn(sessionId: String, input: String, onEvent: Consumer<TurnEvent>): CompletableFuture<String> =
        scope.future { runtime.streamTurn(sessionId, input) { onEvent.accept(it) } }

    override fun close() {
        runBlocking { withTimeoutOrNull(5_000) { scope.coroutineContext.job.cancelAndJoin() } }
        runtime.close()
    }

    public companion object {
        private val structuredScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** One-shot schema-validated completion; see [StructuredCall]. Needs no runtime or session. */
        @JvmStatic public fun structured(
            call: StructuredCall, system: String, user: String, schemaJson: String,
        ): CompletableFuture<String> = structuredScope.future { call.call(system, user, schemaJson) }

        /** Builds the runtime: set the provider, model and contextWindowTokens on the builder in [configure]. */
        @JvmStatic public fun build(configure: Consumer<RuntimeBuilder>): SophiJava =
            SophiJava(RuntimeBuilder().also(configure::accept).build())
    }
}
