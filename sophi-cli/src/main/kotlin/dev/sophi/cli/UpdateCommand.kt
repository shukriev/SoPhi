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
    /** The macOS `.pkg`, which puts the app at `/Applications/sophi.app`; [arch] is the asset's `arm64` or `x64`. */
    data class Pkg(val arch: String) : Install
    /** The Windows `.msi`, a jpackage app image whose launcher sets `jpackage.app-path`. */
    data object Msi : Install
    /** A build from a checkout, or a jar somewhere else. */
    data object Other : Install
}

private fun assetArch(osArch: String) = if (osArch == "aarch64" || osArch == "arm64") "arm64" else "x64"

fun installKind(
    jar: Path?, os: HostOs, home: Path, localAppData: String?,
    appPath: String? = System.getProperty("jpackage.app-path"), arch: String = System.getProperty("os.arch"),
): Install = when {
    os == HostOs.WINDOWS && appPath != null && !(jar != null && localAppData != null && jar.normalize() == Path.of(localAppData, "sophi", "sophi.jar").normalize()) -> Install.Msi
    jar == null -> Install.Other
    os != HostOs.WINDOWS && jar.normalize() == home.resolve(".local/share/sophi/sophi.jar").normalize() -> Install.Script(jar)
    os == HostOs.LINUX && jar.normalize().startsWith(Path.of("/opt/sophi")) -> Install.Deb
    os == HostOs.MAC && jar.normalize().startsWith(Path.of("/Applications/sophi.app")) -> Install.Pkg(assetArch(arch))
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

/** Downloads [asset] of [release] to `<to>.part`, checks it against the release's `<asset>.sha256` and moves it to [to]. The error, or null when it worked; nothing is left at [to] or `.part` on any error. */
fun downloadVerified(release: Release, asset: String, to: Path, download: (url: String, to: Path) -> Unit): String? {
    val base = "https://github.com/shukriev/SoPhi/releases/download/${release.tag}"
    val part = to.resolveSibling(to.fileName.toString() + ".part")
    val sum = to.resolveSibling(to.fileName.toString() + ".sha256.part")
    return try {
        Files.createDirectories(to.toAbsolutePath().parent)
        download("$base/$asset", part)
        download("$base/$asset.sha256", sum)
        val expected = Files.readString(sum).trim().substringBefore(' ').lowercase()
        val actual = sha256(part)
        if (expected != actual) return "checksum mismatch for $asset (expected $expected, got $actual)"
        Files.move(part, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        null
    } catch (e: Exception) {
        "couldn't download sophi ${release.version}: ${e.message ?: e::class.simpleName}"
    } finally {
        part.deleteIfExists(); sum.deleteIfExists()
    }
}

/** Downloads [release]'s `sophi.jar` beside [target], checks it and moves it over [target]. The error, or null when it worked; [target] is untouched on any error. */
fun installJar(target: Path, release: Release, download: (url: String, to: Path) -> Unit): String? =
    downloadVerified(release, "sophi.jar", target, download)

/** Starts [cmd] and leaves it running, its output discarded. */
fun openDetached(cmd: List<String>) {
    ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
}

/** An `.msi` that `/update` downloaded in a session and `/restart` installs. */
object PendingInstall { @Volatile var msi: Path? = null }

/** What an update did: [lines] to show, whether it [failed], whether `/restart` now helps, and an `.msi` waiting for `/restart` to install. */
data class UpdateOutcome(val lines: List<String>, val failed: Boolean = false, val restartUseful: Boolean = false, val pendingMsi: Path? = null)

/** Brings SoPhi to the newest release the way its [kind] of install allows; shared by `sophi update` and `/update`. Installers are downloaded to [downloads] and checksum-verified before anything is opened. */
fun updateSophi(
    check: UpdateCheck, kind: Install, os: HostOs, current: String, download: (String, Path) -> Unit,
    downloads: Path, open: (List<String>) -> Unit, inSession: Boolean, arch: String = System.getProperty("os.arch"), progress: (String) -> Unit = {},
): UpdateOutcome {
    if (!Regex("""\d+\.\d+\.\d+""").matches(current)) return UpdateOutcome(listOf("This is a development build ($current); update it from your checkout."))
    val latest = check.fetchLatest()
        ?: return UpdateOutcome(listOf("Couldn't get the release list from GitHub (offline or rate-limited)."), failed = true)
    if (!isNewer(latest.version, current)) return UpdateOutcome(listOf("SoPhi $current is the newest."))
    val v = latest.version
    fun fetch(asset: String): Pair<Path, String?> = downloads.resolve(asset).let { progress("Downloading $asset…"); it to downloadVerified(latest, asset, it, download) }
    fun failed(error: String) = UpdateOutcome(listOf("$error; nothing changed."), failed = true)
    fun installerFailed(error: String) = UpdateOutcome(listOf("$error; nothing was installed."), failed = true)
    fun opened(cmd: List<String>, path: Path, ok: () -> UpdateOutcome): UpdateOutcome =
        try { open(cmd); ok() } catch (e: Exception) {
            UpdateOutcome(listOf("Downloaded $path but couldn't open it: ${e.message ?: e::class.simpleName}"), failed = true)
        }
    return when (kind) {
        is Install.Script -> installJar(kind.jar, latest, download)?.let(::failed)
            ?: UpdateOutcome(listOf(if (inSession) "Updated to $v. Type /restart to run it." else "Updated to $v. It runs from the next start."), restartUseful = inSession)
        Install.WindowsScript -> UpdateOutcome(listOf("SoPhi $v is out. Update with: irm https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.ps1 | iex"))
        is Install.Pkg -> {
            val asset = "sophi-macos-${kind.arch}.pkg"
            val (path, err) = fetch(asset)
            err?.let(::installerFailed) ?: opened(listOf("open", path.toString()), path) {
                UpdateOutcome(listOf("Installer opened for SoPhi $v. When it finishes, " + if (inSession) "type /restart." else "run sophi again."), restartUseful = inSession)
            }
        }
        Install.Deb -> {
            val (path, err) = fetch("sophi-linux-${assetArch(arch)}.deb")
            err?.let(::installerFailed) ?: UpdateOutcome(listOf("Downloaded ${path.fileName}. Install it with: sudo apt install $path" + if (inSession) " — then type /restart." else ""))
        }
        Install.Msi -> {
            val (path, err) = fetch("sophi-windows-x64.msi")
            when {
                err != null -> installerFailed(err)
                inSession -> UpdateOutcome(listOf("Downloaded SoPhi $v. Type /restart to install it; SoPhi reopens in a new window and continues this chat."), restartUseful = true, pendingMsi = path)
                else -> opened(listOf("msiexec", "/i", path.toString()), path) { UpdateOutcome(listOf("Installer started for SoPhi $v.")) }
            }
        }
        Install.Other -> UpdateOutcome(listOf(
            if (os == HostOs.LINUX) "SoPhi $v is out. Update with: curl -fsSL https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.sh | sh"
            else "SoPhi $v is out: https://github.com/shukriev/SoPhi/releases/tag/${latest.tag} — " +
                "pick sophi-macos-arm64.pkg (Apple Silicon), sophi-macos-x64.pkg (Intel) or sophi-windows-x64.msi."))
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
    private val open: (List<String>) -> Unit = ::openDetached,
    private val downloads: Path = Path.of(System.getProperty("user.home"), "Downloads"),
) : CliktCommand(name = "update", help = "Install the newest SoPhi release, or say where to get it") {
    override fun run() {
        val out = updateSophi(check, installKind(jar(), os, home, localAppData), os, current(), download, downloads, open, inSession = false, progress = { echo(it) })
        out.lines.forEach { echo(it, err = out.failed) }
        if (out.failed) throw ProgramResult(1)
    }
}
