package dev.sophi.web

import dev.sophi.sdk.ExperimentalSophiApi
import dev.sophi.sdk.openai.OPENAI_SESSION_HEADER
import dev.sophi.sdk.openai.OpenAiApi
import dev.sophi.sdk.openai.OpenAiError
import dev.sophi.sdk.openai.OpenAiToken
import kotlinx.coroutines.runBlocking
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import java.nio.file.Path
import java.security.MessageDigest

/**
 * OpenAI-compatible `/v1/models` and `/v1/chat/completions` over [OpenAiApi], for Open WebUI, Raycast, editors and
 * OpenAI SDKs. Every route needs the local token (`sophi.openai.token-file`, default `~/.sophi/openai-token`,
 * made on first start) as `Authorization: Bearer …`.
 */
@OptIn(ExperimentalSophiApi::class)
@RestController
@RequestMapping("/v1")
class OpenAiController(
    private val api: OpenAiApi,
    @Value("\${sophi.openai.token-file:}") tokenFile: String,
) {
    private val tokenPath = tokenFile.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: OpenAiToken.DEFAULT_PATH
    private val token = OpenAiToken.loadOrCreate(tokenPath)

    private fun refused(auth: String?): ResponseEntity<Any>? {
        val sent = auth?.removePrefix("Bearer ")?.trim().orEmpty()
        if (MessageDigest.isEqual(sent.toByteArray(), token.toByteArray())) return null
        return error(OpenAiError(401, "Missing or wrong API key: send the token from $tokenPath as a Bearer token", "invalid_request_error", "invalid_api_key"))
    }

    private fun error(e: OpenAiError): ResponseEntity<Any> =
        ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_JSON).body(e.json())

    @GetMapping("/models")
    fun models(@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) auth: String?): ResponseEntity<Any> =
        refused(auth) ?: ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(api.models())

    @PostMapping("/chat/completions")
    fun chat(
        @RequestHeader(HttpHeaders.AUTHORIZATION, required = false) auth: String?,
        @RequestHeader(OPENAI_SESSION_HEADER, required = false) sessionId: String?,
        @RequestBody body: String,
    ): ResponseEntity<Any> {
        refused(auth)?.let { return it }
        // ponytail: one servlet thread per running turn; move to async if many clients chat at once.
        val chat = try { runBlocking { api.start(body, sessionId) } } catch (e: OpenAiError) { return error(e) }
        val ok = ResponseEntity.ok().header(OPENAI_SESSION_HEADER, chat.sessionId)
        if (!chat.stream) return try {
            ok.contentType(MediaType.APPLICATION_JSON).body(runBlocking { chat.complete() })
        } catch (e: OpenAiError) { error(e) }
        return ok.contentType(MediaType.TEXT_EVENT_STREAM).header(HttpHeaders.CACHE_CONTROL, "no-cache")
            .body(StreamingResponseBody { out -> runBlocking { chat.stream { out.write(it.toByteArray()); out.flush() } } })
    }
}
