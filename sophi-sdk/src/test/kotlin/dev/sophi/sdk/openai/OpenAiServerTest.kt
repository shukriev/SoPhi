package dev.sophi.sdk.openai

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.sdk.ExperimentalSophiApi
import dev.sophi.sdk.RuntimeBuilder
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.readText

@OptIn(ExperimentalSophiApi::class)
class OpenAiServerTest : FunSpec({
    val provider = mockk<LLMProvider>(relaxed = true)
    every { provider.stream(any()) } answers { flowOf(StreamEvent.Content("Hi from SoPhi")) }
    val runtime = RuntimeBuilder().apply {
        this.provider = provider
        sessionsDir = tempdir().toPath()
        model = "m"
    }.contextWindowTokens(100_000).build()
    val server = OpenAiServer(OpenAiApi(runtime), token = "t0ken", port = 0).start()
    afterSpec { server.close() }
    val http = HttpClient.newHttpClient()

    fun post(path: String, body: String, token: String? = "t0ken"): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create(server.baseUrl + path)).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json").apply { token?.let { header("Authorization", "Bearer $it") } }.build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    test("binds to 127.0.0.1 by default") {
        server.baseUrl shouldStartWith "http://127.0.0.1:"
        server.baseUrl.endsWith("/v1") shouldBe true
    }

    test("an OpenAI client request without the token is a 401") {
        val res = post("/chat/completions", """{"model":"sophi","messages":[{"role":"user","content":"hi"}]}""", token = null)
        res.statusCode() shouldBe 401
        res.body() shouldContain "invalid_api_key"
        post("/chat/completions", "{}", token = "wrong").statusCode() shouldBe 401
    }

    test("GET /v1/models answers with the token") {
        val res = http.send(
            HttpRequest.newBuilder(URI.create(server.baseUrl + "/models")).header("Authorization", "Bearer t0ken").build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        res.statusCode() shouldBe 200
        res.body() shouldContain "\"id\":\"sophi\""
    }

    test("POST /v1/chat/completions, as the OpenAI SDK sends it, returns the reply and the session header") {
        val res = post("/chat/completions", """{"model":"sophi","messages":[{"role":"user","content":"hi"}],"temperature":0.2}""")
        res.statusCode() shouldBe 200
        res.headers().firstValue("Content-Type").get() shouldContain "application/json"
        res.body() shouldContain "Hi from SoPhi"
        res.headers().firstValue(OPENAI_SESSION_HEADER).orElse(null) shouldNotBe null
    }

    test("stream: true answers text/event-stream chunks ending in [DONE]") {
        val res = post("/chat/completions", """{"model":"sophi","stream":true,"messages":[{"role":"user","content":"hi"}]}""")
        res.statusCode() shouldBe 200
        res.headers().firstValue("Content-Type").get() shouldContain "text/event-stream"
        res.body() shouldContain "chat.completion.chunk"
        res.body().trimEnd().endsWith("data: [DONE]") shouldBe true
    }

    test("an unknown model is answered in OpenAI's error shape") {
        val res = post("/chat/completions", """{"model":"nope","messages":[{"role":"user","content":"hi"}]}""")
        res.statusCode() shouldBe 404
        res.body() shouldContain "model_not_found"
    }

    test("the token is made once and then kept") {
        val file = tempdir().toPath().resolve("sub/openai-token")
        val first = OpenAiToken.loadOrCreate(file)
        first.length shouldBe 43
        OpenAiToken.loadOrCreate(file) shouldBe first
        file.readText().trim() shouldBe first
        if (file.fileSystem.supportedFileAttributeViews().contains("posix"))
            Files.getPosixFilePermissions(file) shouldBe setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    }
})
