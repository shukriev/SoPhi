package dev.sophi.cli

import com.github.ajalt.clikt.testing.test
import dev.sophi.ai.providers.LocalServer
import dev.sophi.ai.providers.LocalServerKind
import dev.sophi.ai.providers.ModelList
import dev.sophi.sdk.ModelSetup
import dev.sophi.sdk.ModelSetups
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class SetupWizardTest : FunSpec({
    lateinit var creds: MemoryCredentials
    lateinit var setups: ModelSetups
    lateinit var settings: CliSettingsStore
    val out = mutableListOf<String>()
    val prompts = mutableListOf<String>()
    val fetched = mutableListOf<Pair<String, String?>>()
    var localRuns = 0

    beforeTest {
        out.clear(); prompts.clear(); fetched.clear(); localRuns = 0
        creds = MemoryCredentials()
        val dir = tempdir().toPath()
        setups = ModelSetups(dir.resolve("setups.json"), creds) {}
        settings = CliSettingsStore(dir.resolve("settings.json")) {}
    }

    /** Answers in order; null at index [eofAt] (and after the script runs out). */
    fun script(vararg answers: String, eofAt: Int = -1): (String) -> String? {
        var i = 0
        return { p -> prompts += p; val n = i++; if (n == eofAt) null else answers.getOrNull(n) }
    }

    fun wizard(
        ask: (String) -> String?,
        secrets: List<String?> = listOf("tok-123456"),
        fetch: (String, String?) -> ModelList = { _, _ -> ModelList.Models(listOf("gpt", "other")) },
        storeName: String? = "Test Store",
        discovered: LocalServer? = null,
        claudeModels: () -> List<String> = { listOf("claude-x", "claude-y") },
        envKey: String? = null,
    ): SetupWizard {
        val secretIt = secrets.iterator()
        return SetupWizard(
            setups, settings, ask,
            askSecret = { p -> prompts += p; if (secretIt.hasNext()) secretIt.next() else null },
            echo = { out += it },
            fetch = { url, token -> fetched += url to token; fetch(url, token) },
            claudeModels = claudeModels, storeName = storeName, discovered = discovered,
            setupLocal = { localRuns++ }, envKey = envKey,
        )
    }
    fun echoed() = out.joinToString("\n")

    test("normalizeEndpoint") {
        normalizeEndpoint("localhost:1234") shouldBe "http://localhost:1234/v1"
        normalizeEndpoint("https://x.com/v1/") shouldBe "https://x.com/v1"
        normalizeEndpoint("x.com") shouldBe "https://x.com/v1"
        normalizeEndpoint("http://gpu-box:8080") shouldBe "http://gpu-box:8080/v1"
        normalizeEndpoint("https://openrouter.ai/api/v1") shouldBe "https://openrouter.ai/api/v1"
        normalizeEndpoint("Claude") shouldBe "claude"
        normalizeEndpoint("  ") shouldBe null
    }

    test("defaultSetupName") {
        defaultSetupName("https://llm.corp.example/v1", emptySet()) shouldBe "llm"
        defaultSetupName("https://llm.corp.example/v1", setOf("llm")) shouldBe "llm-2"
        defaultSetupName("claude", emptySet()) shouldBe "claude"
        defaultSetupName("http://localhost:1234/v1", emptySet()) shouldBe "localhost"
    }

    test("scripted answers save the setup, its token and the default") {
        val saved = wizard(script("2", "https://w/v1", "1", "work")).run()
        saved shouldBe ModelSetup("work", "openai-compat", "https://w/v1", "gpt", hasToken = true)
        setups.get("work") shouldBe saved
        creds.map shouldBe mapOf("work" to "tok-123456")
        settings.saved()["setup"] shouldBe "work"
        echoed() shouldContain "No model is set up yet. Let's set one up."
        echoed() shouldNotContain "tok-123456"
        fetched shouldBe listOf("https://w/v1" to "tok-123456")
    }

    test("a refused token is asked for again") {
        val saved = wizard(
            script("2", "https://w/v1", "1", "work"), secrets = listOf("bad-token1", "good-token"),
            fetch = { _, t -> if (t == "good-token") ModelList.Models(listOf("m")) else ModelList.Refused },
        ).run()
        echoed() shouldContain "token refused"
        saved?.model shouldBe "m"
        creds.map shouldBe mapOf("work" to "good-token")
    }

    test("no secret store: no token asked, SOPHI_API_KEY named, saved without a token") {
        val saved = wizard(script("2", "https://w/v1", "1", "work"), secrets = emptyList(), storeName = null).run()
        prompts.none { "Token" in it } shouldBe true
        echoed() shouldContain "SOPHI_API_KEY"
        saved?.hasToken shouldBe false
        setups.get("work")?.hasToken shouldBe false
        creds.map.keys.shouldBeEmpty()
    }

    test("a discovered server with no model: Enter retries it") {
        val server = LocalServer(LocalServerKind.LM_STUDIO, "http://localhost:1234/v1", emptyList())
        val saved = wizard(script("", "1", "lms"), secrets = emptyList(), discovered = server,
            fetch = { _, _ -> ModelList.Models(listOf("qwen")) }).run()
        echoed() shouldContain "LM Studio is running at http://localhost:1234/v1 but has no model loaded"
        fetched shouldBe listOf("http://localhost:1234/v1" to null)
        saved shouldBe ModelSetup("lms", "local", "http://localhost:1234/v1", "qwen", hasToken = false)
    }

    test("a discovered server that refuses or goes away on retry says so, not 'still no model'") {
        val server = LocalServer(LocalServerKind.LM_STUDIO, "http://localhost:1234/v1", emptyList())
        val answers = mutableListOf<ModelList>(ModelList.Refused, ModelList.Unreachable("Connection refused"))
        wizard(script("", ""), secrets = emptyList(), discovered = server, fetch = { _, _ -> answers.removeAt(0) }).run() shouldBe null
        echoed() shouldNotContain "Still no model"
        echoed() shouldContain "now asks for a token"
        echoed() shouldContain "No answer from http://localhost:1234/v1: Connection refused"
    }

    test("no secret store: the check sends SOPHI_API_KEY when it is set; nothing is stored") {
        val saved = wizard(script("2", "https://w/v1", "1", "work"), secrets = emptyList(), storeName = null, envKey = "env-key-123").run()
        fetched shouldBe listOf("https://w/v1" to "env-key-123")
        saved?.hasToken shouldBe false
        creds.map.keys.shouldBeEmpty()
    }

    test("a local endpoint checked with SOPHI_API_KEY saves as openai-compat, so the next start sends the key too") {
        val saved = wizard(script("2", "http://localhost:1234/v1", "1", "lms"), secrets = listOf(""), envKey = "env-key-123").run()
        fetched shouldBe listOf("http://localhost:1234/v1" to "env-key-123")
        saved?.provider shouldBe "openai-compat"
        // with no key at all a local endpoint stays `local`
        wizard(script("2", "http://localhost:1234/v1", "1", "lms2", "n"), secrets = listOf("")).run()?.provider shouldBe "local"
    }

    test("saved setups with no default are named first") {
        setups.save(ModelSetup("a", "local", null, "q"), null)
        setups.save(ModelSetup("b", "local", null, "q"), null)
        wizard(script(eofAt = 0)).run() shouldBe null
        echoed() shouldContain "You have saved setups: a, b — `sophi setup default <name>` picks one."
    }

    test("a second setup asks before becoming the default; n keeps the old one") {
        setups.save(ModelSetup("old", "local", null, "q"), null)
        settings.save("setup", "old")
        wizard(script("2", "https://w/v1", "1", "work", "n")).run() shouldNotBe null
        prompts.contains("Make it the default? [y/N] ") shouldBe true
        settings.saved()["setup"] shouldBe "old"
        setups.get("work") shouldNotBe null
    }

    test("EOF at any prompt saves nothing") {
        for (i in 0..3) {
            wizard(script("2", "https://w/v1", "1", "work", eofAt = i)).run() shouldBe null
            setups.list().shouldBeEmpty()
            creds.names().shouldBeEmpty()
        }
        wizard(script("2", "https://w/v1", "1", "work"), secrets = listOf(null)).run() shouldBe null
        setups.list().shouldBeEmpty()
        creds.names().shouldBeEmpty()
        settings.saved()["setup"] shouldBe null
    }

    test("EOF at the default question saves nothing") {
        setups.save(ModelSetup("old", "local", null, "q"), null)
        wizard(script("2", "https://w/v1", "1", "work", eofAt = 4)).run() shouldBe null
        setups.list().map { it.name } shouldBe listOf("old")
        creds.names().shouldBeEmpty()
    }

    test("choice 1 runs setup local") {
        wizard(script("1")).run() shouldBe null
        localRuns shouldBe 1
    }

    test("claude: models from the catalog, no fetch, a token is required") {
        val saved = wizard(script("2", "claude", "2", ""), secrets = listOf("", "sk-ant-123456")).run()
        fetched.shouldBeEmpty()
        saved shouldBe ModelSetup("claude", "claude", null, "claude-y", hasToken = true)
        creds.map shouldBe mapOf("claude" to "sk-ant-123456")
        prompts.count { "key" in it.lowercase() } shouldBe 2
    }
    test("setup list, default and remove") {
        val dir = tempdir().toPath()
        val sf = dir.resolve("setups.json"); val cf = dir.resolve("settings.json")
        val s = ModelSetups(sf, creds) {}
        s.save(ModelSetup("work", "openai-compat", "https://w/v1", "gpt"), "tok-w")
        s.save(ModelSetup("lms", "local", null, "qwen"), null)
        SetupDefaultCommand(sf, cf).test("work").statusCode shouldBe 0
        SetupListCommand(sf, cf).test().stdout shouldBe
            "* work  openai-compat  https://w/v1  gpt  token:yes\n  lms  local  -  qwen  token:no\n"
        SetupDefaultCommand(sf, cf).test("nope").let { it.statusCode shouldBe 1; it.stderr shouldContain "No setup named nope" }
        val broken = dir.resolve("broken.json").also { java.nio.file.Files.writeString(it, "{nope") }
        SetupDefaultCommand(broken, cf).test("work").let { it.statusCode shouldBe 1; it.stderr shouldContain "isn't valid JSON" }
        SetupRemoveCommand(sf, cf) { creds }.test("nope").statusCode shouldBe 1
        SetupRemoveCommand(sf, cf) { creds }.test("work").statusCode shouldBe 0
        s.list().map { it.name } shouldBe listOf("lms")
        creds.names().shouldBeEmpty()
        CliSettingsStore(cf) {}.saved()["setup"] shouldBe null
    }
})
