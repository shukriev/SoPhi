package dev.sophi.cli

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.SessionManager
import dev.sophi.sdk.ModelSetup
import dev.sophi.sdk.ModelSetups
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import kotlinx.coroutines.runBlocking

private class FakeModels(var error: String? = null) : ModelsHost {
    val switched = mutableListOf<Pair<String, String>>()
    override suspend fun list() = listOf(
        SetupModels(ModelSetup("work", "openai-compat", "https://w/v1", "gpt"), listOf("gpt", "mini"), null),
        SetupModels(ModelSetup("lab", "local", "http://lab/v1", "q"), listOf("q"), null),
    )
    override fun current() = "work" to "gpt"
    override suspend fun switch(setup: String, model: String): String? { switched += setup to model; return error }
}

class SlashModelsTest : FunSpec({
    fun handler(host: ModelsHost?, out: MutableList<String>) =
        SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "gpt"), models = host) { out += it }

    test("/models lists every setup's models, numbered") {
        val out = mutableListOf<String>()
        runBlocking { handler(FakeModels(), out).handle("/models", AgentSession(id = "s")) }
        val text = out.joinToString("\n")
        text shouldContain "work  https://w/v1"
        text shouldContain "1 ● gpt"
        text shouldContain "3   q"
        out.first() shouldContain "Asking each setup's server"
    }

    test("whatever the host throws is printed, never thrown into the REPL") {
        val out = mutableListOf<String>()
        val host = object : ModelsHost by FakeModels() {
            override suspend fun switch(setup: String, model: String): String? = throw IllegalStateException("boom")
        }
        runBlocking { handler(host, out).handle("/models 1", AgentSession(id = "s")) }
        out.last() shouldContain "✗"
        out.last() shouldContain "boom"
    }

    test("/models 2 switches to the second row; setup/model names one") {
        val host = FakeModels()
        val out = mutableListOf<String>()
        runBlocking {
            handler(host, out).handle("/models 2", AgentSession(id = "s"))
            handler(host, out).handle("/models lab/q", AgentSession(id = "s"))
        }
        host.switched shouldBe listOf("work" to "mini", "lab" to "q")
        out.last() shouldContain "lab/q"
    }

    test("a switch error is printed with ✗; an unknown row says how to pick") {
        val out = mutableListOf<String>()
        runBlocking {
            handler(FakeModels(error = "couldn't reach https://w/v1"), out).handle("/models 2", AgentSession(id = "s"))
        }
        out.last() shouldContain "✗"
        out.last() shouldContain "couldn't reach"
        runBlocking { handler(FakeModels(), out).handle("/models 9", AgentSession(id = "s")) }
        out.last() shouldContain "/models"
    }

    test("/models without a host says it isn't available") {
        val out = mutableListOf<String>()
        runBlocking { handler(null, out).handle("/models", AgentSession(id = "s")) }
        out.single() shouldContain "isn't available"
    }

    test("/model <id> on a setup saves the model into the setup, not settings.json") {
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        val setups = ModelSetups(tempdir().toPath().resolve("setups.json"), null) {}
        setups.save(ModelSetup("work", "openai-compat", "https://w/v1", "gpt"), null)
        var setup: String? = "work"
        var model = "gpt"
        val ctl = SettingsController(
            store, emptyList(), emptyMap(), emptyMap(), null, null,
            currentModel = { model }, switchModel = { model = it; null },
            modelSetup = { setup }, saveModelToSetup = { name, id -> setups.setModel(name, id) },
        )
        val out = mutableListOf<String>()
        val h = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "gpt"), settings = ctl) { out += it }
        runBlocking { h.handle("/model mini", AgentSession(id = "s")) }
        model shouldBe "mini"
        setups.get("work")!!.model shouldBe "mini"
        store.saved()["model"] shouldBe null
        val modelSetting = CLI_SETTINGS.single { it.key == "model" }
        ctl.origin(modelSetting) shouldBe "setup work"

        setup = null // no setup: today's behaviour
        runBlocking { h.handle("/model big", AgentSession(id = "s")) }
        store.saved()["model"] shouldBe "big"
        ctl.origin(modelSetting) shouldBe "saved"
        setups.get("work")!!.model shouldBe "mini"
    }

    test("/model <id> on a setup that can't be saved still switches, with a warning instead of ✗") {
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        var model = "gpt"
        val warnings = mutableListOf<String>()
        val ctl = SettingsController(
            store, emptyList(), emptyMap(), emptyMap(), null, null,
            currentModel = { model }, switchModel = { model = it; null },
            modelSetup = { "work" }, saveModelToSetup = { _, _ -> throw IllegalStateException("disk full") },
            warn = { warnings += it },
        )
        val out = mutableListOf<String>()
        val h = SlashHandler(mockk<SessionManager>(relaxed = true), null, AgentConfig(model = "gpt"), settings = ctl) { out += it }
        runBlocking { h.handle("/model mini", AgentSession(id = "s")) }
        model shouldBe "mini"
        warnings.single() shouldBe "switched to mini; couldn't save it to setup work: disk full"
        out.none { "✗" in it } shouldBe true
        store.saved()["model"] shouldBe null
    }

    test("the setup setting takes only a saved setup's name, and says which are saved") {
        val store = CliSettingsStore(tempdir().toPath().resolve("settings.json")) {}
        val ctl = SettingsController(store, emptyList(), emptyMap(), emptyMap(), null, null, setupNames = { listOf("work", "lab") })
        val setup = CLI_SETTINGS.single { it.key == "setup" }
        runBlocking { ctl.commit(setup, "nope") } shouldBe "No setup named nope. Saved setups: work, lab (sophi setup list)"
        store.saved()["setup"] shouldBe null
        runBlocking { ctl.commit(setup, "lab") } shouldBe null
        store.saved()["setup"] shouldBe "lab"
    }
})
