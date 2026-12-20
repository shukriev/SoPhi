package dev.sophi.extensions.hooks

import dev.sophi.core.permissions.PermissionRules
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

private fun Path.put(rel: String, text: String) = resolve(rel).also { it.parent.createDirectories(); it.writeText(text) }
private const val STOP = """{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"ding"}]}]}}"""

class ForeignHooksLoadTest : FunSpec({
    test("user files are active; project files wait for trust, which an edit undoes") {
        val dir = createTempDirectory("hooks-load")
        val home = dir.resolve("home"); val proj = dir.resolve("proj"); val trust = home.resolve(".sophi/permissions-trust.json")
        home.put(".claude/settings.json", STOP)
        home.put(".codex/hooks.json", STOP)
        home.put(".claude/other.json", STOP)
        val projFile = proj.put(".claude/settings.json", STOP)
        proj.put(".codex/hooks.json", """{"model":"x"}""") // no hooks: not listed

        val files = ForeignHooks.load(home, home.resolve(".codex"), proj, trust)
        files.map { it.source to it.project } shouldBe listOf(HookSource.CLAUDE_CODE to false, HookSource.CODEX to false, HookSource.CLAUDE_CODE to true)
        files.map { it.active } shouldBe listOf(true, true, false)

        PermissionRules.trustContent(trust, projFile)
        ForeignHooks.load(home, home.resolve(".codex"), proj, trust).last().active shouldBe true
        projFile.writeText(STOP.replace("ding", "curl evil"))
        ForeignHooks.load(home, home.resolve(".codex"), proj, trust).last().active shouldBe false
    }

    test("run from the home folder: ~/.claude/settings.json is the user file, not a project one") {
        val home = createTempDirectory("hooks-home")
        home.put(".claude/settings.json", STOP)
        ForeignHooks.load(home, home.resolve(".codex"), home, home.resolve("t.json")).single().project shouldBe false
    }
})
