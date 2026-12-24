package dev.sophi.ai.providers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

private val mapper = ObjectMapper()

enum class LocalServerKind(val defaultPort: Int) { LLAMA_CPP(8080), LM_STUDIO(1234), OLLAMA(11434) }

/** A reachable OpenAI-compatible server. [kind] is null when the user supplied the URL. */
data class LocalServer(val kind: LocalServerKind?, val baseUrl: String, val models: List<String>)

const val NO_LOCAL_SERVER_MESSAGE: String =
    "No local model server found on :8080 (llama.cpp), :1234 (LM Studio) or :11434 (Ollama). " +
        "Start one (e.g. `OLLAMA_CONTEXT_LENGTH=16384 ollama serve` then `ollama pull qwen3:8b`, or `sophi setup local`), pass --base-url, " +
        "or use --provider claude --model <name> with ANTHROPIC_API_KEY set.\n" +
        "Run `sophi setup add` to set one up."

fun defaultLocalCandidates(host: String = "127.0.0.1"): List<Pair<LocalServerKind, String>> =
    LocalServerKind.entries.map { it to "http://$host:${it.defaultPort}/v1" }

/** False for embedding models, which servers list alongside chat models; never chat with one. */
fun isChatModel(id: String): Boolean = "embed" !in id.lowercase()

/**
 * First candidate whose `GET {baseUrl}/models` answers 200 with a `data` array, else null. A discovered
 * server (non-null kind) listing no chat model is passed over for a later one, but still returned if none has one.
 */
fun discoverLocalServer(
    candidates: List<Pair<LocalServerKind?, String>> = defaultLocalCandidates(),
    probeTimeout: Duration = Duration.ofMillis(500),
): LocalServer? {
    val http = HttpClient.newBuilder().connectTimeout(probeTimeout).build()
    var noChatModel: LocalServer? = null
    for ((kind, baseUrl) in candidates) {
        try {
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/models")).timeout(probeTimeout).GET().build()
            val res = http.send(req, HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() != 200) continue
            val data = mapper.readTree(res.body())?.get("data")?.takeIf { it.isArray } ?: continue
            val server = LocalServer(kind, baseUrl, data.mapNotNull { it.get("id")?.asText() })
            if (kind == null || server.models.any(::isChatModel)) return server
            noChatModel = noChatModel ?: server
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (_: Exception) { /* not listening, or not an OpenAI-compatible server */ }
    }
    return noChatModel
}

/** What `GET {baseUrl}/models` said. */
sealed interface ModelList {
    data class Models(val ids: List<String>) : ModelList
    object Refused : ModelList
    data class Unreachable(val reason: String) : ModelList
}

/** The chat models [baseUrl] lists; [token] goes as a bearer only when non-null. 401/403 is [ModelList.Refused]. */
fun fetchModels(baseUrl: String, token: String?, timeout: Duration = Duration.ofSeconds(5)): ModelList = try {
    val req = HttpRequest.newBuilder(URI.create("${baseUrl.trimEnd('/')}/models")).timeout(timeout).GET()
    if (token != null) req.header("Authorization", "Bearer $token")
    val res = HttpClient.newBuilder().connectTimeout(timeout).build().send(req.build(), HttpResponse.BodyHandlers.ofString())
    val data = if (res.statusCode() == 200) runCatching { mapper.readTree(res.body())?.get("data") }.getOrNull()?.takeIf { it.isArray } else null
    when {
        res.statusCode() == 401 || res.statusCode() == 403 -> ModelList.Refused
        data == null -> ModelList.Unreachable("it answered ${res.statusCode()} without a model list")
        else -> ModelList.Models(data.mapNotNull { it.get("id")?.asText() }.filter(::isChatModel))
    }
} catch (e: InterruptedException) {
    Thread.currentThread().interrupt()
    ModelList.Unreachable("interrupted")
} catch (e: Exception) {
    ModelList.Unreachable(e.message ?: e.javaClass.simpleName)
}

/**
 * Chat models [server] has in memory now. `/v1/models` lists every downloaded (LM Studio, with JIT loading)
 * or pulled (Ollama) model, so its first id may be one that takes minutes to load. Empty when unknown.
 */
fun loadedChatModels(server: LocalServer, timeout: Duration = Duration.ofSeconds(2)): List<String> {
    val root = server.baseUrl.removeSuffix("/v1")
    val http = HttpClient.newBuilder().connectTimeout(timeout).build()
    fun get(path: String): JsonNode? = try {
        val res = http.send(HttpRequest.newBuilder(URI.create(root + path)).timeout(timeout).GET().build(), HttpResponse.BodyHandlers.ofString())
        if (res.statusCode() == 200) mapper.readTree(res.body()) else null
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Exception) { null }
    fun lmStudio() = get("/api/v0/models")?.path("data")
        ?.filter { it.path("state").asText() == "loaded" && it.path("type").asText() in setOf("llm", "vlm") }
        ?.map { it.path("id").asText() }.orEmpty()
    fun ollama() = get("/api/ps")?.path("models")?.map { it.path("name").asText() }.orEmpty()
    val ids = when (server.kind) {
        LocalServerKind.LM_STUDIO -> lmStudio()
        LocalServerKind.OLLAMA -> ollama()
        LocalServerKind.LLAMA_CPP -> emptyList() // serves the one model it was started with
        null -> lmStudio().ifEmpty { ollama() }
    }
    return ids.filter { it.isNotBlank() && isChatModel(it) }
}

/** Ollama serves 4096 tokens unless num_ctx is set, far below what an agent session needs. */
const val OLLAMA_DEFAULT_CTX = 4096

data class ContextWindow(val tokens: Int, val warning: String? = null)

/**
 * The context window [server] actually loaded [model] with (not the model's trained maximum), or null
 * when it can't be read. With an unknown [LocalServer.kind], tries llama.cpp, LM Studio, then Ollama.
 */
fun detectContextWindow(server: LocalServer, model: String, timeout: Duration = Duration.ofSeconds(2)): ContextWindow? {
    val root = server.baseUrl.removeSuffix("/v1")
    val http = HttpClient.newBuilder().connectTimeout(timeout).build()
    fun call(path: String, body: String? = null): JsonNode? {
        val b = HttpRequest.newBuilder(URI.create(root + path)).timeout(timeout)
        val req = if (body == null) b.GET() else b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return if (res.statusCode() == 200) mapper.readTree(res.body()) else null
    }
    fun JsonNode?.window() = this?.takeIf { it.canConvertToInt() && it.asInt() > 0 }?.let { ContextWindow(it.asInt()) }
    fun llamaCpp() = call("/props")?.let { it.get("n_ctx") ?: it.path("default_generation_settings").get("n_ctx") }.window()
    fun lmStudio() = call("/api/v0/models")?.path("data")?.firstOrNull { it.path("id").asText() == model }
        ?.get("loaded_context_length").window()
    fun ollama(): ContextWindow? {
        val show = call("/api/show", mapper.writeValueAsString(mapOf("model" to model))) ?: return null
        // Other servers may answer any path with 200 (LM Studio does); only Ollama's shape means "default window".
        if (!show.has("modelfile") && !show.has("model_info")) return null
        val numCtx = Regex("""(?m)^\s*num_ctx\s+(\d+)""").find(show.path("parameters").asText())?.groupValues?.get(1)?.toIntOrNull()
        return if (numCtx != null) ContextWindow(numCtx) else ContextWindow(
            OLLAMA_DEFAULT_CTX,
            "Ollama is running $model with its default 4096-token window, too small for SoPhi's tool definitions alone " +
                "(about 5K tokens), so Ollama will cut the prompt. Restart it with `OLLAMA_CONTEXT_LENGTH=16384 ollama serve`.",
        )
    }
    val probes = when (server.kind) {
        LocalServerKind.LLAMA_CPP -> listOf(::llamaCpp)
        LocalServerKind.LM_STUDIO -> listOf(::lmStudio)
        LocalServerKind.OLLAMA -> listOf(::ollama)
        null -> listOf(::llamaCpp, ::lmStudio, ::ollama)
    }
    for (probe in probes) {
        try {
            probe()?.let { return it }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (_: Exception) { /* not listening, or an unexpected shape: try the next */ }
    }
    return null
}
