package dev.sophi.cli

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import kotlin.io.path.readText
import kotlin.io.path.writeText

const val RELEASES_URL = "https://api.github.com/repos/shukriev/SoPhi/releases?per_page=100"
private val TAG = Regex("""^(cli-)?v(\d+\.\d+\.\d+)$""")
private val PLAIN = Regex("""^\d+\.\d+\.\d+$""")
private val json = Json { ignoreUnknownKeys = true }

@Serializable
data class Release(val tag: String, val version: String)

@Serializable
private data class UpdateCache(val checkedAt: Long, val latest: Release? = null)

/** The highest published (not draft, not prerelease) `v*` or `cli-v*` release; null when [body] isn't a release list. */
fun latestRelease(body: String): Release? = runCatching {
    (json.parseToJsonElement(body) as? JsonArray)?.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        if (o["draft"]?.jsonPrimitive?.booleanOrNull == true || o["prerelease"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
        val tag = o["tag_name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        TAG.matchEntire(tag)?.let { Release(tag, it.groupValues[2]) }
    }?.maxWithOrNull(compareBy<Release>({ it.part(0) }, { it.part(1) }, { it.part(2) }))
}.getOrNull()

private fun Release.part(i: Int) = version.split('.')[i].toInt()

/** Only plain `X.Y.Z` on both sides compares; a dev or snapshot build is never "older". */
fun isNewer(latest: String, current: String): Boolean {
    if (!PLAIN.matches(latest) || !PLAIN.matches(current)) return false
    val a = latest.split('.').map(String::toInt)
    val b = current.split('.').map(String::toInt)
    return (0..2).firstOrNull { a[it] != b[it] }?.let { a[it] > b[it] } ?: false
}

/** Interactive starts of a released build, with the `update-check` setting on. */
fun shouldCheckForUpdates(enabled: Boolean, mode: String, interactive: Boolean, version: String): Boolean =
    enabled && mode == "interactive" && interactive && PLAIN.matches(version)

internal val HTTP: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NORMAL).build()

/** GitHub's release list, or null on any failure. Sends nothing but a generic User-Agent. */
fun fetchReleases(): String? = runCatching {
    val req = HttpRequest.newBuilder(URI.create(RELEASES_URL)).header("User-Agent", "sophi-cli").timeout(Duration.ofSeconds(5)).build()
    HTTP.send(req, HttpResponse.BodyHandlers.ofString()).takeIf { it.statusCode() == 200 }?.body()
}.getOrNull()

/** The newest release, cached for a day in [cacheFile] so a start never waits on the network. */
class UpdateCheck(
    private val cacheFile: Path = Path.of(System.getProperty("user.home"), ".sophi", "update-check.json"),
    private val fetch: () -> String? = ::fetchReleases,
    private val now: () -> Instant = Instant::now,
) {
    private fun cached(): UpdateCache? = runCatching { json.decodeFromString<UpdateCache>(cacheFile.readText()) }.getOrNull()

    /** From the cache only. */
    fun notice(current: String): String? = cached()?.latest?.takeIf { isNewer(it.version, current) }
        ?.let { paint(Role.M, "SoPhi ${it.version} is out (you have $current) · sophi update") }

    fun refreshIfStale() {
        val c = cached()
        if (c != null && now().epochSecond - c.checkedAt < 24 * 3600) return
        fetchLatest()
    }

    /** Fresh from GitHub; writes the cache, a failure too (keeping the last answer), so GitHub is asked at most once a day. Null when GitHub can't be reached or answers oddly. */
    fun fetchLatest(): Release? {
        val latest = runCatching { fetch()?.let(::latestRelease) }.getOrNull()
        runCatching {
            Files.createDirectories(cacheFile.parent)
            val part = cacheFile.resolveSibling(cacheFile.fileName.toString() + ".part")
            part.writeText(json.encodeToString(UpdateCache.serializer(), UpdateCache(now().epochSecond, latest ?: cached()?.latest)))
            Files.move(part, cacheFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        return latest
    }
}
