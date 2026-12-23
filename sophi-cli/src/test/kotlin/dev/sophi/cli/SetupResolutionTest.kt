package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.core.credentials.CredentialStore
import dev.sophi.sdk.ModelSetup
import dev.sophi.sdk.ModelSetups
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

private class Creds : CredentialStore {
    val map = mutableMapOf<String, String>()
    override fun get(name: String, actor: String) = map[name]
    override fun set(name: String, value: String, actor: String) { map[name] = value }
    override fun remove(name: String, actor: String) { map.remove(name) }
    override fun names(actor: String) = map.keys.sorted()
}

class SetupResolutionTest : FunSpec({
    val creds = Creds()
    lateinit var setups: ModelSetups
    val warnings = mutableListOf<String>()

    beforeTest {
        creds.map.clear(); warnings.clear()
        setups = ModelSetups(tempdir().toPath().resolve("setups.json"), creds) {}
        setups.save(ModelSetup("work", "openai-compat", "https://w/v1", "gpt"), "tok-w")
        setups.save(ModelSetup("local1", "local", null, "qwen"), null)
    }

    fun pick(
        setup: String?, model: String? = null, apiKey: String? = null,
        flagged: Set<String> = emptySet(), legacySaved: Set<String> = emptySet(), envKey: String? = null,
    ) = pickProvider(setup, setups, "local", null, model, apiKey, flagged, legacySaved, { warnings += it }, envKey)

    test("no setup: the inputs pass through unchanged (today's path)") {
        pickProvider(null, setups, "claude", "u", "m", "k", emptySet(), setOf("model"), { warnings += it }, "e") shouldBe
            ProviderPick("claude", "u", "m", "k", null)
        warnings.shouldBeEmpty()
    }

    test("a setup gives provider, URL, model and its stored token") {
        pick("work") shouldBe ProviderPick("openai-compat", "https://w/v1", "gpt", "tok-w", "work")
    }

    test("a --model flag beats the setup's model") {
        pick("work", model = "x", flagged = setOf("model")) shouldBe ProviderPick("openai-compat", "https://w/v1", "x", "tok-w", "work")
    }

    test("legacy saved provider settings are ignored, with a warning") {
        pick("work", legacySaved = setOf("base-url")) shouldBe ProviderPick("openai-compat", "https://w/v1", "gpt", "tok-w", "work")
        warnings shouldBe listOf("settings: provider/base-url/model are ignored while setup=work")
    }

    test("--api-key beats the stored token") {
        pick("work", apiKey = "flag-key").apiKey shouldBe "flag-key"
    }

    test("an unknown setup is refused, listing the saved ones") {
        shouldThrow<UsageError> { pick("nope") }.message!! shouldContain "work"
    }

    test("a token missing from the store is refused") {
        creds.map.remove("work")
        val e = shouldThrow<UsageError> { pick("work") }
        e.message!! shouldContain "The token for work isn't in"
        e.message!! shouldContain "sophi setup add work"
    }

    test("a token missing from the store falls back to SOPHI_API_KEY") {
        creds.map.remove("work")
        pick("work", envKey = "e").apiKey shouldBe "e"
    }

    test("a setup with no token still takes SOPHI_API_KEY, as today") {
        pick("local1", envKey = "e").apiKey shouldBe "e"
    }

    test("a pick never carries another setup's token") {
        pick("local1").apiKey shouldBe null
        creds.map["local1"] = "tok-l" // an orphan: the file says local1 has no token
        pick("work").apiKey shouldBe "tok-w"
        pick("local1").apiKey shouldBe null
    }

    test("a flag that moves to another server drops the stored token") {
        pick("work", flagged = setOf("base-url")).let { it.baseUrl shouldBe null; it.apiKey shouldBe null }
    }

    test("nothingConfigured") {
        nothingConfigured(null, emptySet(), emptySet()) shouldBe true
        nothingConfigured("work", emptySet(), emptySet()) shouldBe false
        nothingConfigured(null, setOf("model"), emptySet()) shouldBe false
        nothingConfigured(null, emptySet(), setOf("base-url")) shouldBe false
        nothingConfigured(null, setOf("max-tokens"), emptySet()) shouldBe true
    }
})
