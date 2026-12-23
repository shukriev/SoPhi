package dev.sophi.cli

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.providers.ModelList
import dev.sophi.core.credentials.CredentialStore
import dev.sophi.sdk.ModelCatalog
import dev.sophi.sdk.ModelSetup
import dev.sophi.sdk.ModelSetups
import dev.sophi.sdk.RuntimeBuilder
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking

private class PickerCreds : CredentialStore {
    val map = mutableMapOf<String, String>()
    override fun get(name: String, actor: String) = map[name]
    override fun set(name: String, value: String, actor: String) { map[name] = value }
    override fun remove(name: String, actor: String) { map.remove(name) }
    override fun names(actor: String) = map.keys.sorted()
}

private class SwitchFake(override val name: String) : LLMProvider {
    override suspend fun complete(request: CompletionRequest) = LLMResponse.Text("ok", usage = dev.sophi.ai.api.TokenUsage(0, 0))
    override fun stream(request: CompletionRequest) = emptyFlow<StreamEvent>()
}

private val WORK = ModelSetup("work", "openai-compat", "https://w/v1", "gpt", hasToken = true)
private val HOME = ModelSetup("home", "openai-compat", "https://h/v1", "big", hasToken = true)
private val GROUPS = listOf(
    SetupModels(WORK, listOf("gpt", "mini"), null),
    SetupModels(HOME, emptyList(), "token refused"),
    SetupModels(ModelSetup("lab", "local", "http://lab:1234/v1", "q"), listOf("q", "r"), null),
)

class ModelsPickerTest : FunSpec({
    fun picker(current: Pair<String?, String> = "work" to "mini", height: Int = 40) = ModelsPicker(GROUPS, current, { 80 }, { height })
    fun cursorLine(p: ModelsPicker) = p.render().lines().single { it.startsWith("  › ") }

    test("opens on the current model; Up and Down skip headings and error rows") {
        val p = picker()
        cursorLine(p) shouldContain "mini"
        runBlocking { p.onKey(TurnKey.Down) }
        cursorLine(p) shouldContain "q" // past home's heading, its error row and lab's heading
        runBlocking { p.onKey(TurnKey.Up); p.onKey(TurnKey.Up) }
        cursorLine(p) shouldContain "gpt"
        runBlocking { p.onKey(TurnKey.Up) }
        cursorLine(p) shouldContain "gpt" // nothing pickable above
    }

    test("Enter chooses and finishes; Esc leaves nothing chosen") {
        val p = picker()
        p.finished() shouldBe false
        runBlocking { p.onKey(TurnKey.Down); p.onKey(TurnKey.Enter) }
        p.chosen shouldBe ("lab" to "q")
        p.finished() shouldBe true

        val q = picker()
        q.onEsc() shouldBe true
        q.chosen shouldBe null
    }

    test("render shows headings, the current model's dot and a failed group's error") {
        val text = picker().render()
        text shouldContain "work  https://w/v1"
        text.lines().single { "●" in it } shouldContain "mini"
        text shouldContain "(couldn't reach: token refused)"
    }

    test("render scrolls to keep the cursor visible when rows outnumber the height") {
        val p = picker(current = "lab" to "r", height = 5)
        val text = p.render()
        text.lines().size shouldBe 5
        text shouldContain "› ● r"
        text shouldNotContain "work  https://w/v1"
    }

    test("modelsListText numbers only the pickable rows; parseModelsArg takes a number or setup/model") {
        val text = modelsListText(GROUPS, "work" to "gpt")
        text shouldContain "1 ● gpt"
        text shouldContain "2   mini"
        text shouldContain "3   q"
        text shouldContain "(couldn't reach: token refused)"
        text shouldNotContain "sophi setup add"
        parseModelsArg("2", GROUPS) shouldBe ("work" to "mini")
        parseModelsArg("4", GROUPS) shouldBe ("lab" to "r")
        parseModelsArg("work/gpt", GROUPS) shouldBe ("work" to "gpt")
        parseModelsArg("lab/org/model", GROUPS) shouldBe ("lab" to "org/model")
        parseModelsArg("9", GROUPS) shouldBe null
        parseModelsArg("nope/x", GROUPS) shouldBe null
        parseModelsArg("gpt", GROUPS) shouldBe null
    }

    test("with no setups the list is the session's own server, plus a hint") {
        val session = ResolvedProvider("openai-compat", "https://s/v1", "m1", 8192, null, emptyList())
        val setups = ModelSetups(tempdir().toPath().resolve("setups.json"), PickerCreds()) {}
        val groups = runBlocking {
            setupModels(setups, ModelCatalog(emptyList()), session, sessionKey = "k", envKey = null,
                fetch = { url, key -> if (url == "https://s/v1" && key == "k") ModelList.Models(listOf("m1", "m2")) else ModelList.Unreachable("x") })
        }
        groups.single().setup.name shouldBe THIS_SESSION
        groups.single().models shouldBe listOf("m1", "m2")
        val text = modelsListText(groups, null to "m1")
        text shouldContain "1 ● m1"
        text shouldContain "sophi setup add saves more"
    }

    test("setupModels asks each setup's server with that setup's own token") {
        val creds = PickerCreds()
        val setups = ModelSetups(tempdir().toPath().resolve("setups.json"), creds) {}
        setups.save(WORK.copy(hasToken = false), "tok-w")
        setups.save(HOME.copy(hasToken = false), "tok-h")
        val asked = mutableMapOf<String, String?>()
        val groups = runBlocking {
            setupModels(setups, ModelCatalog(emptyList()), ResolvedProvider("local", "http://x/v1", "a", 1, null, emptyList()),
                sessionKey = "session-key", envKey = null,
                fetch = { url, key -> synchronized(asked) { asked[url] = key }; if (url == "https://h/v1") ModelList.Refused else ModelList.Models(listOf("gpt")) })
        }
        asked shouldBe mapOf("https://w/v1" to "tok-w", "https://h/v1" to "tok-h")
        groups.map { it.setup.name to (it.error ?: it.models.joinToString()) } shouldBe listOf("work" to "gpt", "home" to "token refused")
    }

    test("setupModels sends SOPHI_API_KEY only to the session's own tokenless setup") {
        val setups = ModelSetups(tempdir().toPath().resolve("setups.json"), PickerCreds()) {}
        setups.save(WORK, null)
        setups.save(HOME, null)
        val asked = mutableMapOf<String, String?>()
        runBlocking {
            setupModels(setups, ModelCatalog(emptyList()), ResolvedProvider("openai-compat", "https://w/v1", "gpt", 1, null, emptyList()),
                sessionKey = "e", envKey = "e", current = "work",
                fetch = { url, key -> synchronized(asked) { asked[url] = key }; ModelList.Models(listOf("gpt")) })
        }
        asked shouldBe mapOf("https://w/v1" to "e", "https://h/v1" to null)
    }

    test("a terminal too short for title, footer and one row says so instead of overflowing") {
        val text = picker(height = 2).render()
        text shouldContain "too short"
        text.lines().size shouldBe 2
        picker(height = 1).render().lines().size shouldBe 1
    }

    test("listing a claude setup reads no token: the catalog lists its models") {
        val creds = PickerCreds()
        val setups = ModelSetups(tempdir().toPath().resolve("setups.json"), creds) {}
        setups.save(ModelSetup("c", "claude", null, "claude-x"), "tok-c")
        val catalog = ModelCatalog(listOf(dev.sophi.sdk.ModelInfo("anthropic", "claude-x", 200_000, null, 1.0, 1.0, null, true, false, false, null)))
        val reads = object : CredentialStore by creds {
            var n = 0
            override fun get(name: String, actor: String): String? { n++; return creds.get(name, actor) }
        }
        val g = runBlocking {
            setupModels(ModelSetups(setups.file, reads) {}, catalog, ResolvedProvider("local", "http://x/v1", "a", 1, null, emptyList()),
                sessionKey = null, envKey = null, fetch = { _, _ -> error("no fetch for claude") })
        }
        g.single().models shouldBe listOf("claude-x")
        reads.n shouldBe 0
    }

    context("switchToSetup") {
        class Fx {
            val creds = PickerCreds()
            val dir = tempdir().toPath()
            val setups = ModelSetups(dir.resolve("setups.json"), creds) {}.apply {
                save(HOME.copy(hasToken = false), "tok-h")
                save(WORK.copy(hasToken = false), "tok-w")
                save(ModelSetup("c", "claude", null, "claude-x"), "tok-c")
                save(ModelSetup("lab", "local", "http://lab:1234/v1", "q"), null)
            }
            val rt = RuntimeBuilder().apply {
                provider = SwitchFake("a"); contextWindowTokens(32_000); model = "big"
                sessionsDir = kotlin.io.path.createTempDirectory(); usageLogPath = null
            }.build()
            val sameCalls = mutableListOf<String>()
            val commandCalls = mutableListOf<String>()
            val builtWith = mutableListOf<String?>()
            val fetched = mutableListOf<String>()
            val warnings = mutableListOf<String>()
            var switchedTo: Pair<String, ResolvedProvider>? = null
            fun unchanged() {
                rt.config.model shouldBe "big"
                rt.contextWindowTokens shouldBe 32_000
                rt.provider!!.name shouldBe "a"
                switchedTo shouldBe null
                setups.get("work")!!.model shouldBe "gpt"
                setups.get("lab")!!.model shouldBe "q"
            }
            suspend fun go(
                target: String, model: String, current: String? = "home",
                fetch: (String, String?) -> ModelList = { url, _ -> fetched += url; ModelList.Models(listOf(model)) },
                resolve: (String, String?, String) -> ResolvedProvider = { t, url, m -> ResolvedProvider(t, url, m, 16_000, null, emptyList()) },
                build: (ResolvedProvider, String?) -> LLMProvider = { r, key -> builtWith += key; SwitchFake("new-" + r.baseUrl) },
            ) = switchToSetup(
                target, model, current = current, setups = setups, runtime = rt, catalog = ModelCatalog(emptyList()),
                sameEndpoint = { sameCalls += it; null },
                asModelCommand = { commandCalls += it; null },
                resolve = resolve, build = build, fetch = fetch,
                envKey = "env-key",
                switched = { name, r, _ -> switchedTo = name to r },
                warn = { warnings += it },
            )
        }

        test("a model on the current setup switches in place and is saved into that setup") {
            val f = Fx()
            runBlocking { f.go("home", "small") } shouldBe null
            f.sameCalls shouldBe listOf("small")
            f.setups.get("home")!!.model shouldBe "small"
            f.builtWith shouldBe emptyList()
            f.commandCalls shouldBe emptyList()
        }

        test("with no setup the session's own server switches as /model <id> does") {
            val f = Fx()
            runBlocking { f.go(THIS_SESSION, "m2", current = null) } shouldBe null
            f.commandCalls shouldBe listOf("m2")
            f.sameCalls shouldBe emptyList()
        }

        test("another setup gets a provider built with that setup's token only") {
            val f = Fx()
            runBlocking { f.go("work", "mini") } shouldBe null
            f.builtWith shouldBe listOf("tok-w")
            f.rt.config.model shouldBe "mini"
            f.rt.contextWindowTokens shouldBe 16_000
            f.rt.provider!!.name shouldBe "new-https://w/v1"
            f.switchedTo!!.first shouldBe "work"
            f.setups.get("work")!!.model shouldBe "mini"
            f.setups.get("home")!!.model shouldBe "big"
            f.sameCalls shouldBe emptyList()
        }

        test("a claude setup is built with its own token and asks no server") {
            val f = Fx()
            runBlocking {
                f.go("c", "claude-y", resolve = { t, url, m -> ResolvedProvider(t, url, m, 200_000, null, emptyList(), cloud = true, catalogProvider = "anthropic") })
            } shouldBe null
            f.builtWith shouldBe listOf("tok-c")
            f.fetched shouldBe emptyList()
            f.rt.config.model shouldBe "claude-y"
            f.rt.contextWindowTokens shouldBe 200_000
        }

        test("a model the local server doesn't list is an error and nothing changes") {
            val f = Fx()
            val err = runBlocking {
                f.go("lab", "nope", resolve = { t, url, m ->
                    ResolvedProvider(t, url, m, 4_096, null, emptyList(), server = dev.sophi.ai.providers.LocalServer(null, url!!, listOf("q", "r")))
                })
            }
            err!! shouldContain "isn't on the server"
            f.unchanged()
            f.builtWith shouldBe emptyList()
        }

        test("a server that doesn't answer is an error and nothing changes") {
            val f = Fx()
            val err = runBlocking { f.go("work", "mini", fetch = { _, _ -> ModelList.Unreachable("connection refused") }) }
            err!! shouldContain "connection refused"
            f.unchanged()
            f.builtWith shouldBe emptyList()
        }

        test("a refused token is an error and nothing changes") {
            val f = Fx()
            runBlocking { f.go("work", "mini", fetch = { _, _ -> ModelList.Refused }) }!! shouldContain "refused"
            f.unchanged()
        }

        test("a provider that fails to build is returned as the error, not thrown") {
            val f = Fx()
            runBlocking { f.go("work", "mini", build = { _, _ -> throw IllegalStateException("boom") }) }!! shouldContain "boom"
            f.unchanged()
        }

        test("a save that fails after the switch is a warning, not a failure") {
            if (System.getProperty("os.name").startsWith("Windows")) return@test
            val f = Fx()
            f.dir.toFile().setWritable(false)
            try {
                if (f.dir.toFile().canWrite()) return@test // running as root
                runBlocking { f.go("work", "mini") } shouldBe null
            } finally { f.dir.toFile().setWritable(true) }
            f.rt.config.model shouldBe "mini"
            f.warnings.single() shouldContain "switched to work/mini; couldn't save it to setup work"
        }

        test("an unknown setup is an error") {
            runBlocking { Fx().go("nope", "x") }!! shouldContain "nope"
        }
    }
})
