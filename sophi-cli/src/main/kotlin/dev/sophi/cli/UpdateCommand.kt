package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import dev.sophi.core.tools.HostOs
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeBytes

/** How this copy of sophi was installed, judged by where its jar is. */
sealed interface Install {
    /** `get-sophi.sh` on macOS or Linux: the jar can be swapped in place. */
    data class Script(val jar: Path) : Install
    /** `get-sophi.ps1`: Windows locks a running jar, so the script has to be run again. */
    data object WindowsScript : Install
    /** A `.pkg` / `.msi` app image, or a build from a checkout. */
    data object Other : Install
}

fun installKind(jar: Path?, os: HostOs, home: Path, localAppData: String?): Install = when {
    jar == null -> Install.Other
    os != HostOs.WINDOWS && jar.normalize() == home.resolve(".local/share/sophi/sophi.jar").normalize() -> Install.Script(jar)
    os == HostOs.WINDOWS && localAppData != null && jar.normalize() == Path.of(localAppData, "sophi", "sophi.jar").normalize() -> Install.WindowsScript
    else -> Install.Other
}

/** The jar this process runs from, or null when it isn't a jar (classes on disk, tests). */
fun runningJar(): Path? = runCatching {
    Path.of(SophiCli::class.java.protectionDomain.codeSource.location.toURI()).takeIf { it.toString().endsWith(".jar") }
}.getOrNull()

fun httpGetBytes(url: String): ByteArray {
    val req = HttpRequest.newBuilder(URI.create(url)).header("User-Agent", "sophi-cli").timeout(Duration.ofSeconds(60)).build()
    val res = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray())
    if (res.statusCode() != 200) throw java.io.IOException("GitHub answered ${res.statusCode()} for $url")
    return res.body()
}

private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/** Downloads [release]'s `sophi.jar`, checks it against its `.sha256` and moves it over [target]. The error, or null when it worked; [target] is untouched on any error. */
fun installJar(target: Path, release: Release, download: (String) -> ByteArray): String? {
    val base = "https://github.com/shukriev/SoPhi/releases/download/${release.tag}"
    val part = target.resolveSibling("sophi.jar.part")
    return try {
        val bytes = download("$base/sophi.jar")
        val expected = String(download("$base/sophi.jar.sha256")).trim().substringBefore(' ').lowercase()
        val actual = sha256(bytes)
        if (expected != actual) return "checksum mismatch for sophi.jar (expected $expected, got $actual)"
        part.writeBytes(bytes)
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        null
    } catch (e: Exception) {
        "couldn't download sophi ${release.version}: ${e.message ?: e::class.simpleName}"
    } finally {
        part.deleteIfExists()
    }
}

class UpdateCommand(
    private val check: UpdateCheck = UpdateCheck(),
    private val jar: () -> Path? = ::runningJar,
    private val os: HostOs = HostOs.current,
    private val download: (String) -> ByteArray = ::httpGetBytes,
    private val current: () -> String = ::sophiVersion,
    private val home: Path = Path.of(System.getProperty("user.home")),
    private val localAppData: String? = System.getenv("LOCALAPPDATA"),
) : CliktCommand(name = "update", help = "Install the newest SoPhi release, or say where to get it") {
    override fun run() {
        val now = current()
        if (!Regex("""\d+\.\d+\.\d+""").matches(now)) { echo("This is a development build ($now); update it from your checkout."); return }
        val latest = check.fetchLatest() ?: run { echo("Couldn't reach GitHub to look for a new release."); throw ProgramResult(1) }
        if (!isNewer(latest.version, now)) { echo("SoPhi $now is the newest."); return }
        when (val kind = installKind(jar(), os, home, localAppData)) {
            is Install.Script -> installJar(kind.jar, latest, download)
                ?.let { echo("$it; nothing changed."); throw ProgramResult(1) }
                ?: echo("Updated to ${latest.version}. It runs from the next start.")
            Install.WindowsScript -> echo("SoPhi ${latest.version} is out. Update with: irm https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.ps1 | iex")
            Install.Other -> echo("SoPhi ${latest.version} is out: https://github.com/shukriev/SoPhi/releases/tag/${latest.tag} — " +
                "pick sophi-macos-arm64.pkg (Apple Silicon), sophi-macos-x64.pkg (Intel) or sophi-windows-x64.msi.")
        }
    }
}
