package dev.sophi.cli

import dev.sophi.core.permissions.PermissionRules
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private fun Path.put(rel: String, text: String) = resolve(rel).also { it.parent.createDirectories(); it.writeText(text) }

class HooksCommandTest : FunSpec({
    test("list shows loaded hooks, skipped ones with the reason, and untrusted project files; trust turns them on") {
        val home = tempdir().toPath(); val proj = tempdir().toPath()
        home.put(".claude/settings.json", """{"hooks":{
            "PreToolUse":[{"matcher":"Bash","hooks":[{"type":"command","command":"./guard.sh"}]}],
            "Notification":[{"hooks":[{"type":"command","command":"say hi"}]}]}}""")
        proj.put(".codex/hooks.json", """{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"ding"}]}]}}""")
        val dirs = HookDirs(home, home.resolve(".codex"), proj, home.resolve(".sophi/permissions-trust.json"))

        val out = StringBuilder()
        HooksList(dirs) { out.appendLine(it) }.run()
        out.toString() shouldContain "Claude Code, user, off: user hooks are off; turn on with --other-agent-user-hooks or the other-agent-user-hooks setting"
        out.toString() shouldContain "PreToolUse [Bash] -> before a tool: ./guard.sh"
        out.toString() shouldContain "skipped: Notification: SoPhi has no matching event"
        out.toString() shouldContain "Codex, project, not trusted"

        val trusted = StringBuilder()
        HooksTrust(dirs) { trusted.appendLine(it) }.run()
        trusted.toString() shouldContain "Trusted"
        val after = StringBuilder()
        HooksList(dirs.copy(userHooks = true)) { after.appendLine(it) }.run()
        after.toString() shouldNotContain "not trusted"
        after.toString() shouldNotContain "user hooks are off"
        HooksTrust(dirs) { trusted.appendLine(it) }.run()
        trusted.toString() shouldContain "Nothing to trust"
    }

    test("no files: says where it looked") {
        val home = tempdir().toPath()
        val out = StringBuilder()
        HooksList(HookDirs(home, home.resolve(".codex"), home, home.resolve("t.json"))) { out.appendLine(it) }.run()
        out.toString() shouldContain "No Claude Code or Codex hooks"
    }

    test("user hooks are off by default: not run, and the start notice says how to turn them on") {
        val home = tempdir().toPath(); val proj = tempdir().toPath()
        home.put(".claude/settings.json", """{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"a"}]}]}}""")
        proj.put(".claude/settings.json", """{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"b"}]}]}}""")
        val dirs = HookDirs(home, home.resolve(".codex"), proj, home.resolve("t.json"))
        val off = loadForeignHooks(dirs)
        off.hooks shouldBe emptyList()
        off.notice!! shouldContain "1 user hook file(s) (${home.resolve(".claude/settings.json")}) are off"
        off.notice!! shouldContain "--other-agent-user-hooks"
        off.notice!! shouldContain "sophi hooks trust"

        val on = loadForeignHooks(dirs.copy(userHooks = true))
        on.hooks.map { it.command } shouldBe listOf("a")
        on.notice!! shouldNotContain "user hook"
        on.notice!! shouldContain "sophi hooks trust"
        PermissionRules.trustContent(home.resolve("t.json"), proj.resolve(".claude/settings.json"))
        loadForeignHooks(dirs).let { it.hooks.map { h -> h.command } shouldBe listOf("b"); it.notice!! shouldNotContain "trust" }
        loadForeignHooks(dirs.copy(userHooks = true)).notice shouldBe null
    }
})
