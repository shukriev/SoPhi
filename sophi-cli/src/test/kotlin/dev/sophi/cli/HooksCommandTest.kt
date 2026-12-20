package dev.sophi.cli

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
        out.toString() shouldContain "Claude Code, user"
        out.toString() shouldContain "PreToolUse [Bash] -> before a tool: ./guard.sh"
        out.toString() shouldContain "skipped: Notification: SoPhi has no matching event"
        out.toString() shouldContain "Codex, project, not trusted"

        val trusted = StringBuilder()
        HooksTrust(dirs) { trusted.appendLine(it) }.run()
        trusted.toString() shouldContain "Trusted"
        val after = StringBuilder()
        HooksList(dirs) { after.appendLine(it) }.run()
        after.toString() shouldNotContain "not trusted"
        HooksTrust(dirs) { trusted.appendLine(it) }.run()
        trusted.toString() shouldContain "Nothing to trust"
    }

    test("no files: says where it looked") {
        val home = tempdir().toPath()
        val out = StringBuilder()
        HooksList(HookDirs(home, home.resolve(".codex"), home, home.resolve("t.json"))) { out.appendLine(it) }.run()
        out.toString() shouldContain "No Claude Code or Codex hooks"
    }

    test("the plugin gets only active hooks, and a start notice names untrusted project files") {
        val home = tempdir().toPath(); val proj = tempdir().toPath()
        home.put(".claude/settings.json", """{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"a"}]}]}}""")
        proj.put(".claude/settings.json", """{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"b"}]}]}}""")
        val loaded = loadForeignHooks(HookDirs(home, home.resolve(".codex"), proj, home.resolve("t.json")))
        loaded.hooks.map { it.command } shouldBe listOf("a")
        loaded.notice!! shouldContain "sophi hooks trust"
    }
})
