package dev.sophi.schedule.tools

import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import dev.sophi.schedule.model.Threshold
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

const val CHECK_PROBE = "check_probe"
const val EVIDENCE_CAP = 2_048
private const val CONTAINS_CAP = 1_048_576

fun defaultProbeClient(): HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()

/** Probes an HTTP URL or scans a log file, no model call. Returns a [CheckReading] as JSON, or "Error: ..." when it can't probe. */
class CheckProbeTool(
    private val http: HttpClient = defaultProbeClient(),
    private val requestTimeout: Duration = Duration.ofSeconds(30),
) : Tool {
    override val name = CHECK_PROBE
    override val description = "Internal: probe an HTTP URL or count matching lines in a log file for a check task."
    override val parametersJson = """
        {"type":"object","properties":{"kind":{"type":"string","enum":["http","log"]},"url":{"type":"string"},"max_latency_ms":{"type":"integer"},"contains":{"type":"string"},"file":{"type":"string"},"pattern":{"type":"string"},"last_lines":{"type":"integer"},"alert_when":{"type":"string"}},"required":["kind"]}
    """.trimIndent()
    override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE
    override fun effects(argumentsJson: String) = emptySet<dev.sophi.core.tools.EffectKind>()

    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? =
        args(argumentsJson)?.let { a -> (a.str("url") ?: a.str("file"))?.let { listOf(PermissionSubject(it)) } }

    override suspend fun execute(argumentsJson: String): String {
        val a = args(argumentsJson) ?: return "Error: arguments must be a JSON object"
        val threshold = a.str("alert_when")?.let { Threshold.parse(it) ?: return "Error: alert_when must look like \"> 90\"" }
        return try {
            Json.encodeToString(
                when (a.str("kind")) {
                    "http" -> httpProbe(a, threshold)
                    "log" -> logProbe(a, threshold)
                    else -> return "Error: kind must be http or log"
                },
            )
        } catch (e: ProbeError) {
            "Error: ${e.message}"
        }
    }

    private class ProbeError(m: String) : Exception(m)

    private fun args(json: String): JsonObject? = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.contentOrNull

    private fun httpProbe(a: JsonObject, threshold: Threshold?): CheckReading {
        val url = a.str("url") ?: throw ProbeError("url is required")
        val maxMs = a["max_latency_ms"]?.jsonPrimitive?.longOrNull ?: 2_000L
        val contains = a.str("contains")
        val request = try { HttpRequest.newBuilder(URI.create(url)).timeout(requestTimeout).GET().build() } catch (e: IllegalArgumentException) { throw ProbeError("bad url: $url") }
        val start = System.nanoTime()
        fun bad(d: String) = CheckReading(CheckState.BAD, null, d)
        val deadline = start + requestTimeout.toNanos()
        val response = try { http.send(request, HttpResponse.BodyHandlers.ofInputStream()) }
        catch (_: ConnectException) { return bad("connection refused") }
        catch (_: HttpTimeoutException) { return bad("timeout") }
        catch (e: java.io.IOException) { return bad("request failed: ${e.javaClass.simpleName}") }
        val body = response.body()
        val text = try { readBody(body, contains, deadline) } catch (_: TimeoutException) { return bad("timeout") } finally { runCatching { body.close() } }
        val ms = (System.nanoTime() - start) / 1_000_000
        val status = response.statusCode()
        val problem = when {
            status !in 200..299 -> "(expected 2xx)"
            ms > maxMs -> "(max ${maxMs}ms)"
            contains != null && !text.contains(contains) -> "(missing \"$contains\")"
            threshold?.breached(ms.toDouble()) == true -> "(breached ${threshold.op} ${threshold.value})"
            else -> null
        }
        return CheckReading(
            if (problem == null) CheckState.OK else CheckState.BAD, ms.toDouble(),
            "HTTP $status in ${ms}ms" + (problem?.let { " $it" } ?: ""), evidence = text.take(EVIDENCE_CAP).ifEmpty { null },
        )
    }

    /** Reads up to the evidence cap, or with [contains] until it is found or 1 MB (ponytail: a match past 1 MB reads as missing). Bounded by [deadline] even when the body stalls. */
    private fun readBody(body: InputStream, contains: String?, deadline: Long): String {
        val limit = if (contains == null) EVIDENCE_CAP else CONTAINS_CAP
        val read = CompletableFuture.supplyAsync {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8_192)
            while (out.size() < limit) {
                val n = body.read(buf, 0, minOf(buf.size, limit - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
                if (contains != null && out.toString(Charsets.UTF_8).contains(contains)) break
            }
            out.toString(Charsets.UTF_8)
        }
        try {
            return read.get(maxOf(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        } catch (e: TimeoutException) {
            runCatching { body.close() }; throw e
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }

    private fun logProbe(a: JsonObject, threshold: Threshold?): CheckReading {
        val file = a.str("file") ?: throw ProbeError("file is required")
        val pattern = a.str("pattern") ?: throw ProbeError("pattern is required")
        val last = (a["last_lines"]?.jsonPrimitive?.intOrNull ?: 1_000).coerceAtLeast(1)
        val re = try { Regex(pattern) } catch (e: Exception) { throw ProbeError("bad pattern: ${e.message?.lineSequence()?.first()}") }
        val lines = try { tail(java.io.File(file), last) } catch (e: java.io.IOException) { throw ProbeError("cannot read $file: ${e.message}") }
        val hits = lines.filter { re.containsMatchIn(it) }
        val t = threshold ?: Threshold(">", 0.0)
        val n = hits.size.toDouble()
        return CheckReading(
            if (t.breached(n)) CheckState.BAD else CheckState.OK, n,
            "${hits.size} of the last ${lines.size} lines match $pattern",
            evidence = hits.joinToString("\n").take(EVIDENCE_CAP).ifEmpty { null },
        )
    }

    /** The last [n] lines, read backwards in 64 KB chunks; malformed bytes are replaced, an empty file gives none. */
    private fun tail(f: java.io.File, n: Int): List<String> = RandomAccessFile(f, "r").use { raf ->
        var pos = raf.length()
        var bytes = ByteArray(0)
        var newlines = 0
        while (pos > 0 && newlines <= n) {
            val size = minOf(65_536L, pos).toInt()
            pos -= size
            val chunk = ByteArray(size).also { raf.seek(pos); raf.readFully(it) }
            newlines += chunk.count { it == '\n'.code.toByte() }
            bytes = chunk + bytes
        }
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
        val all = decoder.decode(ByteBuffer.wrap(bytes)).toString().lines().dropLastWhile { it.isEmpty() }
        (if (pos > 0) all.drop(1) else all).takeLast(n)
    }
}
