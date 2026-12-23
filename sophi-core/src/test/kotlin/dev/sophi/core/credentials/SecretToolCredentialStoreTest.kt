package dev.sophi.core.credentials

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

private class FakeSecretTool(var reply: Pair<Int, String> = 0 to "") {
    val calls = mutableListOf<Pair<List<String>, String>>()
    val run: (List<String>, String) -> Pair<Int, String> = { args, stdin -> calls += args to stdin; reply }
}

private val SEARCH = """
[/org/freedesktop/secrets/collection/login/1]
label = SoPhi: cloudflare
created = 2026-12-23 10:00:00
attribute.account = cloudflare
attribute.service = dev.sophi.credentials
[/org/freedesktop/secrets/collection/login/2]
label = SoPhi: alice/gh
attribute.service = dev.sophi.credentials
attribute.account = alice/gh
""".trimIndent()

class SecretToolCredentialStoreTest : FunSpec({

    test("set sends the value on stdin only") {
        val tool = FakeSecretTool()
        val value = """a"b ${'$'}c\d e"""
        SecretToolCredentialStore(run = tool.run).set("gh", value)
        val (args, stdin) = tool.calls.single()
        args shouldBe listOf("secret-tool", "store", "--label=SoPhi: gh", "service", "dev.sophi.credentials", "account", "gh")
        stdin shouldBe value
        args.forEach { it shouldNotContain value }
    }

    test("set refuses line breaks and NUL before running anything") {
        val tool = FakeSecretTool()
        for (bad in listOf("a\nb", "a\rb", "a\u0000b")) {
            shouldThrow<IllegalArgumentException> { SecretToolCredentialStore(run = tool.run).set("k", bad) }
                .message shouldBe "A secret can't contain line breaks."
        }
        tool.calls shouldBe emptyList()
    }

    test("a failing store throws") {
        val tool = FakeSecretTool(1 to "no keyring\n")
        shouldThrow<IllegalStateException> { SecretToolCredentialStore(run = tool.run).set("k", "v") }
            .message!! shouldContain "Couldn't save it in the secret store: no keyring"
    }

    test("get returns the value and masks it; exit 1 is null") {
        val tool = FakeSecretTool(0 to "tok-123456789")
        val mask = SecretMask()
        SecretToolCredentialStore(mask = mask, run = tool.run).get("gh") shouldBe "tok-123456789"
        tool.calls.single().first shouldBe listOf("secret-tool", "lookup", "service", "dev.sophi.credentials", "account", "gh")
        mask.mask("x tok-123456789") shouldBe "x [REDACTED:secret]"
        SecretToolCredentialStore(run = FakeSecretTool(1 to "").run).get("gh") shouldBe null
    }

    test("get is null on any non-zero exit") {
        SecretToolCredentialStore(run = FakeSecretTool(2 to "tok-123456789").run).get("gh") shouldBe null
    }

    test("names is empty on a non-zero exit") {
        SecretToolCredentialStore(run = FakeSecretTool(1 to SEARCH).run).names() shouldBe emptyList()
    }

    test("remove clears the entry") {
        val tool = FakeSecretTool()
        SecretToolCredentialStore(run = tool.run).remove("gh")
        tool.calls.single().first shouldBe listOf("secret-tool", "clear", "service", "dev.sophi.credentials", "account", "gh")
    }

    test("names filters by actor and sorts") {
        val tool = FakeSecretTool(0 to SEARCH)
        val store = SecretToolCredentialStore(run = tool.run)
        store.names() shouldBe listOf("cloudflare")
        store.names("alice") shouldBe listOf("gh")
        tool.calls.first().first shouldBe listOf("secret-tool", "search", "--all", "--unlock", "service", "dev.sophi.credentials")
    }

    test("an actor prefixes the account") {
        val tool = FakeSecretTool()
        SecretToolCredentialStore(run = tool.run).set("gh", "v", "alice")
        tool.calls.single().first.last() shouldBe "alice/gh"
    }
})
