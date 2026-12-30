package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import dev.sophi.core.tools.HostOs
import java.net.URI
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.deleteIfExists

/** How this copy of sophi was installed, judged by where its jar is. */
sealed interface Install {
    /** `get-sophi.sh` on macOS or Linux: the jar can be swapped in place. */
    data class Script(val jar: Path) : Install
    /** `get-sophi.ps1`: Windows locks a running jar, so the script has to be run again. */
    data object WindowsScript : Install
    /** The Linux `.deb`, under `/opt/sophi`: dpkg owns those files, so apt installs the new one. */
    data object Deb : Install
    /** A `.pkg` / `.msi` app image, or a build from a checkout. */
    data object Other : Install
}

fun installKind(jar: Path?, os: HostOs, home: Path, localAppData: String?): Install = when {
    jar == null -> Install.Other
    os != HostOs.WINDOWS && jar.normalize() == home.resolve(".local/share/sophi/sophi.jar").normalize() -> Install.Script(jar)
    os == HostOs.LINUX && jar.normalize().startsWith(Path.of("/opt/sophi")) -> Install.Deb
    os == HostOs.WINDOWS && localAppData != null && jar.normalize() == Path.of(localAppData, "sophi", "sophi.jar").normalize() -> Install.WindowsScript
    else -> Install.Other
}

/** The jar this process runs from, or null when it isn't a jar (classes on disk, tests). */
fun runningJar(): Path? = runCatching {
    Path.of(SophiCli::class.java.protectionDomain.codeSource.location.toURI()).takeIf { it.toString().endsWith(".jar") }
}.getOrNull()

/** `$HOME`, which `get-sophi.sh` installed under; Java's `user.home` comes from the password database and can differ. */
fun launcherHome(env: (String) -> String? = System::getenv): Path =
    env("HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: Path.of(System.getProperty("user.home"))

/** Streams [url] into [to]; 30 s per read, so a stalled download fails instead of hanging. */
fun httpDownload(url: String, to: Path) {
    val c = URI.create(url).toURL().openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", "sophi-cli")
    c.connectTimeout = 10_000; c.readTimeout = 30_000; c.instanceFollowRedirects = true
    try {
        if (c.responseCode != 200) throw java.io.IOException("GitHub answered ${c.responseCode} for $url")
        c.inputStream.use { Files.copy(it, to, StandardCopyOption.REPLACE_EXISTING) }
    } finally { c.disconnect() }
}

private fun sha256(f: Path): String {
    val md = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(f).use { i -> val buf = ByteArray(1 shl 16); while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
    return md.digest().joinToString("") { "%02x".format(it) }
}

/** Downloads [release]'s `sophi.jar` beside [target], checks it against its `.sha256` and moves it over [target]. The error, or null when it worked; [target] is untouched on any error. */
fun installJar(target: Path, release: Release, download: (url: String, to: Path) -> Unit): String? {
    val base = "https://github.com/shukriev/SoPhi/releases/download/${release.tag}"
    val part = target.resolveSibling("sophi.jar.part")
    val sum = target.resolveSibling("sophi.jar.sha256.part")
    return try {
        download("$base/sophi.jar", part)
        download("$base/sophi.jar.sha256", sum)
        val expected = Files.readString(sum).trim().substringBefore(' ').lowercase()
        val actual = sha256(part)
        if (expected != actual) return "checksum mismatch for sophi.jar (expected $expected, got $actual)"
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        null
    } catch (e: Exception) {
        "couldn't download sophi ${release.version}: ${e.message ?: e::class.simpleName}"
    } finally {
        part.deleteIfExists(); sum.deleteIfExists()
    }
}

class UpdateCommand(
    private val check: UpdateCheck = UpdateCheck(),
    private val jar: () -> Path? = ::runningJar,
    private val os: HostOs = HostOs.current,
    private val download: (String, Path) -> Unit = ::httpDownload,
    private val current: () -> String = ::sophiVersion,
    private val home: Path = launcherHome(),
    private val localAppData: String? = System.getenv("LOCALAPPDATA"),
) : CliktCommand(name = "update", help = "Install the newest SoPhi release, or say where to get it") {
    override fun run() {
        val now = current()
        if (!Regex("""\d+\.\d+\.\d+""").matches(now)) { echo("This is a development build ($now); update it from your checkout."); return }
        val latest = check.fetchLatest() ?: run { echo("Couldn't get the release list from GitHub (offline or rate-limited).", err = true); throw ProgramResult(1) }
        if (!isNewer(latest.version, now)) { echo("SoPhi $now is the newest."); return }
        when (val kind = installKind(jar(), os, home, localAppData)) {
            is Install.Script -> installJar(kind.jar, latest, download)
                ?.let { echo("$it; nothing changed.", err = true); throw ProgramResult(1) }
                ?: echo("Updated to ${latest.version}. It runs from the next start.")
            Install.WindowsScript -> echo("SoPhi ${latest.version} is out. Update with: irm https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.ps1 | iex")
            Install.Deb -> echo("SoPhi ${latest.version} is out: https://github.com/shukriev/SoPhi/releases/tag/${latest.tag} — " +
                "install sophi-linux-x64.deb or sophi-linux-arm64.deb with: sudo apt install ./sophi-linux-<arch>.deb")
            Install.Other -> if (os == HostOs.LINUX) echo("SoPhi ${latest.version} is out. Update with: curl -fsSL https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.sh | sh")
            else echo("SoPhi ${latest.version} is out: https://github.com/shukriev/SoPhi/releases/tag/${latest.tag} — " +
                "pick sophi-macos-arm64.pkg (Apple Silicon), sophi-macos-x64.pkg (Intel) or sophi-windows-x64.msi.")
        }
    }
}
