package dev.sophi.core.tools

import dev.sophi.core.session.SessionIdContext
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Path

class TerminalToolsTest : FunSpec({
    val stty = "stty cols 120 rows 40 2>/dev/null; vim a.txt"

    test("macOS runs the command under BSD script") {
        ptyCommand("vim a.txt", Os.MAC, hasScript = true) shouldBe listOf("script", "-q", "/dev/null", "sh", "-c", stty)
    }
    test("Linux runs the command under util-linux script") {
        ptyCommand("vim a.txt", Os.LINUX, hasScript = true) shouldBe listOf("script", "-qfec", stty, "/dev/null")
    }
    test("Windows has no pty yet: plain pipes") {
        ptyCommand("vim a.txt", Os.WINDOWS, hasScript = true) shouldBe null
    }
    test("no script on PATH: plain pipes") {
        ptyCommand("vim a.txt", Os.LINUX, hasScript = false) shouldBe null
    }

    test("findOnPath on macOS and Linux splits on ':' and wants an executable") {
        val dirs = listOf("/a", "/b")
        for (os in listOf(Os.MAC, Os.LINUX)) {
            findOnPath("gopls", "/a:/b", os) { it == Path.of("/b/gopls") } shouldBe Path.of("/b/gopls")
            findOnPath("gopls", dirs.joinToString(":"), os) { false } shouldBe null
        }
    }
    test("findOnPath on Windows splits on ';' and tries .exe and .cmd") {
        findOnPath("typescript-language-server", "C:\\a;C:\\npm", Os.WINDOWS) { it.fileName.toString() == "typescript-language-server.cmd" }
            ?.fileName.toString() shouldBe "typescript-language-server.cmd"
        findOnPath("gopls", "C:\\go", Os.WINDOWS) { it.fileName.toString() == "gopls.exe" }?.fileName.toString() shouldBe "gopls.exe"
        findOnPath("gopls", null, Os.WINDOWS) { true } shouldBe null
    }

    test("terminal output loses escape codes and carriage returns") {
        cleanTerminalOutput("\u001B[?1034hsh-3.2$ ls\r\na  b\r\n\u001B]0;title\u0007\u001B[1;32mok\u001B[0m\r\n10%\r50%\r100%\n\u0004\b\bend") shouldBe
            "sh-3.2$ ls\na  b\nok\n100%\nend"
    }

    test("a program gets a terminal and answers what is typed") {
        val root = tempdir().toPath()
        val jobs = BashJobs(tempdir().toPath())
        val tools = terminalTools(root, null, jobs).associateBy { it.name }
        runBlocking {
            withContext(SessionIdContext("s")) {
                val start = tools.getValue("terminal_start").execute("""{"command":"tty; read x; echo got-${'$'}x; sleep 30"}""")
                start shouldStartWith "terminal j1 started"
                if (Os.current != Os.WINDOWS) start shouldNotContain "not a tty"
                val reply = tools.getValue("terminal_send").execute("""{"id":"j1","text":"hello\n"}""")
                reply shouldContain "got-hello"
                reply shouldNotContain "\r"
                tools.getValue("terminal_send").execute("""{"id":"nope","text":"x"}""") shouldStartWith "Error: no such job"
                tools.getValue("terminal_read").execute("""{"id":"j1"}""") shouldStartWith "running"
            }
        }
        jobs.close()
    }

    test("starting is as risky as bash with that command; typing is always destructive; reading is safe") {
        val root = tempdir().toPath()
        val tools = terminalTools(root, null, BashJobs(tempdir().toPath())).associateBy { it.name }
        val bash = BashTool(root)
        for (cmd in listOf("""{"command":"ls"}""", """{"command":"rm -rf x"}""")) {
            tools.getValue("terminal_start").riskLevel(cmd) shouldBe bash.riskLevel(cmd)
            tools.getValue("terminal_start").permissionSubjects(cmd) shouldBe bash.permissionSubjects(cmd)
        }
        tools.getValue("terminal_send").riskLevel("""{"id":"j1","text":"ls\n"}""") shouldBe RiskLevel.DESTRUCTIVE
        tools.getValue("terminal_read").riskLevel("""{"id":"j1"}""") shouldBe RiskLevel.SAFE
    }
})
