package dev.sophi.core.permissions

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText

class ContentTrustTest : FunSpec({
    test("a file is untrusted until trusted, and again after an edit; project allow trust is kept") {
        val dir = createTempDirectory("sophi-trust")
        val trust = dir.resolve("home/permissions-trust.json")
        val hooks = dir.resolve("proj/.claude/settings.json").also { it.parent.createDirectories(); it.writeText("{\"hooks\":{}}") }
        val perms = dir.resolve("proj/.sophi/permissions.json").also { it.parent.createDirectories() }
        perms.writeText("""[{"tool":"bash","pattern":"ls","effect":"allow"}]""")
        PermissionRules.load(dir.resolve("home/permissions.json"), perms, trust).trustProject()

        PermissionRules.contentTrusted(trust, hooks) shouldBe false
        PermissionRules.trustContent(trust, hooks)
        PermissionRules.contentTrusted(trust, hooks) shouldBe true
        hooks.writeText("{\"hooks\":{\"Stop\":[]}}")
        PermissionRules.contentTrusted(trust, hooks) shouldBe false
        PermissionRules.load(dir.resolve("home/permissions.json"), perms, trust).untrusted.size shouldBe 0
    }

    test("a missing file is never trusted") {
        val dir = createTempDirectory("sophi-trust")
        PermissionRules.contentTrusted(dir.resolve("t.json"), dir.resolve("nope.json")) shouldBe false
    }
})
