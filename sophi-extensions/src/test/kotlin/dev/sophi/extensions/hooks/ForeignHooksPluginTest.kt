package dev.sophi.extensions.hooks

import dev.sophi.core.agent.HookResult
import dev.sophi.extensions.HookContext
import dev.sophi.extensions.HookPoint
import dev.sophi.extensions.PluginRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun hook(event: String, matcher: String? = null, command: String = "x", timeout: Long = 60) =
    ForeignHook(Path.of("/u/.claude/settings.json"), HookSource.CLAUDE_CODE, event, ForeignHooks.EVENTS.getValue(event), matcher, command, timeoutSeconds = timeout)

class ForeignHooksPluginTest : FunSpec({
    val cwd = Path.of("/work").toAbsolutePath()

    test("PreToolUse: a deny vetoes the call and the hook gets Claude-shaped input; other tools don't run it") {
        val seen = mutableListOf<String>()
        val plugin = ForeignHooksPlugin(listOf(hook("PreToolUse", "Bash")), cwd, {}) { _, stdin -> seen += stdin; HookAnswer(block = "no rm -rf") }
        val reg = PluginRegistry().register(plugin)
        reg.beforeTool("s", "bash", """{"command":"rm -rf /"}""") shouldBe HookResult.Veto("A hook (Claude Code) blocked this: no rm -rf")
        reg.beforeTool("s", "read_file", """{"path":"a"}""") shouldBe HookResult.Continue
        seen.size shouldBe 1
        val input = Json.parseToJsonElement(seen.single()).jsonObject
        input["hook_event_name"]!!.jsonPrimitive.content shouldBe "PreToolUse"
        input["tool_name"]!!.jsonPrimitive.content shouldBe "Bash"
        input["session_id"]!!.jsonPrimitive.content shouldBe "s"
        input["tool_input"]!!.jsonObject["command"]!!.jsonPrimitive.content shouldBe "rm -rf /"
    }

    test("PreToolUse: updatedInput rewrites the SoPhi arguments; additionalContext waits for the next message") {
        val plugin = ForeignHooksPlugin(listOf(hook("PreToolUse", "Edit")), cwd, {}) { _, _ ->
            HookAnswer(rewrite = Json.parseToJsonElement("""{"file_path":"/work/b","old_string":"a","new_string":"c"}"""), context = "style guide: tabs")
        }
        val r = PluginRegistry().register(plugin).beforeTool("s", "edit_file", """{"path":"b","old_string":"a","new_string":"b"}""")
        r.shouldBeInstanceOf<HookResult.Rewrite>()
        Json.parseToJsonElement(r.argumentsJson).jsonObject["new_string"]!!.jsonPrimitive.content shouldBe "c"
        plugin.contribute("s", "next")!! shouldContain "style guide: tabs"
        plugin.contribute("s", "again") shouldBe null
    }

    test("PermissionRequest deny denies the confirmation") {
        val plugin = ForeignHooksPlugin(listOf(hook("PermissionRequest")), cwd, {}) { _, _ -> HookAnswer(block = "not on main") }
        PluginRegistry().register(plugin).denies("s", dev.sophi.core.tools.ConfirmationRequest("c1", "bash", "{}", dev.sophi.core.tools.RiskLevel.DESTRUCTIVE)) shouldBe
            "A hook (Claude Code) denied this: not on main"
    }

    test("UserPromptSubmit context reaches this message; a block tells the model not to act") {
        var answer = HookAnswer(context = "branch: main")
        val plugin = ForeignHooksPlugin(listOf(hook("UserPromptSubmit")), cwd, {}) { _, _ -> answer }
        val reg = PluginRegistry().register(plugin)
        reg.dispatch(HookPoint.BEFORE_TURN, HookContext("s", userInput = "hi"))
        reg.collectContext("s", "hi").single() shouldContain "branch: main"
        answer = HookAnswer(block = "secrets in prompt")
        reg.dispatch(HookPoint.BEFORE_TURN, HookContext("s", userInput = "my key is x"))
        reg.collectContext("s", "my key is x").single() shouldContain "blocked"
    }

    test("PostToolUse feedback and SessionStart context go to the next message; Stop block and failures warn") {
        val warnings = mutableListOf<String>()
        val plugin = ForeignHooksPlugin(listOf(hook("PostToolUse", "Write"), hook("SessionStart"), hook("Stop")), cwd, { warnings += it }) { h, _ ->
            when (h.event) {
                "PostToolUse" -> HookAnswer(block = "lint failed")
                "SessionStart" -> HookAnswer(context = "open issues: 3")
                else -> HookAnswer(block = "tests not run", warning = "exited 1")
            }
        }
        val reg = PluginRegistry().register(plugin)
        reg.dispatch(HookPoint.ON_SESSION_START, HookContext("s"))
        reg.afterTool("s", "write_file", """{"path":"a","content":"b"}""", "ok", false, 1)
        reg.dispatch(HookPoint.AFTER_TURN, HookContext("s", userInput = "u", assistantReply = "done"))
        val ctx = plugin.contribute("s", "next")!!
        ctx shouldContain "open issues: 3"
        ctx shouldContain "lint failed"
        warnings.joinToString() shouldContain "tests not run"
        warnings.joinToString() shouldContain "exited 1"
    }

    test("a real command: stdin in, exit 2 blocks with stderr, a slow hook times out").config(enabled = !ForeignHooks.windows) {
        // Unix only: these commands are sh text. The Windows shell choice is covered in ForeignHooksTest.
        val dir = createTempDirectory("hooks")
        val block = hook("PreToolUse", "Bash", """grep -q 'rm -rf' && { echo "no rm -rf" >&2; exit 2; }; exit 0""")
        runHook(block, """{"tool_input":{"command":"rm -rf /"}}""", dir).block shouldBe "no rm -rf"
        runHook(block, """{"tool_input":{"command":"ls"}}""", dir).block shouldBe null
        runHook(hook("UserPromptSubmit", command = "echo \"\$CLAUDE_PROJECT_DIR\""), "{}", dir).context shouldBe dir.toString()
        val slow = runHook(hook("Stop", command = "sleep 5", timeout = 1), "{}", dir)
        slow.warning!! shouldContain "timed out"
    }

    test("a hook that ignores a big stdin still times out on time").config(enabled = !ForeignHooks.windows) {
        // Unix only: sh text. 1 MB is far over any pipe buffer, so a blocking write would hang until sleep ends.
        val started = System.nanoTime()
        val slow = runHook(hook("PostToolUse", command = "sleep 10", timeout = 1), "x".repeat(1_000_000), createTempDirectory("hooks"))
        slow.warning!! shouldContain "timed out"
        ((System.nanoTime() - started) / 1_000_000_000 < 5) shouldBe true
    }
})
