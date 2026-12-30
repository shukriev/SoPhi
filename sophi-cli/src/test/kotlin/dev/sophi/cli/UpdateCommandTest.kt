package dev.sophi.cli

import com.github.ajalt.clikt.testing.test
import dev.sophi.core.tools.HostOs
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createParentDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

class UpdateCommandTest : FunSpec({
    val rel = Release("v1.6.0", "1.6.0")
    val newJar = "new".toByteArray()
    val good: (String, Path) -> Unit = { url, to -> to.writeBytes(if (url.endsWith(".sha256")) "${sha256Hex(newJar)}  sophi.jar\n".toByteArray() else newJar) }
    fun scriptJar(home: Path) = home.resolve(".local/share/sophi/sophi.jar").apply { createParentDirectories(); writeText("old") }

    test("install kind follows where the running jar is") {
        val home = createTempDirectory("home")
        installKind(home.resolve(".local/share/sophi/sophi.jar"), HostOs.MAC, home, null) shouldBe Install.Script(home.resolve(".local/share/sophi/sophi.jar"))
        installKind(home.resolve(".local/share/sophi/sophi.jar"), HostOs.LINUX, home, null) shouldBe Install.Script(home.resolve(".local/share/sophi/sophi.jar"))
        installKind(Path.of("C:/u/AppData/Local/sophi/sophi.jar"), HostOs.WINDOWS, home, "C:/u/AppData/Local") shouldBe Install.WindowsScript
        installKind(Path.of("/Applications/sophi.app/Contents/app/sophi-cli-1.5.0.jar"), HostOs.MAC, home, null) shouldBe Install.Other
        installKind(null, HostOs.LINUX, home, null) shouldBe Install.Other
        installKind(Path.of("/opt/sophi/lib/app/sophi.jar"), HostOs.LINUX, home, null) shouldBe Install.Deb
    }

    test("home is \$HOME, the folder get-sophi.sh installed under, before Java's user.home") {
        launcherHome { if (it == "HOME") "/home/me" else null } shouldBe Path.of("/home/me")
        launcherHome { null } shouldBe Path.of(System.getProperty("user.home"))
    }

    test("a good download replaces the jar") {
        val jar = scriptJar(createTempDirectory("home"))
        installJar(jar, rel, good) shouldBe null
        jar.readText() shouldBe "new"
        jar.resolveSibling("sophi.jar.part").exists() shouldBe false
    }

    test("a bad checksum or a dropped download leaves the old jar and no part file") {
        val jar = scriptJar(createTempDirectory("home"))
        installJar(jar, rel) { url, to -> to.writeBytes(if (url.endsWith(".sha256")) "deadbeef  sophi.jar".toByteArray() else newJar) }!! shouldContain "checksum mismatch"
        installJar(jar, rel) { _, to -> to.writeBytes("ne".toByteArray()); throw java.io.IOException("reset") } shouldNotBe null
        jar.readText() shouldBe "old"
        jar.resolveSibling("sophi.jar.part").exists() shouldBe false
    }

    test("the command says the right thing for each case") {
        val home = createTempDirectory("home")
        val cache = home.resolve("u.json")
        fun cmd(current: String, jar: Path?, os: HostOs = HostOs.MAC, fetch: () -> String? = { RELEASES_JSON }, download: (String, Path) -> Unit = good) =
            UpdateCommand(UpdateCheck(cache, fetch), jar = { jar }, os = os, download = download, current = { current }, home = home, localAppData = "C:/u/AppData/Local")

        cmd("dev", null).test("").output shouldBe "This is a development build (dev); update it from your checkout.\n"
        cmd("1.5.0", null, fetch = { null }).test("").let {
            it.stderr shouldBe "Couldn't get the release list from GitHub (offline or rate-limited).\n"; it.statusCode shouldBe 1
        }
        cmd("1.6.0", null).test("").output shouldBe "SoPhi 1.6.0 is the newest.\n"
        val jar = scriptJar(home)
        cmd("1.5.0", jar).test("").output shouldBe "Updated to 1.6.0. It runs from the next start.\n"
        jar.readText() shouldBe "new"
        scriptJar(home)
        cmd("1.5.0", jar, download = { _, _ -> throw java.io.IOException("reset") }).test("").let {
            it.stderr shouldContain "nothing changed."; it.statusCode shouldBe 1
        }
        cmd("1.5.0", Path.of("C:/u/AppData/Local/sophi/sophi.jar"), os = HostOs.WINDOWS).test("").output shouldBe
            "SoPhi 1.6.0 is out. Update with: irm https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.ps1 | iex\n"
        cmd("1.5.0", null).test("").output shouldBe
            "SoPhi 1.6.0 is out: https://github.com/shukriev/SoPhi/releases/tag/v1.6.0 — pick sophi-macos-arm64.pkg (Apple Silicon), sophi-macos-x64.pkg (Intel) or sophi-windows-x64.msi.\n"
        cmd("1.5.0", null, os = HostOs.LINUX).test("").output shouldBe
            "SoPhi 1.6.0 is out. Update with: curl -fsSL https://raw.githubusercontent.com/shukriev/SoPhi/main/scripts/get-sophi.sh | sh\n"
        cmd("1.5.0", Path.of("/opt/sophi/lib/app/sophi.jar"), os = HostOs.LINUX).test("").output shouldBe
            "SoPhi 1.6.0 is out: https://github.com/shukriev/SoPhi/releases/tag/v1.6.0 — install sophi-linux-x64.deb or sophi-linux-arm64.deb with: sudo apt install ./sophi-linux-<arch>.deb\n"
    }
})
