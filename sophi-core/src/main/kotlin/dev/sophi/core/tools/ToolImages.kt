package dev.sophi.core.tools

import dev.sophi.ai.api.ImageRef
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Where a tool puts images for the model (document_look's pages). The agent loop sets one per tool round and sends
 * what was added as one user message after the round's results: tool messages carry text only. Missing from the
 * context (mcp-serve, a bare call) or [canSee] false: the model can't take images, so a tool says so in text.
 */
class ToolImages(val canSee: Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ToolImages>
    private val images = ConcurrentLinkedQueue<ImageRef>()
    fun add(image: ImageRef) { images += image }
    fun all(): List<ImageRef> = images.toList()
}
