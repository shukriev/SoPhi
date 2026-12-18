package dev.sophi.sdk

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries

class StructuredCallTest : FunSpec({
    val schema = """{"type":"object","required":["score"],"properties":{"score":{"type":"integer"}}}"""
    val records = mutableListOf<StructuredCallRecord>()
    fun call(provider: ScriptedProvider) = StructuredCall(provider, "m", { records += it })

    beforeTest { records.clear() }

    test("valid first answer returns it, 1 attempt, audit valid=true") {
        val p = ScriptedProvider("""{"score":3}""")
        runBlocking { call(p).call("sys", "usr", schema) } shouldBe """{"score":3}"""
        p.requests.size shouldBe 1
        p.requests[0].systemPrompt shouldBe "sys"
        records.single().let { it.attempts shouldBe 1; it.valid shouldBe true; it.model shouldBe "m" }
    }

    test("invalid then valid retries once with the validator error in the 2nd user message") {
        val p = ScriptedProvider("""{"score":"x"}""", """{"score":4}""")
        runBlocking { call(p).call("sys", "usr", schema) } shouldBe """{"score":4}"""
        p.requests.size shouldBe 2
        val last = p.requests[1].messages.last()
        last.role shouldBe MessageRole.USER
        last.content shouldContain "did not match the JSON schema"
        last.content shouldContain "score"
        last.content shouldContain "Answer again with JSON only."
        records.single().attempts shouldBe 2
        records.single().valid shouldBe true
    }

    test("invalid twice throws with the last output; audit valid=false, attempts=2") {
        val p = ScriptedProvider("""{"score":"x"}""", """{"nope":1}""")
        val e = shouldThrow<StructuredOutputException> { runBlocking { call(p).call("s", "u", schema) } }
        e.lastOutput shouldBe """{"nope":1}"""
        records.single().attempts shouldBe 2
        records.single().valid shouldBe false
    }

    test("strips a markdown code fence before validating") {
        val p = ScriptedProvider("```json\n{\"score\":5}\n```")
        runBlocking { call(p).call("s", "u", schema) } shouldBe """{"score":5}"""
    }

    test("unparseable JSON counts as an invalid attempt") {
        val p = ScriptedProvider("not json", """{"score":1}""")
        runBlocking { call(p).call("s", "u", schema) } shouldBe """{"score":1}"""
        p.requests.size shouldBe 2
    }

    test("non-text responses are invalid attempts: no empty assistant message, lastOutput is the last answer") {
        val replies = ArrayDeque<LLMResponse>(
            listOf(LLMResponse.Error("boom"), LLMResponse.ToolUse(emptyList(), TokenUsage(0, 0))),
        )
        val requests = mutableListOf<CompletionRequest>()
        val p = object : LLMProvider {
            override val name = "fake"
            override suspend fun complete(request: CompletionRequest): LLMResponse {
                requests += request
                return replies.removeFirst()
            }
            override fun stream(request: CompletionRequest): Flow<StreamEvent> = emptyFlow()
        }
        val e = shouldThrow<StructuredOutputException> { runBlocking { StructuredCall(p, "m").call("s", "u", schema) } }
        e.lastOutput shouldBe ""
        requests[1].messages.map { it.role } shouldBe listOf(MessageRole.USER, MessageRole.USER)
    }

    test("invalid JSON message carries line and column only, never model text") {
        val p = ScriptedProvider("SECRETTOKEN {", "SECRETTOKEN {")
        val e = shouldThrow<StructuredOutputException> { runBlocking { call(p).call("s", "u", schema) } }
        e.message!!.contains("SECRETTOKEN") shouldBe false
        e.message!! shouldContain "not valid JSON (line 1, column"
        p.requests[1].messages.last().content.contains("SECRETTOKEN") shouldBe false
    }

    test("a provider error names its type, not its message, in the exception") {
        val p = object : LLMProvider {
            override val name = "fake"
            override suspend fun complete(request: CompletionRequest): LLMResponse =
                LLMResponse.Error("secret detail", java.net.ConnectException("refused"))
            override fun stream(request: CompletionRequest): Flow<StreamEvent> = emptyFlow()
        }
        val e = shouldThrow<StructuredOutputException> { runBlocking { StructuredCall(p, "m").call("s", "u", schema) } }
        e.message!! shouldContain "ConnectException"
        e.message!!.contains("secret detail") shouldBe false
    }

    test("Java callers can omit the defaulted constructor parameters") {
        StructuredCall::class.java.getConstructor(LLMProvider::class.java, String::class.java).newInstance(ScriptedProvider(), "m")
    }

    test("audit record has exactly the six metadata fields, no text") {
        StructuredCallRecord::class.java.declaredFields.filter { !it.isSynthetic }.map { it.name }.toSet() shouldBe
            setOf("model", "inputTokens", "outputTokens", "latencyMs", "attempts", "valid")
    }

    test("no files are written") {
        val home = createTempDirectory("sc-home")
        val old = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        try {
            runBlocking { call(ScriptedProvider("""{"score":3}""")).call("s", "u", schema) }
        } finally {
            System.setProperty("user.home", old)
        }
        home.listDirectoryEntries().size shouldBe 0
        home.toFile().deleteRecursively()
    }
})
