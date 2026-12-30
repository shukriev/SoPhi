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
        installKind(Path.of("/Applications/sophi.app/Contents/app/sophi.jar"), HostOs.MAC, home, null, arch = "aarch64") shouldBe Install.Pkg("arm64")
        installKind(Path.of("/Applications/sophi.app/Contents/app/sophi.jar"), HostOs.MAC, home, null, arch = "x86_64") shouldBe Install.Pkg("x64")
        installKind(null, HostOs.WINDOWS, home, "C:/u/AppData/Local", appPath = "x") shouldBe Install.Msi
        installKind(Path.of("/any/sophi.jar"), HostOs.WINDOWS, home, "C:/u/AppData/Local", appPath = "x") shouldBe Install.Msi
        installKind(Path.of("/any/sophi.jar"), HostOs.WINDOWS, home, "C:/u/AppData/Local", appPath = null) shouldBe Install.Other
        installKind(Path.of("/any/sophi.jar"), HostOs.MAC, home, null, appPath = "x") shouldBe Install.Other
        installKind(Path.of("/x/sophi.jar"), HostOs.MAC, home, null) shouldBe Install.Other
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
    }

    context("installers") {
        val cache = createTempDirectory("c").resolve("u.json")
        val check = UpdateCheck(cache, { RELEASES_JSON })
        val opened = mutableListOf<List<String>>()
        val events = mutableListOf<String>()
        fun run(kind: Install, inSession: Boolean, download: (String, Path) -> Unit = good, os: HostOs = HostOs.MAC, dir: Path = createTempDirectory("dl"), arch: String = "aarch64", open: (List<String>) -> Unit = { opened += it }): Pair<UpdateOutcome, Path> {
            opened.clear(); events.clear()
            return updateSophi(check, kind, os, "1.5.0", download, dir, { events += "open"; open(it) }, inSession, arch = arch, progress = { events += it }) to dir
        }
        val bad: (String, Path) -> Unit = { url, to -> to.writeBytes(if (url.endsWith(".sha256")) "deadbeef  x".toByteArray() else newJar) }

        test("a pkg install downloads the matching pkg, checks it and opens it") {
            val (o, dir) = run(Install.Pkg("arm64"), inSession = true)
            opened shouldBe listOf(listOf("open", dir.resolve("sophi-macos-arm64.pkg").toString()))
            o.lines.last() shouldBe "Installer opened for SoPhi 1.6.0. When it finishes, type /restart."
            events shouldBe listOf("Downloading sophi-macos-arm64.pkg…", "open")
            run(Install.Pkg("x64"), inSession = false).first.lines.last() shouldBe "Installer opened for SoPhi 1.6.0. When it finishes, run sophi again."
        }

        test("a checksum mismatch opens nothing and leaves no file") {
            listOf(Install.Pkg("arm64") to HostOs.MAC, Install.Deb to HostOs.LINUX, Install.Msi to HostOs.WINDOWS).forEach { (kind, os) ->
                listOf(true, false).forEach { inSession ->
                    val (o, dir) = run(kind, inSession, bad, os)
                    o.failed shouldBe true; o.lines.single() shouldContain "checksum mismatch"; o.pendingMsi shouldBe null
                    opened shouldBe emptyList()
                    dir.toFile().list()!!.toList() shouldBe emptyList()
                }
            }
        }

        test("a deb install prints the apt line with the downloaded path") {
            val (o, dir) = run(Install.Deb, inSession = false, os = HostOs.LINUX)
            o.lines shouldBe listOf("Downloaded sophi-linux-arm64.deb. Install it with: sudo apt install ${dir.resolve("sophi-linux-arm64.deb")}")
            run(Install.Deb, inSession = true, os = HostOs.LINUX).first.lines.single() shouldContain " — then type /restart."
            run(Install.Deb, inSession = false, os = HostOs.LINUX, arch = "amd64").first.lines.single() shouldContain "Downloaded sophi-linux-x64.deb."
            opened shouldBe emptyList()
            run(Install.Deb, inSession = false, os = HostOs.LINUX, arch = "amd64")
            events shouldBe listOf("Downloading sophi-linux-x64.deb…")
        }

        test("a deb path with a space is quoted in the apt line") {
            val dir = createTempDirectory("dl").resolve("My Downloads")
            val (o, _) = run(Install.Deb, inSession = false, os = HostOs.LINUX, dir = dir)
            o.lines shouldBe listOf("Downloaded sophi-linux-arm64.deb. Install it with: sudo apt install \"${dir.resolve("sophi-linux-arm64.deb")}\"")
        }

        test("in a session an msi is only downloaded and remembered") {
            val (o, dir) = run(Install.Msi, inSession = true, os = HostOs.WINDOWS)
            o.pendingMsi shouldBe dir.resolve("sophi-windows-x64.msi")
            o.lines.single() shouldBe "Downloaded SoPhi 1.6.0. Type /restart to install it; SoPhi reopens in a new window and continues this chat."
            opened shouldBe emptyList()
            events shouldBe listOf("Downloading sophi-windows-x64.msi…")
            val (o2, dir2) = run(Install.Msi, inSession = false, os = HostOs.WINDOWS)
            opened shouldBe listOf(listOf("msiexec", "/i", dir2.resolve("sophi-windows-x64.msi").toString()))
            o2.lines.single() shouldBe "Installer started for SoPhi 1.6.0."; o2.pendingMsi shouldBe null
        }

        test("a dropped download or an opener that won't start is reported, not thrown") {
            listOf(Install.Deb to HostOs.LINUX, Install.Msi to HostOs.WINDOWS).forEach { (kind, os) ->
                val (o, dir) = run(kind, false, { _, _ -> throw java.io.IOException("reset") }, os)
                o.failed shouldBe true; o.lines.single() shouldContain "nothing was installed."
                dir.toFile().list()!!.toList() shouldBe emptyList()
            }
            listOf(Install.Pkg("arm64") to HostOs.MAC, Install.Msi to HostOs.WINDOWS).forEach { (kind, os) ->
                val (o, dir) = run(kind, false, os = os, open = { throw java.io.IOException("no such file") })
                o.failed shouldBe true; o.pendingMsi shouldBe null
                o.lines.single() shouldBe "Downloaded ${dir.resolve(if (kind == Install.Msi) "sophi-windows-x64.msi" else "sophi-macos-arm64.pkg")} but couldn't open it: no such file"
            }
        }

        test("a script install in a session suggests /restart") {
            val jar = scriptJar(createTempDirectory("home"))
            val (o, _) = run(Install.Script(jar), inSession = true)
            o.lines shouldBe listOf("Updated to 1.6.0. Type /restart to run it.")
        }
    }
})
