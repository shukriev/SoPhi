package dev.sophi.web

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.sdk.ExperimentalSophiApi
import dev.sophi.sdk.RuntimeBuilder
import dev.sophi.sdk.openai.OPENAI_SESSION_HEADER
import dev.sophi.sdk.openai.OpenAiApi
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import org.springframework.http.MediaType
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import java.io.ByteArrayOutputStream
import kotlin.io.path.readText

@OptIn(ExperimentalSophiApi::class)
class OpenAiControllerTest : FunSpec({
    val provider = mockk<LLMProvider>(relaxed = true)
    every { provider.stream(any()) } answers { flowOf(StreamEvent.Content("Hi from SoPhi")) }
    val runtime = RuntimeBuilder().apply {
        this.provider = provider
        sessionsDir = tempdir().toPath()
        model = "m"
    }.contextWindowTokens(100_000).build()
    val tokenFile = tempdir().toPath().resolve("openai-token")
    val controller = OpenAiController(OpenAiApi(runtime), tokenFile.toString())
    val bearer = { "Bearer " + tokenFile.readText().trim() }

    // The body an OpenAI SDK (Python/JS) sends for client.chat.completions.create(...)
    val request = """{"model":"sophi","messages":[{"role":"system","content":"Be brief."},{"role":"user","content":"hi"}],"temperature":0.7}"""

    test("the token is generated on first start, and requests without it are refused") {
        tokenFile.readText().trim().length shouldBe 43
        controller.models(null).statusCode.value() shouldBe 401
        controller.chat("Bearer nope", null, request).statusCode.value() shouldBe 401
    }

    test("streamed replies have no async timeout, so a long agent turn is not cut off at Tomcat's 30 s") {
        val yaml = org.springframework.beans.factory.config.YamlPropertiesFactoryBean()
        yaml.setResources(org.springframework.core.io.ClassPathResource("application.yml"))
        yaml.getObject()!!.getProperty("spring.mvc.async.request-timeout") shouldBe "-1"
    }

    test("GET /v1/models lists sophi") {
        val res = controller.models(bearer())
        res.statusCode.value() shouldBe 200
        (res.body as String) shouldContain "\"id\":\"sophi\""
    }

    test("POST /v1/chat/completions answers a chat.completion with the session header") {
        val res = controller.chat(bearer(), null, request)
        res.statusCode.value() shouldBe 200
        (res.body as String) shouldContain "\"object\":\"chat.completion\""
        (res.body as String) shouldContain "Hi from SoPhi"
        res.headers.getFirst(OPENAI_SESSION_HEADER) shouldNotBe null
    }

    test("stream: true answers SSE chunks ending in [DONE]") {
        val res = controller.chat(bearer(), null, request.replace("\"temperature\"", "\"stream\":true,\"temperature\""))
        res.statusCode.value() shouldBe 200
        res.headers.contentType!!.isCompatibleWith(MediaType.TEXT_EVENT_STREAM) shouldBe true
        val out = ByteArrayOutputStream()
        (res.body as StreamingResponseBody).writeTo(out)
        val text = out.toString(Charsets.UTF_8)
        text shouldContain "\"object\":\"chat.completion.chunk\""
        text.trimEnd().endsWith("data: [DONE]") shouldBe true
    }

    test("an unknown model is a 404 in OpenAI's error shape") {
        val res = controller.chat(bearer(), null, request.replace("\"sophi\"", "\"nope\""))
        res.statusCode.value() shouldBe 404
        (res.body as String) shouldContain "model_not_found"
    }
})
