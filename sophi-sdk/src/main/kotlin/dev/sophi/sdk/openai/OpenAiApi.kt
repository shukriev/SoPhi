package dev.sophi.sdk.openai

import dev.sophi.core.agent.AgentDefinition
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.tools.DenialLimit
import dev.sophi.core.tools.Unattended
import dev.sophi.sdk.ExperimentalSophiApi
import dev.sophi.sdk.SophiRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** The model name for SoPhi's own agent (the runtime's prompt and tools); every other name is an agent definition. */
public const val DEFAULT_OPENAI_MODEL: String = "sophi"

/** The header that names the SoPhi session a request continues, and that every chat reply carries. */
public const val OPENAI_SESSION_HEADER: String = "X-SoPhi-Session"

/** A request the API refuses, in OpenAI's error shape; [status] is the HTTP status. */
@ExperimentalSophiApi
public class OpenAiError(public val status: Int, message: String, public val type: String, public val code: String? = null) :
    RuntimeException(message) {
    public fun json(): String = errorJson(message ?: "", type, code)
}

internal fun errorJson(message: String, type: String, code: String? = null): String = buildJsonObject {
    putJsonObject("error") { put("message", message); put("type", type); put("param", JsonNull); put("code", code?.let(::JsonPrimitive) ?: JsonNull) }
}.toString()

/**
 * The OpenAI chat API over a [SophiRuntime], with no HTTP in it: hosts ([OpenAiServer], sophi-web) check the
 * token and move bytes. Tools run on SoPhi's side under the runtime's rules; nobody can approve a call here, so
 * turns run unattended and a call that needs a yes is refused (the third refusal ends the turn).
 */
@ExperimentalSophiApi
public class OpenAiApi(private val runtime: SophiRuntime) {
    // Two requests continuing one session would each load and save it, losing the slower one's entries.
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** [DEFAULT_OPENAI_MODEL], then every agent definition's name. */
    public fun modelIds(): List<String> = listOf(DEFAULT_OPENAI_MODEL) + runtime.agentDefinitions.map { it.name }

    public fun models(): String = buildJsonObject {
        put("object", "list")
        put("data", buildJsonArray {
            modelIds().forEach { id ->
                add(buildJsonObject { put("id", id); put("object", "model"); put("created", 0); put("owned_by", "sophi") })
            }
        })
    }.toString()

    /**
     * Checks [body] and picks the session: continued when [sessionId] (the header) or else the body's `user` field
     * names one, else a fresh one. Throws [OpenAiError].
     */
    public suspend fun start(body: String, sessionId: String?): Chat {
        val req = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: throw OpenAiError(400, "The body must be a JSON object", "invalid_request_error")
        val model = (req["model"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENAI_MODEL
        val agent = if (model == DEFAULT_OPENAI_MODEL) null else runtime.agentDefinitions.find { it.name == model }
            ?: throw OpenAiError(404, "The model '$model' does not exist. GET /v1/models lists SoPhi's agents.", "invalid_request_error", "model_not_found")
        val messages = (req["messages"] as? JsonArray)?.map { m ->
            val o = m as? JsonObject ?: throw OpenAiError(400, "Each message must be an object", "invalid_request_error")
            (o["role"] as? JsonPrimitive)?.contentOrNull.orEmpty() to textOf(o["content"])
        }.orEmpty()
        if (messages.lastOrNull()?.first != "user")
            throw OpenAiError(400, "The last message must be from the user", "invalid_request_error")
        val id = sessionId?.takeIf { it.isNotBlank() } ?: (req["user"] as? JsonPrimitive)?.contentOrNull
        val continued = id?.takeIf { it.isNotBlank() }?.let { runCatching { runtime.sessionManager.load(it) }.getOrNull() }
        val session = continued ?: runtime.sessionManager.create("openai: ${messages.last().second.take(40)}")
        val stream = (req["stream"] as? JsonPrimitive)?.booleanOrNull == true
        return Chat(session.id, session.takeIf { continued == null }, model, agent, turnInput(messages, continued != null), stream)
    }

    /** One chat request, ready to run: [sessionId] goes back to the client in [OPENAI_SESSION_HEADER]. */
    public inner class Chat internal constructor(
        public val sessionId: String,
        /** Not on disk until its turn saves it; null = continued, loaded again under the session's lock. */
        private val fresh: AgentSession?,
        private val model: String,
        private val agent: AgentDefinition?,
        private val input: String,
        /** The client asked for `stream: true`. */
        public val stream: Boolean,
    ) {
        private val id = "chatcmpl-" + UUID.randomUUID()
        private val created = System.currentTimeMillis() / 1000

        /** Runs the turn and returns the `chat.completion` JSON. Throws [OpenAiError] (500) when the turn fails. */
        public suspend fun complete(): String {
            val reply = try { run { } } catch (e: CancellationException) { throw e } catch (e: Exception) {
                throw OpenAiError(500, e.message ?: e.toString(), "server_error")
            }
            return buildJsonObject {
                head("chat.completion")
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        putJsonObject("message") { put("role", "assistant"); put("content", reply) }
                        put("finish_reason", "stop")
                    })
                })
            }.toString()
        }

        /** Runs the turn, handing [emit] each Server-Sent Events frame (`data: …\n\n`), ending with `data: [DONE]`. */
        public suspend fun stream(emit: suspend (String) -> Unit) {
            suspend fun send(delta: JsonObject, finish: String? = null) = emit("data: " + buildJsonObject {
                head("chat.completion.chunk")
                put("choices", buildJsonArray {
                    add(buildJsonObject { put("index", 0); put("delta", delta); put("finish_reason", finish?.let(::JsonPrimitive) ?: JsonNull) })
                })
            } + "\n\n")
            send(buildJsonObject { put("role", "assistant"); put("content", "") })
            try {
                run { text -> send(buildJsonObject { put("content", text) }) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                emit("data: " + errorJson(e.message ?: e.toString(), "server_error") + "\n\n")
                emit("data: [DONE]\n\n")
                return
            }
            send(buildJsonObject { }, "stop")
            emit("data: [DONE]\n\n")
        }

        private fun kotlinx.serialization.json.JsonObjectBuilder.head(kind: String) {
            put("id", id); put("object", kind); put("created", created); put("model", model)
        }

        /** The turn, unattended, under a denial limit; [onText] gets each reply token. Returns the reply. */
        private suspend fun run(onText: suspend (String) -> Unit): String = locks.computeIfAbsent(sessionId) { Mutex() }.withLock {
            val session = fresh ?: runtime.sessionManager.load(sessionId)
            val onEvent: suspend (TurnEvent) -> Unit = { if (it is TurnEvent.Token) onText(it.text) }
            var limit: DenialLimit? = null
            try {
                coroutineScope {
                    withContext(Unattended + DenialLimit(coroutineContext.job).also { limit = it }) {
                        val updated = if (agent == null) runtime.streamTurn(session, input, brief = false, onEvent = onEvent)
                            else runtime.agentTurn(session, agent, input, onEvent)
                        updated.lastReply()
                    }
                }
            } catch (e: CancellationException) {
                val why = limit?.takeIf { it.tripped }?.reason() ?: throw e
                onText(why)
                why
            }
        }
    }
}

private fun AgentSession.lastReply(): String = branch().lastOrNull { it.role == EntryRole.ASSISTANT }?.content.orEmpty()

/** A message's text: a string, or the `text` parts of an array (image parts are left out for now). */
internal fun textOf(content: JsonElement?): String = when (content) {
    is JsonPrimitive -> content.contentOrNull.orEmpty()
    is JsonArray -> content.mapNotNull { p -> p.jsonObject.takeIf { it["type"]?.jsonPrimitive?.contentOrNull == "text" }?.get("text")?.jsonPrimitive?.contentOrNull }
        .joinToString("\n")
    else -> ""
}

private val CONVERSATION_END = Regex("</\\s*conversation\\s*>", RegexOption.IGNORE_CASE)

/**
 * The turn's input for [messages] (role to text, the last one the user's). A continued session already holds the
 * history, so it gets only the last message; a fresh one gets the earlier messages as a transcript before it.
 */
internal fun turnInput(messages: List<Pair<String, String>>, continued: Boolean): String {
    val last = messages.last().second
    val earlier = messages.dropLast(1)
    if (continued || earlier.isEmpty()) return last
    val transcript = earlier.joinToString("\n\n") { (role, text) -> "$role: ${text.replace(CONVERSATION_END) { "<\\/conversation>" }}" }
    return "<conversation>\nThe conversation so far, as the client app sent it:\n\n$transcript\n</conversation>\n\n$last"
}
