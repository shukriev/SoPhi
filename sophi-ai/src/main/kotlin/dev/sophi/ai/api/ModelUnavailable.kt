package dev.sophi.ai.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** A model request that can't be sent: no model server was reachable when the host started ([message] says why). */
class ModelUnavailableException(message: String) : RuntimeException(message)

/** Stands in for a model server that isn't there, so model-free work (checks, watches) still runs; every call throws. */
class UnavailableProvider(private val reason: String) : LLMProvider {
    override val name = "unavailable"
    override suspend fun complete(request: CompletionRequest): LLMResponse = throw ModelUnavailableException(reason)
    override fun stream(request: CompletionRequest): Flow<StreamEvent> = flow { throw ModelUnavailableException(reason) }
}
