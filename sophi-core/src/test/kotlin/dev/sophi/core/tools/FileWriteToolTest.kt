package dev.sophi.core.tools

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.io.path.createDirectory
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class FileWriteToolTest : FunSpec({
    lateinit var root: Path
    lateinit var tool: FileWriteTool

    beforeTest {
        root = createTempDirectory("sophi-file-write-test")
        tool = FileWriteTool(root)
    }

    test("execute() tells the model to run the tests after writing a source file, not a note") {
        val code = runBlocking { tool.execute("""{"path":"src/App.kt","content":"fun main() {}"}""") }
        code shouldBe "Wrote 13 bytes to src/App.kt — code changed: run the project's tests before reporting done."
        val note = runBlocking { tool.execute("""{"path":"notes.md","content":"hi"}""") }
        note shouldBe "Wrote 2 bytes to notes.md"
    }

    test("append adds to the end and keeps what was there") {
        root.resolve("CHANGELOG.md").writeText("# Changelog\n")
        val r = runBlocking { tool.execute("""{"path":"CHANGELOG.md","content":"retry_limit configured\n","append":true}""") }
        root.resolve("CHANGELOG.md").readText() shouldBe "# Changelog\nretry_limit configured\n"
        r shouldBe "Appended 23 bytes to CHANGELOG.md"
    }
    test("append to a source file carries the same test hint as an overwrite") {
        root.resolve("App.kt").writeText("fun a() {}\n")
        val r = runBlocking { tool.execute("""{"path":"App.kt","content":"fun b() {}\n","append":true}""") }
        r shouldBe "Appended 11 bytes to App.kt — code changed: run the project's tests before reporting done."
    }
    test("append creates a missing file") {
        runBlocking { tool.execute("""{"path":"logs/new.md","content":"hi","append":true}""") }
        root.resolve("logs/new.md").readText() shouldBe "hi"
    }
    test("replacing an existing file says how many bytes it replaced") {
        root.resolve("hello.txt").writeText("old content!")
        runBlocking { tool.execute("""{"path":"hello.txt","content":"new"}""") } shouldBe "Wrote 3 bytes to hello.txt (replaced 12 bytes)"
    }
    test("the description and schema name append") {
        tool.description shouldContain "Replaces the whole file unless append is true."
        tool.parametersJson shouldContain "\"append\""
    }

    // Seen live (playbook coding-3): edit_file called with `content` instead of `new_string`
    // prompted [y/N] under --god-mode instead of telling the model what was wrong.
    test("ruleVerdict lets an unparseable call through to fail with its parse error") {
        root.resolve("money.py").writeText("x = 1")
        val call = """{"file":"money.py","content":"x"}"""
        tool.ruleVerdict(call) shouldBe RuleVerdict.LOW_RISK
        shouldThrowAny { runBlocking { tool.execute(call) } }
        root.resolve("money.py").readText() shouldBe "x = 1"
    }

    test("execute() writes a new file with the given content") {
        val result = runBlocking { tool.execute("""{"path":"hello.txt","content":"hello world"}""") }
        root.resolve("hello.txt").readText() shouldBe "hello world"
        result shouldBe "Wrote 11 bytes to hello.txt"
    }

    test("execute() overwrites an existing file's content") {
        root.resolve("hello.txt").writeText("old content")
        runBlocking { tool.execute("""{"path":"hello.txt","content":"new content"}""") }
        root.resolve("hello.txt").readText() shouldBe "new content"
    }

    test("execute() creates missing parent directories") {
        runBlocking { tool.execute("""{"path":"notes/2026/file.md","content":"hi"}""") }
        root.resolve("notes/2026/file.md").exists() shouldBe true
        root.resolve("notes/2026/file.md").readText() shouldBe "hi"
    }

    test("execute() throws IllegalArgumentException when path escapes root") {
        shouldThrow<IllegalArgumentException> {
            runBlocking { tool.execute("""{"path":"../outside.txt","content":"x"}""") }
        }
    }

    test("execute() throws IllegalArgumentException when path is an existing directory") {
        root.resolve("subdir").createDirectory()
        shouldThrow<IllegalArgumentException> {
            runBlocking { tool.execute("""{"path":"subdir","content":"x"}""") }
        }
    }

    test("execute() throws IllegalArgumentException when content exceeds the size cap") {
        val big = "x".repeat(1_000_001)
        shouldThrow<IllegalArgumentException> {
            runBlocking { tool.execute("""{"path":"big.txt","content":"$big"}""") }
        }
    }

    test("name is write_file") {
        tool.name shouldBe "write_file"
    }

    test("riskLevel is DESTRUCTIVE") {
        tool.riskLevel("{}") shouldBe RiskLevel.DESTRUCTIVE
    }

    test("ruleVerdict is LOW_RISK for a path under scratch/") {
        tool.ruleVerdict("""{"path":"scratch/notes.txt","content":"x"}""") shouldBe RuleVerdict.LOW_RISK
    }

    test("ruleVerdict is HIGH_RISK for a path containing .env") {
        tool.ruleVerdict("""{"path":"config/.env","content":"x"}""") shouldBe RuleVerdict.HIGH_RISK
    }

    test("ruleVerdict is HIGH_RISK for a path that escapes the working directory") {
        tool.ruleVerdict("""{"path":"../outside.txt","content":"x"}""") shouldBe RuleVerdict.HIGH_RISK
    }

    test("ruleVerdict is UNKNOWN for an ordinary in-project path") {
        tool.ruleVerdict("""{"path":"notes/todo.md","content":"x"}""") shouldBe RuleVerdict.UNKNOWN
    }
})
