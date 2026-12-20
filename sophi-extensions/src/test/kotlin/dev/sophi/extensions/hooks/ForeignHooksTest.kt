package dev.sophi.extensions.hooks

import dev.sophi.extensions.HookPoint
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val f = Path.of("/p/.claude/settings.json")
private fun parse(json: String, source: HookSource = HookSource.CLAUDE_CODE) = ForeignHooks.parse(json, f, source)

class ForeignHooksTest : FunSpec({
    test("events map to SoPhi hook points; a command keeps its matcher and timeout") {
        val p = parse("""{"hooks":{
            "PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"./check.sh","timeout":5}]}],
            "PostToolUse":[{"matcher":"Edit|Write","hooks":[{"type":"command","command":"fmt"}]}],
            "UserPromptSubmit":[{"hooks":[{"type":"command","command":"ctx"}]}],
            "SessionStart":[{"matcher":"startup","hooks":[{"type":"command","command":"hi"}]}],
            "Stop":[{"hooks":[{"type":"command","command":"ding"}]}]}}""")
        p.hooks.map { it.event to it.point } shouldContainExactly listOf(
            "PreToolUse" to HookPoint.BEFORE_TOOL, "PostToolUse" to HookPoint.AFTER_TOOL,
            "UserPromptSubmit" to HookPoint.BEFORE_TURN, "SessionStart" to HookPoint.ON_SESSION_START, "Stop" to HookPoint.AFTER_TURN)
        p.hooks[0].timeoutSeconds shouldBe 5
        p.hooks[1].timeoutSeconds shouldBe 60
        p.skipped shouldBe emptyList()
    }

    test("Codex default timeout is 600 and commandWindows is kept") {
        val p = parse("""{"hooks":{"PreToolUse":[{"matcher":"^Bash$","hooks":[{"type":"command","command":"a","commandWindows":"py -3 a.py"}]}]}}""", HookSource.CODEX)
        p.hooks.single().timeoutSeconds shouldBe 600
        p.hooks.single().commandWindows shouldBe "py -3 a.py"
    }

    test("unknown events, non-command handlers and unknown tools are reported, never dropped silently") {
        val p = parse("""{"hooks":{
            "SubagentStop":[{"hooks":[{"type":"command","command":"x"}]}],
            "PreToolUse":[{"matcher":"NotebookEdit","hooks":[{"type":"command","command":"y"}]},
                          {"matcher":"Bash","hooks":[{"type":"prompt","prompt":"is it safe?"}]},
                          {"matcher":"Edit|MultiEdit","hooks":[{"type":"command","command":"z"}]},
                          {"matcher":"([","hooks":[{"type":"command","command":"w"}]}],
            "SessionStart":[{"matcher":"resume","hooks":[{"type":"command","command":"r"}]}]}}""")
        p.hooks.map { it.command } shouldContainExactly listOf("z")
        p.skipped shouldHaveSize 5
        p.skipped[0] shouldContain "SubagentStop"
        p.skipped.joinToString() shouldContain "NotebookEdit"
        p.skipped.joinToString() shouldContain "prompt"
        p.skipped.joinToString() shouldContain "resume"
        p.notes.joinToString() shouldContain "MultiEdit"
    }

    test("disableAllHooks and a malformed file are reported") {
        parse("""{"disableAllHooks":true,"hooks":{"Stop":[{"hooks":[{"type":"command","command":"x"}]}]}}""").let {
            it.hooks shouldBe emptyList(); it.skipped.single() shouldContain "disableAllHooks"
        }
        parse("{nope").skipped.single() shouldContain "could not read"
    }

    test("tool names: matchers see the Claude Code name and the SoPhi name") {
        ForeignHooks.toolMatches("Bash", "bash") shouldBe true
        ForeignHooks.toolMatches("bash", "bash") shouldBe true
        ForeignHooks.toolMatches("Edit|Write", "write_file") shouldBe true
        ForeignHooks.toolMatches("Edit", "apply_patch") shouldBe true
        ForeignHooks.toolMatches("Bash", "bash_output") shouldBe false
        ForeignHooks.toolMatches("mcp__github__.*", "github__create_issue") shouldBe true
        ForeignHooks.toolMatches("*", "anything") shouldBe true
        ForeignHooks.toolMatches(null, "anything") shouldBe true
        ForeignHooks.claudeName("read_file") shouldBe "Read"
        ForeignHooks.claudeName("todo") shouldBe "todo"
    }

    test("tool input gets Claude field names and an absolute file_path; a rewrite maps back") {
        val cwd = Path.of("/work").toAbsolutePath()
        val input = ForeignHooks.toolInput("edit_file", """{"path":"a.txt","old_string":"x","new_string":"y"}""", cwd)
        input["file_path"]!!.jsonPrimitive.content shouldBe cwd.resolve("a.txt").toString()
        input["old_string"]!!.jsonPrimitive.content shouldBe "x"
        ForeignHooks.toolInput("apply_patch", """{"patch":"P"}""", cwd)["command"]!!.jsonPrimitive.content shouldBe "P"

        val back = Json.parseToJsonElement(ForeignHooks.fromToolInput("edit_file",
            Json.parseToJsonElement("""{"file_path":"/work/b.txt","old_string":"x","new_string":"z"}""").jsonObject)).jsonObject
        back["path"]!!.jsonPrimitive.content shouldBe "/work/b.txt"
        back.containsKey("file_path") shouldBe false
        Json.parseToJsonElement(ForeignHooks.fromToolInput("apply_patch",
            Json.parseToJsonElement("""{"command":"Q"}""").jsonObject)).jsonObject["patch"]!!.jsonPrimitive.content shouldBe "Q"
    }

    test("shell on macOS: sh -c") {
        ForeignHooks.shell(windows = false, "echo hi", null, gitBash = null) shouldBe listOf("sh", "-c", "echo hi")
    }
    test("shell on Linux: sh -c, commandWindows ignored") {
        ForeignHooks.shell(windows = false, "echo hi", "echo win", gitBash = null) shouldBe listOf("sh", "-c", "echo hi")
    }
    test("shell on Windows: commandWindows, else Git Bash, else cmd") {
        ForeignHooks.shell(windows = true, "echo hi", "py -3 a.py", gitBash = "C:\\Git\\bin\\bash.exe") shouldBe listOf("cmd.exe", "/d", "/s", "/c", "py -3 a.py")
        ForeignHooks.shell(windows = true, "echo hi", null, gitBash = "C:\\Git\\bin\\bash.exe") shouldBe listOf("C:\\Git\\bin\\bash.exe", "-c", "echo hi")
        ForeignHooks.shell(windows = true, "echo hi", null, gitBash = null) shouldBe listOf("cmd.exe", "/d", "/s", "/c", "echo hi")
    }
    test("Git Bash is found on PATH, never the WSL launcher in System32") {
        val sep = ";"
        ForeignHooks.gitBashOn("C:\\Windows\\System32${sep}C:\\Program Files\\Git\\bin", sep) { it.endsWith("bash.exe") } shouldBe "C:\\Program Files\\Git\\bin\\bash.exe"
        ForeignHooks.gitBashOn("C:\\Windows\\System32", sep) { true } shouldBe null
    }

    test("answers: exit 2 blocks with stderr; JSON deny, block and context; plain text is context only where it counts") {
        ForeignHooks.answer("PreToolUse", 2, "", "no rm\n").block shouldBe "no rm"
        ForeignHooks.answer("PreToolUse", 0, """{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"nope"}}""", "").block shouldBe "nope"
        ForeignHooks.answer("PostToolUse", 0, """{"decision":"block","reason":"lint failed"}""", "").block shouldBe "lint failed"
        ForeignHooks.answer("PermissionRequest", 0, """{"hookSpecificOutput":{"decision":{"behavior":"deny","message":"m"}}}""", "").block shouldBe "m"
        ForeignHooks.answer("UserPromptSubmit", 0, """{"hookSpecificOutput":{"additionalContext":"branch main"}}""", "").context shouldBe "branch main"
        ForeignHooks.answer("UserPromptSubmit", 0, "today is Monday\n", "").context shouldBe "today is Monday"
        ForeignHooks.answer("PreToolUse", 0, "chatter", "").context shouldBe null
        (ForeignHooks.answer("PreToolUse", 0, """{"hookSpecificOutput":{"updatedInput":{"command":"ls"}}}""", "").rewrite as JsonObject)["command"]!!.jsonPrimitive.content shouldBe "ls"
        ForeignHooks.answer("PreToolUse", 1, "", "oops").let { it.block shouldBe null; it.warning!! shouldContain "oops" }
        ForeignHooks.answer("Stop", 0, """{"systemMessage":"saved"}""", "").warning shouldBe "saved"
    }
})
