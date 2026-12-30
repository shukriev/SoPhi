package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

class BashToolTest : FunSpec({
    lateinit var root: Path
    lateinit var tool: BashTool

    beforeTest {
        root = createTempDirectory("sophi-bash-test")
        tool = BashTool(root)
    }

    // No input is ever fed to a command, so a command that reads stdin (cat, input(), a git
    // commit without -m) used to block on an open pipe until the timeout.
    test("execute() gives the command a closed stdin instead of an open pipe") {
        val result = runBlocking { tool.execute("""{"command":"cat; echo stdin-closed","timeoutSeconds":5}""") }
        result shouldContain "stdin-closed"
    }

    // A model that "thinks" in bash sent only # lines: nothing to run, so nothing to approve.
    test("a command of only comments needs no approval and tells the model nothing ran") {
        val thoughts = """{"command":"# I have fetched the page.\n\n  # Next: search for the owner."}"""
        tool.riskLevel(thoughts) shouldBe RiskLevel.SAFE
        runBlocking { tool.execute(thoughts) } shouldBe
            "Nothing ran: the command is only comments. Write your reasoning as text, not as a bash command."
        tool.riskLevel("""{"command":"# list\nls"}""") shouldNotBe RiskLevel.SAFE
        tool.riskLevel("""{"command":""}""") shouldBe RiskLevel.DESTRUCTIVE
    }

    test("execute() returns stdout for a simple command") {
        val result = runBlocking { tool.execute("""{"command":"echo hello"}""") }
        result shouldContain "hello"
    }

    test("execute() runs in the working directory root") {
        root.resolve("marker.txt").writeText("x")
        val result = runBlocking { tool.execute("""{"command":"ls"}""") }
        result shouldContain "marker.txt"
    }

    test("execute() reports a non-zero exit code") {
        val result = runBlocking { tool.execute("""{"command":"exit 3"}""") }
        result shouldContain "Command exited with code 3"
    }

    test("execute() keeps output up to the result store's cap, and marks a cut past it") {
        val whole = runBlocking { tool.execute("""{"command":"yes x | head -n 60000"}""") }
        whole shouldBe "x\n".repeat(60_000)
        val cut = runBlocking { tool.execute("""{"command":"yes xxxxxxxxx | head -n 300000"}""") }
        cut shouldContain "output truncated"
        (cut.length <= MAX_RESULT_CHARS + 100) shouldBe true
    }

    test("execute() returns an error when the command times out") {
        val result = runBlocking { tool.execute("""{"command":"sleep 5","timeoutSeconds":1}""") }
        result shouldStartWith "Error: command timed out after 1s"   // the loop counts only a leading "Error: " as failed
    }

    test("name is bash") {
        tool.name shouldBe "bash"
    }

    test("riskLevel is CAUTION for a plain read-only command") {
        tool.riskLevel("""{"command":"git status"}""") shouldBe RiskLevel.CAUTION
    }

    test("riskLevel is CAUTION for ls, cat, and git log/diff/show") {
        tool.riskLevel("""{"command":"ls -la"}""") shouldBe RiskLevel.CAUTION
        tool.riskLevel("""{"command":"cat file.txt"}""") shouldBe RiskLevel.CAUTION
        tool.riskLevel("""{"command":"git log"}""") shouldBe RiskLevel.CAUTION
        tool.riskLevel("""{"command":"git diff"}""") shouldBe RiskLevel.CAUTION
        tool.riskLevel("""{"command":"git show HEAD"}""") shouldBe RiskLevel.CAUTION
    }

    test("riskLevel is DESTRUCTIVE for a command not on the read-only prefix list") {
        tool.riskLevel("""{"command":"rm -rf /tmp/x"}""") shouldBe RiskLevel.DESTRUCTIVE
    }

    test("riskLevel is DESTRUCTIVE when a read-only-looking command is chained with shell metacharacters") {
        tool.riskLevel("""{"command":"git status; rm -rf /"}""") shouldBe RiskLevel.DESTRUCTIVE
        tool.riskLevel("""{"command":"ls && rm file"}""") shouldBe RiskLevel.DESTRUCTIVE
        tool.riskLevel("""{"command":"cat $(danger)"}""") shouldBe RiskLevel.DESTRUCTIVE
    }

    test("riskLevel is DESTRUCTIVE for find that deletes, executes or writes") {
        tool.riskLevel("""{"command":"find . -name x"}""") shouldBe RiskLevel.CAUTION
        listOf("-delete", "-exec rm {} +", "-execdir rm {} +", "-ok rm {} +", "-okdir rm {} +", "-fprint out", "-fprint0 out", "-fprintf out %p", "-fls out")
            .forEach { tool.riskLevel("""{"command":"find . -name '*.tmp' $it"}""") shouldBe RiskLevel.DESTRUCTIVE }
    }

    test("riskLevel is DESTRUCTIVE when arguments cannot be parsed") {
        tool.riskLevel("not json") shouldBe RiskLevel.DESTRUCTIVE
    }

    test("ruleVerdict is HIGH_RISK for rm -rf") {
        tool.ruleVerdict("""{"command":"rm -rf /tmp/x"}""") shouldBe RuleVerdict.HIGH_RISK
    }

    test("ruleVerdict is HIGH_RISK for sudo") {
        tool.ruleVerdict("""{"command":"sudo apt-get install foo"}""") shouldBe RuleVerdict.HIGH_RISK
    }

    test("ruleVerdict is HIGH_RISK for a forced git push") {
        tool.ruleVerdict("""{"command":"git push --force origin main"}""") shouldBe RuleVerdict.HIGH_RISK
    }

    test("ruleVerdict is LOW_RISK for rm of a single file under a scratch path") {
        tool.ruleVerdict("""{"command":"rm /tmp/scratch-file.txt"}""") shouldBe RuleVerdict.LOW_RISK
    }

    test("ruleVerdict is UNKNOWN for rm of a single file outside a scratch path") {
        tool.ruleVerdict("""{"command":"rm important-file.txt"}""") shouldBe RuleVerdict.UNKNOWN
    }

    test("ruleVerdict is UNKNOWN for an ordinary command with no matching rule") {
        tool.ruleVerdict("""{"command":"npm install"}""") shouldBe RuleVerdict.UNKNOWN
    }

    // An unparseable call can't run: execute() decodes the same type and throws first. Prompting
    // for it only swallowed a scripted turn and hid the real parse error from the model. riskLevel
    // still fails closed (the ADR-027 grants probe depends on that); ruleVerdict no longer does.
    test("ruleVerdict lets an unparseable call through to fail with its parse error") {
        tool.ruleVerdict("not json") shouldBe RuleVerdict.LOW_RISK
        shouldThrowAny { runBlocking { tool.execute("not json") } }
    }

    context("fileWriteSubject: a command that only writes one workspace file") {
        fun target(command: String) = tool.fileWriteSubject("""{"command":${kotlinx.serialization.json.JsonPrimitive(command)}}""")?.text

        test("recognises cat heredocs, echo and printf, > and >>") {
            target("cat > f.txt <<'EOF'\nhello \$x `y`\nEOF") shouldBe "f.txt"
            target("cat <<EOF > dir/f.txt\nplain body\nEOF\n") shouldBe "dir/f.txt"
            target("cat >> f.txt <<\"END\"\nmore\nEND") shouldBe "f.txt"
            target("echo \"x\" > f.txt") shouldBe "f.txt"
            target("echo hi there >> ./a/../f.txt") shouldBe "f.txt"
            target("printf '%s\\n' '\$literal' > out.txt") shouldBe "out.txt"
        }

        test("rejects anything else") {
            listOf(
                "echo x | tee f.txt", "echo x > f.txt && rm y", "echo x > f.txt; ls", "echo \$(whoami) > f.txt",
                "echo `whoami` > f.txt", "echo \$HOME > f.txt", "echo x > \$OUT", "echo x > ../outside.txt",
                "echo x > /etc/passwd", "cat > /etc/hosts <<'EOF'\nx\nEOF", "cat > f <<EOF\n\$(rm -rf x)\nEOF",
                "cat > f <<EOF\nhome is \$HOME\nEOF", "cat > f <<'EOF'\nx\nEOF\nrm y", "echo x > ~/f.txt",
                "echo x > f.txt 2>&1", "rm f.txt", "echo x > C:/Users/me/.bashrc", "echo x > c:/f", "echo x>f.txt", "echo \"a\nb\" > f.txt > g.txt",
            ).forEach { target(it) shouldBe null }
        }

        test("a write into the workspace through a symlink pointing outside is rejected") {
            java.nio.file.Files.createSymbolicLink(root.resolve("out"), createTempDirectory("elsewhere"))
            target("echo x > out/f.txt") shouldBe null
        }

        test("ruleVerdict rates the path as write_file does") {
            tool.ruleVerdict("""{"command":"echo SECRET=1 > .env"}""") shouldBe RuleVerdict.HIGH_RISK
        }

        test("it still runs in bash") {
            runBlocking { tool.execute("""{"command":${kotlinx.serialization.json.JsonPrimitive("cat > f.txt <<'EOF'\nhi \$x\nEOF")}}""") }
            root.resolve("f.txt").toFile().readText() shouldBe "hi \$x\n"
        }
    }
})
