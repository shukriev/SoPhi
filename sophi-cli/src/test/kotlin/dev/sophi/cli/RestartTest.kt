package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Path

private val OPTS = setOf("--model", "-m", "--sessions-dir")

class RestartTest : FunSpec({
    val launcher = "/usr/local/bin/sophi"

    test("the launcher restarts with the same options, the new session, and no first message") {
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("--model", "m", "--session", "old", "hello there"), "new", OPTS) shouldBe
            listOf(launcher, "--model", "m", "--session", "new")
    }

    test("-s and --session= forms are dropped too, and so is the resume subcommand with its id") {
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("-s", "old", "--auto"), "new", OPTS) shouldBe listOf(launcher, "--auto", "--session", "new")
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("--session=old", "--auto"), "new", OPTS) shouldBe listOf(launcher, "--auto", "--session", "new")
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("resume", "old"), "new", OPTS) shouldBe listOf(launcher, "--session", "new")
    }

    test("resume's options before its id are kept, and the id is dropped") {
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("resume", "--sessions-dir", "/x", "old"), "new", OPTS) shouldBe
            listOf(launcher, "--sessions-dir", "/x", "--session", "new")
    }

    test("a flag followed by a first message keeps the flag and drops the message") {
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("--auto", "hi"), "new", OPTS) shouldBe listOf(launcher, "--auto", "--session", "new")
    }

    test("without a launcher, the jpackage app path is the program") {
        val app = "/Applications/sophi.app/Contents/MacOS/sophi"
        relaunchCommand(null, app, null, null, emptyList(), emptyList(), "new", OPTS) shouldBe listOf(app, "--session", "new")
    }

    test("without either, the running java starts the running jar") {
        relaunchCommand(null, null, "/jdk/bin/java", Path.of("/x/sophi.jar"), emptyList(), emptyList(), "new", OPTS) shouldBe
            listOf("/jdk/bin/java", "--enable-native-access=ALL-UNNAMED", "-jar", "/x/sophi.jar", "--session", "new")
    }

    test("the java fallback carries this JVM's own flags, each once") {
        val jvm = listOf("-Duser.home=/s", "--enable-native-access=ALL-UNNAMED")
        relaunchCommand(null, null, "/jdk/bin/java", Path.of("/x/sophi.jar"), jvm, emptyList(), "new", OPTS) shouldBe
            listOf("/jdk/bin/java", "-Duser.home=/s", "--enable-native-access=ALL-UNNAMED", "-jar", "/x/sophi.jar", "--session", "new")
    }

    test("a launcher or app path sets its own JVM flags, so this JVM's are left out") {
        val jvm = listOf("-Duser.home=/s")
        relaunchCommand(launcher, null, "/jdk/bin/java", Path.of("/x/sophi.jar"), jvm, emptyList(), "new", OPTS) shouldBe listOf(launcher, "--session", "new")
        relaunchCommand(null, "/app/sophi", "/jdk/bin/java", Path.of("/x/sophi.jar"), jvm, emptyList(), "new", OPTS) shouldBe listOf("/app/sophi", "--session", "new")
    }

    test("nothing to start from is null") {
        relaunchCommand(null, null, null, null, emptyList(), emptyList(), "new", OPTS) shouldBe null
        relaunchCommand(null, null, "/jdk/bin/java", null, emptyList(), emptyList(), "new", OPTS) shouldBe null
    }

    test("the Windows helper waits for SoPhi, installs the msi, then reopens this chat") {
        val cmd = windowsInstallHelper(42, Path.of("C:\\Users\\a b\\Downloads\\sophi-windows-x64.msi"), "C:\\Program Files\\sophi\\sophi.exe", "s1")
        cmd.first() shouldBe "powershell"
        val script = cmd.last()
        script shouldContain "Wait-Process -Id 42"
        script shouldContain "'/passive'"
        script shouldContain "[char]34+'C:\\Users\\a b\\Downloads\\sophi-windows-x64.msi'+[char]34"
        script shouldNotContain "\""
        script shouldContain "Start-Process 'C:\\Program Files\\sophi\\sophi.exe' -ArgumentList '--session','s1'"
    }

    test("a quote in a path is doubled") {
        windowsInstallHelper(1, Path.of("C:\\O'Brien\\s.msi"), "C:\\O'Brien\\sophi.exe", "s1").last().let {
            it shouldContain "C:\\O''Brien\\s.msi"
            it shouldStartWith "Wait-Process -Id 1 "
            it shouldContain "Start-Process 'C:\\O''Brien\\sophi.exe'"
        }
    }

    // Between turns no key loop runs, so the answer must start its own (PlanCommand's trap); a hang here fails at the timeout.
    test("the restart question is answered at the prompt: A restarts, Enter stays") {
        fun ask(keys: String): Boolean {
            var t = 0L
            val sophi = SophiTerminal(org.jline.terminal.impl.DumbTerminal(java.io.ByteArrayInputStream(keys.toByteArray()), java.io.ByteArrayOutputStream()),
                now = { t.also { t += CONFIRMATION_GRACE_MS } })
            return kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(3000) { restartConfirmed(JLineInputSource(sophi)) } }
        }
        ask("a") shouldBe true
        ask("\r") shouldBe false
    }

    test("--model=x is kept as one token and -m keeps its value") {
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("--model=x", "hi"), "new", OPTS) shouldBe listOf(launcher, "--model=x", "--session", "new")
        relaunchCommand(launcher, null, null, null, emptyList(), listOf("-m", "x", "hi"), "new", OPTS) shouldBe listOf(launcher, "-m", "x", "--session", "new")
    }

    test("a relaunch can start only when its program is executable and, for java, its jar is there") {
        val dir = kotlin.io.path.createTempDirectory("relaunch")
        val prog = dir.resolve("sophi").also { java.nio.file.Files.writeString(it, "#!/bin/sh\n"); it.toFile().setExecutable(true) }
        val jar = dir.resolve("sophi.jar").also { java.nio.file.Files.writeString(it, "") }
        canRelaunch(listOf(prog.toString(), "--session", "s")) shouldBe true
        canRelaunch(listOf(dir.resolve("gone").toString(), "--session", "s")) shouldBe false
        canRelaunch(listOf(prog.toString(), "-jar", jar.toString(), "--session", "s")) shouldBe true
        canRelaunch(listOf(prog.toString(), "-jar", dir.resolve("gone.jar").toString(), "--session", "s")) shouldBe false
        canRelaunch(null) shouldBe false
    }

    test("the 'didn't start' hint follows a failed start, not a clean exit, Ctrl+C or SIGTERM") {
        listOf(0, 130, 143).forEach { startMayHaveFailed(it) shouldBe false }
        listOf(1, 2).forEach { startMayHaveFailed(it) shouldBe true }
    }
})
