package dev.sophi.sdk.openai

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.sdk.ExperimentalSophiApi
import dev.sophi.sdk.RuntimeBuilder
import dev.sophi.sdk.SophiRuntime
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.path.writeText

@OptIn(ExperimentalSophiApi::class)
class OpenAiApiTest : FunSpec({
    lateinit var requests: MutableList<CompletionRequest>
    lateinit var replies: ArrayDeque<Flow<StreamEvent>>

    var briefJudgments = 0
    fun runtime(): SophiRuntime {
        briefJudgments = 0
        requests = mutableListOf()
        replies = ArrayDeque()
        val provider = mockk<LLMProvider>(relaxed = true)
        io.mockk.coEvery { provider.complete(any()) } answers { briefJudgments++; dev.sophi.ai.api.LLMResponse.Text("""{"kind":"chat"}""", usage = dev.sophi.ai.api.TokenUsage(0, 0)) }
        every { provider.stream(capture(requests)) } answers { replies.removeFirstOrNull() ?: flowOf(StreamEvent.Content("ok")) }
        val agents = tempdir().toPath()
        agents.resolve("reader.md").writeText("---\nname: reader\ndescription: reads files\nallowedTools: [read_file, write_file]\n---\nYou only read.")
        return RuntimeBuilder().apply {
            this.provider = provider
            sessionsDir = tempdir().toPath()
            model = "base-model"
            systemPrompt = "You are SoPhi."
            taskBrief()
        }.contextWindowTokens(100_000).builtinTools(root = tempdir().toPath()).agentsDir(agents).build()
    }

    fun chatBody(model: String, vararg messages: Pair<String, String>, stream: Boolean = false) =
        """{"model":"$model","stream":$stream,"messages":[${messages.joinToString(",") { (r, c) -> """{"role":"$r","content":${kotlinx.serialization.json.JsonPrimitive(c)}}""" }}]}"""

    test("models lists the default agent and every agent definition") {
        val api = OpenAiApi(runtime())
        val ids = Json.parseToJsonElement(api.models()).jsonObject["data"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        ids shouldContainExactly listOf("sophi", "reader")
    }

    test("an unknown model is a 404 model_not_found in OpenAI's error shape") {
        val e = shouldThrow<OpenAiError> { OpenAiApi(runtime()).start(chatBody("nope", "user" to "hi"), null) }
        e.status shouldBe 404
        e.json() shouldContain "\"code\":\"model_not_found\""
    }

    test("non-streaming chat returns a chat.completion with the reply, in a fresh session") {
        val rt = runtime()
        replies += flowOf(StreamEvent.Content("Hello there"))
        val chat = OpenAiApi(rt).start(chatBody("sophi", "user" to "hi"), null)
        val body = Json.parseToJsonElement(chat.complete()).jsonObject
        body["object"]!!.jsonPrimitive.content shouldBe "chat.completion"
        val choice = body["choices"]!!.jsonArray[0].jsonObject
        choice["message"]!!.jsonObject["content"]!!.jsonPrimitive.content shouldBe "Hello there"
        choice["finish_reason"]!!.jsonPrimitive.content shouldBe "stop"
        rt.sessionManager.load(chat.sessionId).entries.size shouldBe 2
        requests.single().systemPrompt!! shouldContain "You are SoPhi."
        briefJudgments shouldBe 0 // programs call this API, not a person: no task brief
    }

    test("a stateless request carries earlier messages as a transcript; the last user message is the request") {
        val rt = runtime()
        OpenAiApi(rt).start(chatBody("sophi", "system" to "Be brief.", "user" to "my name is Ana", "assistant" to "Hi Ana", "user" to "what is my name?"), null).complete()
        val sent = requests.single().messages.last().content
        sent shouldContain "system: Be brief."
        sent shouldContain "assistant: Hi Ana"
        sent.trimEnd().endsWith("what is my name?") shouldBe true
    }

    test("a session id continues that session and sends only the last user message") {
        val rt = runtime()
        val api = OpenAiApi(rt)
        val first = api.start(chatBody("sophi", "user" to "remember 42"), null).also { it.complete() }
        val second = api.start(chatBody("sophi", "user" to "remember 42", "assistant" to "ok", "user" to "which number?"), first.sessionId)
        second.sessionId shouldBe first.sessionId
        second.complete()
        requests.last().messages.last().content shouldBe "which number?"
        requests.last().messages.size shouldBe 3
    }

    test("the user field continues a session when there is no session header") {
        val rt = runtime()
        val api = OpenAiApi(rt)
        val first = api.start(chatBody("sophi", "user" to "remember 42"), null).also { it.complete() }
        val body = """{"model":"sophi","user":"${first.sessionId}","messages":[{"role":"user","content":"remember 42"},{"role":"assistant","content":"ok"},{"role":"user","content":"which number?"}]}"""
        val second = api.start(body, null)
        second.sessionId shouldBe first.sessionId
        second.complete()
        requests.last().messages.last().content shouldBe "which number?"
    }

    test("the session header wins over the user field") {
        val rt = runtime()
        val api = OpenAiApi(rt)
        val first = api.start(chatBody("sophi", "user" to "a"), null).also { it.complete() }
        val chat = api.start("""{"model":"sophi","user":"someone-else","messages":[{"role":"user","content":"b"}]}""", first.sessionId)
        chat.sessionId shouldBe first.sessionId
    }

    test("an unknown session id starts a fresh session") {
        val chat = OpenAiApi(runtime()).start(chatBody("sophi", "user" to "hi"), "no-such-session")
        (chat.sessionId == "no-such-session") shouldBe false
    }

    test("the last message must come from the user") {
        shouldThrow<OpenAiError> { OpenAiApi(runtime()).start(chatBody("sophi", "assistant" to "hi"), null) }.status shouldBe 400
    }

    test("an agent model runs with the definition's prompt and only its tools") {
        val rt = runtime()
        OpenAiApi(rt).start(chatBody("reader", "user" to "hi"), null).complete()
        val req = requests.single()
        req.systemPrompt!! shouldContain "You only read."
        req.systemPrompt!! shouldNotContain "You are SoPhi."
        (req.tools.map { it.name }.toSet() - "result_read") shouldBe setOf("read_file", "write_file") // result_read pages any tool's long result
    }

    test("a call that needs a yes is refused: nobody can approve it") {
        val rt = runtime()
        replies += flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "write_file", """{"path":"x.txt","content":"x"}"""))))
        replies += flowOf(StreamEvent.Content("could not write"))
        OpenAiApi(rt).start(chatBody("reader", "user" to "write x"), null).complete()
        requests[1].messages.joinToString("\n") { it.content } shouldContain "unattended"
    }

    test("streaming sends OpenAI chunks: role first, content deltas, stop, then [DONE]") {
        val rt = runtime()
        replies += flowOf(StreamEvent.Content("Hel"), StreamEvent.Content("lo"))
        val frames = mutableListOf<String>()
        OpenAiApi(rt).start(chatBody("sophi", "user" to "hi", stream = true), null).stream { frames += it }
        frames.all { it.startsWith("data: ") && it.endsWith("\n\n") } shouldBe true
        frames.last() shouldBe "data: [DONE]\n\n"
        val chunks = frames.dropLast(1).map { Json.parseToJsonElement(it.removePrefix("data: ").trim()).jsonObject }
        chunks.all { it["object"]!!.jsonPrimitive.content == "chat.completion.chunk" } shouldBe true
        val deltas = chunks.map { it["choices"]!!.jsonArray[0].jsonObject }
        deltas.first()["delta"]!!.jsonObject["role"]!!.jsonPrimitive.content shouldBe "assistant"
        deltas.mapNotNull { it["delta"]!!.jsonObject["content"]?.jsonPrimitive?.content }.joinToString("") shouldBe "Hello"
        deltas.last()["finish_reason"]!!.jsonPrimitive.content shouldBe "stop"
    }

    test("content may be an array of text parts") {
        val rt = runtime()
        OpenAiApi(rt).start("""{"model":"sophi","messages":[{"role":"user","content":[{"type":"text","text":"part one"},{"type":"text","text":"part two"}]}]}""", null).complete()
        requests.single().messages.last().content shouldBe "part one\npart two"
    }
})
