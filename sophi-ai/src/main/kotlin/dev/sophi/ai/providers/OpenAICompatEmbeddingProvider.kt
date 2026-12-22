package dev.sophi.ai.providers

import dev.sophi.ai.api.EmbeddingProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Serializable
private data class EmbeddingRequestBody(val model: String, val input: List<String>)

@Serializable
private data class EmbeddingDatum(val index: Int, val embedding: List<Float>)

@Serializable
private data class EmbeddingResponseBody(val data: List<EmbeddingDatum> = emptyList())

private val json = Json { ignoreUnknownKeys = true }

internal fun buildEmbeddingRequestBody(model: String, texts: List<String>): String =
    json.encodeToString(EmbeddingRequestBody.serializer(), EmbeddingRequestBody(model, texts))

internal fun parseEmbeddingResponse(body: String): List<FloatArray> {
    val parsed = runCatching { json.decodeFromString(EmbeddingResponseBody.serializer(), body) }
        .getOrElse { throw IllegalStateException("Malformed embeddings response: ${it.message}") }
    check(parsed.data.isNotEmpty()) { "Malformed embeddings response: no data array" }
    return parsed.data.sortedBy { it.index }.map { it.embedding.toFloatArray() }
}

/**
 * Embeddings via the OpenAI-compatible POST /v1/embeddings endpoint — works for OpenAI,
 * Ollama (http://localhost:11434/v1), and vLLM. [apiKey] = null omits the Authorization
 * header, which is what local servers expect.
 */
class OpenAICompatEmbeddingProvider(
    private val baseUrl: String,
    private val apiKey: String?,
    private val model: String,
    override val dimensions: Int,
    requestTimeout: Duration
) : EmbeddingProvider {
    // Forced to HTTP/1.1: java.net.http.HttpClient defaults to preferring HTTP/2, attempting a
    // cleartext (h2c) upgrade even over plain http://. Some HTTP/1.1-only servers (e.g. uvicorn,
    // which vLLM's OpenAI-compatible server runs on) don't handle that upgrade attempt cleanly,
    // and the request can arrive with an empty body — surfacing as a generic Pydantic "body:
    // field required" 400 with no indication the body was ever the problem. The chat-completions
    // path doesn't hit this because it goes through OkHttp (via the openai-java SDK), not this
    // client. HTTP/1.1 is what curl uses by default too, and is universally supported.
    private val httpClient: HttpClient =
        HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(requestTimeout).build()
    private val timeout = requestTimeout

    override suspend fun embed(texts: List<String>): List<FloatArray> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl.trimEnd('/') + "/embeddings"))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .apply { if (apiKey != null) header("Authorization", "Bearer $apiKey") }
            .POST(HttpRequest.BodyPublishers.ofString(buildEmbeddingRequestBody(model, texts)))
            .build()
        val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) {
            "Embeddings request failed: HTTP ${response.statusCode()} ${response.body().take(200)}"
        }
        val vectors = parseEmbeddingResponse(response.body())
        check(vectors.size == texts.size) { "Expected ${texts.size} embeddings, got ${vectors.size}" }
        vectors.forEach { check(it.size == dimensions) { "Expected $dimensions dims, got ${it.size}" } }
        vectors
    }
}

fun buildOpenAiCompatEmbeddingProvider(
    baseUrl: String,
    apiKey: String?,
    model: String,
    dimensions: Int = 1536,
    requestTimeout: Duration = Duration.ofSeconds(30)
): EmbeddingProvider = OpenAICompatEmbeddingProvider(baseUrl, apiKey, model, dimensions, requestTimeout)

/** The vector length [model] at [baseUrl] returns for one short text (no API key), or null on any failure. */
fun probeEmbeddingDimensions(baseUrl: String, model: String, timeout: Duration): Int? = try {
    val request = HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + "/embeddings")).timeout(timeout)
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(buildEmbeddingRequestBody(model, listOf("ping")))).build()
    val response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(timeout).build()
        .send(request, HttpResponse.BodyHandlers.ofString())
    if (response.statusCode() !in 200..299) null else parseEmbeddingResponse(response.body()).singleOrNull()?.size?.takeIf { it > 0 }
} catch (e: InterruptedException) { Thread.currentThread().interrupt(); null } catch (e: Exception) { null }
