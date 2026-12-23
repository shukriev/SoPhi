package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.core.agent.AgentDefinition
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
    lateinit var file: java.nio.file.Path
    val warnings = mutableListOf<String>()

    beforeTest {
        creds.map.clear(); warnings.clear()
        file = tempdir().toPath().resolve("setups.json")
        setups = ModelSetups(file, creds) {}
        setups.save(ModelSetup("work", "openai-compat", "https://w/v1", "gpt"), "tok-w")
        setups.save(ModelSetup("local1", "local", null, "qwen"), null)
    }

    fun pick(
        setup: String?, model: String? = null, apiKey: String? = null,
        flagged: Set<String> = emptySet(), legacySaved: Set<String> = emptySet(), envKey: String? = null,
        type: String = "local", profile: AgentDefinition? = null,
    ) = pickProvider(setup, setups, type, null, model, apiKey, flagged, legacySaved, { warnings += it }, envKey, profile)
    fun profile(provider: String? = null, model: String? = null) = AgentDefinition("p", "d", "", emptyList(), model = model, provider = provider)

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

    test("a --provider flag that moves away drops the stored token") {
        pick("work", type = "claude", flagged = setOf("provider")) shouldBe ProviderPick("claude", null, "gpt", null, "work")
    }

    test("a profile that moves to another provider never gets the setup's token") {
        pick("work", profile = profile(provider = "claude")) shouldBe ProviderPick("claude", null, "gpt", null, "work")
        pick("work", profile = profile(provider = "claude"), envKey = "e").apiKey shouldBe "e"
    }

    test("a profile that keeps the setup's server keeps its token, and its model beats the setup's") {
        pick("work", profile = profile(model = "pm")) shouldBe ProviderPick("openai-compat", "https://w/v1", "pm", "tok-w", "work")
    }

    test("no setup: a profile still applies, the key passes through") {
        pick(null, apiKey = "k", profile = profile(provider = "claude", model = "c")) shouldBe ProviderPick("claude", null, "c", "k", null)
    }

    test("a setup with no base URL never sends its token to whatever local server is found; claude needs none") {
        setups.save(ModelSetup("lan", "local", null, "q"), "tok-lan")
        pick("lan") shouldBe ProviderPick("local", null, "q", null, "lan")
        setups.save(ModelSetup("anth", "claude", null, "sonnet"), "tok-a")
        pick("anth").apiKey shouldBe "tok-a"
    }

    test("with no secret store on this machine, a token setup says so") {
        setups = ModelSetups(file, null) {}
        val e = shouldThrow<UsageError> { pick("work") }
        e.message!! shouldContain "no secret store"
        e.message!! shouldContain "SOPHI_API_KEY"
        pick("work", envKey = "e").apiKey shouldBe "e"
    }

    test("nothingConfigured") {
        nothingConfigured(null, emptySet(), emptySet()) shouldBe true
        nothingConfigured("work", emptySet(), emptySet()) shouldBe false
        nothingConfigured(null, setOf("model"), emptySet()) shouldBe false
        nothingConfigured(null, emptySet(), setOf("base-url")) shouldBe false
        nothingConfigured(null, setOf("max-tokens"), emptySet()) shouldBe true
        nothingConfigured(null, emptySet(), emptySet(), profile(provider = "claude")) shouldBe false
        nothingConfigured(null, emptySet(), emptySet(), profile(model = "m")) shouldBe false
        nothingConfigured(null, emptySet(), emptySet(), profile()) shouldBe true
    }

    test("wizardAllowed: only an interactive terminal session with nothing configured") {
        wizardAllowed("interactive", serving = false, nothingConfigured = true, terminal = true) shouldBe true
        wizardAllowed("rpc", serving = false, nothingConfigured = true, terminal = true) shouldBe false
        wizardAllowed("acp", serving = false, nothingConfigured = true, terminal = true) shouldBe false
        wizardAllowed("interactive", serving = true, nothingConfigured = true, terminal = true) shouldBe false
        wizardAllowed("interactive", serving = false, nothingConfigured = true, terminal = false) shouldBe false
        // a selected setup (or flag, setting or profile) makes nothingConfigured false
        wizardAllowed("interactive", serving = false, nothingConfigured = nothingConfigured("work", emptySet(), emptySet()), terminal = true) shouldBe false
    }
})

class SetupHintTest : FunSpec({
    test("a setup whose server doesn't answer at start points at the other setups; no setup keeps the error as it was") {
        val e = UsageError("Cannot reach http://w/v1")
        withSetupHint(e, "work").message shouldBe "Cannot reach http://w/v1\n/models or `sophi setup default` picks another setup"
        withSetupHint(e, null) shouldBe e
    }
})

