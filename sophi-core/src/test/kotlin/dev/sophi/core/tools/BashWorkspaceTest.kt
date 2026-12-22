package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import java.nio.file.Path

class BashWorkspaceTest : FunSpec({
    val root = Path.of("/Users/me/.sophi/workspace")
    val home = "/Users/me"

    test("commands that stay in the workspace") {
        listOf(
            "ls", "cat notes.md", "ls -la ./reports", "python3 script.py > out.txt", "cat /tmp/scratch.txt",
            "grep -r TODO . 2>/dev/null", "/opt/homebrew/bin/node build.js", "cd sub && ls", "cat reports/../notes.md",
            "cat /Users/me/.sophi/workspace/notes.md", "echo 'a/b ~ literal'",
        ).forEach { cmd -> withClue(cmd) { bashReachesOutside(cmd, root, home) shouldBe null } }
    }

    test("commands that reach outside it, with the path they reach") {
        listOf(
            "cat ~/.ssh/id_rsa" to "~/.ssh/id_rsa",
            "ls /Users/me/Documents" to "/Users/me/Documents",
            "cat ../../.zshrc" to "../../.zshrc",
            "cd / && ls" to "/",
            "cd ~ && cat .netrc" to "~",
            "tar czf out.tgz /etc" to "/etc",
            "cp report.pdf \$HOME/Desktop/" to "\$HOME/Desktop/",
        ).forEach { (cmd, path) -> withClue(cmd) { bashReachesOutside(cmd, root, home) shouldBe path } }
    }

    context("on Windows (PowerShell, or sh from Git for Windows): drive letters, backslashes, %USERPROFILE%") {
        val win = Path.of("C:\\Users\\me\\ws")
        val winHome = "C:\\Users\\me"
        fun outside(cmd: String, os: HostOs = HostOs.WINDOWS) = bashReachesOutside(cmd, win, winHome, os)

        test("paths outside the workspace") {
            listOf(
                "cat C:\\Users\\me\\.ssh\\id_rsa" to "C:\\Users\\me\\.ssh\\id_rsa",
                "cat c:/users/me/.aws/credentials" to "c:/users/me/.aws/credentials",
                "cat ~\\.aws\\credentials" to "~\\.aws\\credentials",
                "cat ~/.ssh/id_rsa" to "~/.ssh/id_rsa",
                "cat ..\\..\\secret" to "..\\..\\secret",
                "Get-Content \$env:USERPROFILE\\.ssh\\id_rsa" to "\$env:USERPROFILE\\.ssh\\id_rsa",
                "cat \\\\server\\share\\x" to "\\\\server\\share\\x",
                "cat \\Windows\\win.ini" to "\\Windows\\win.ini",
                "cat C:\\Users\\me\\ws\\..\\other" to "C:\\Users\\me\\ws\\..\\other",
            ).forEach { (cmd, path) -> withClue(cmd) { outside(cmd) shouldBe path } }
        }

        test("paths inside the workspace") {
            listOf("cat notes.md", "cat sub\\notes.md", "cat C:\\Users\\me\\ws\\notes.md", "cat c:/users/me/WS/a/../b",
                "cat sub\\..\\notes.md", "ls 2>/dev/null").forEach { cmd -> withClue(cmd) { outside(cmd) shouldBe null } }
        }

        test("on macOS and Linux a backslash is sh's escape, not a separator: printf '\\t' stays inside") {
            HostOs.entries.filter { it != HostOs.WINDOWS }.forEach { os ->
                withClue(os) { bashReachesOutside("echo '\\tx'", root, home, os) shouldBe null }
            }
            outside("cat C:\\x", HostOs.LINUX) shouldBe null // a file named C:\x in the workspace, on Linux
        }
    }

    test("a read-only command outside the workspace is DESTRUCTIVE, so Freedom asks; inside it stays CAUTION") {
        val tool = BashTool(root)
        tool.riskLevel("""{"command":"cat ~/.ssh/id_rsa"}""") shouldBe RiskLevel.DESTRUCTIVE
        tool.riskLevel("""{"command":"ls /Users/me/Documents"}""") shouldBe RiskLevel.DESTRUCTIVE
        tool.riskLevel("""{"command":"cat notes.md"}""") shouldBe RiskLevel.CAUTION
        tool.riskLevel("""{"command":"ls"}""") shouldBe RiskLevel.CAUTION
    }
})
