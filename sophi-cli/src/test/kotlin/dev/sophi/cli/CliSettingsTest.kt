package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.file.Path
import io.kotest.matchers.string.shouldContain
import kotlin.io.path.readText
import kotlin.io.path.writeText

private class Sub : CliktCommand(name = "sub") {
    val maxTokens by option("--max-tokens").int().default(1)
    override fun run() = Unit
}

private class Root(store: CliSettingsStore) : CliktCommand(name = "root", invokeWithoutSubcommand = true) {
    init { readSettingsFrom(store) }
    val maxTokens by option("--max-tokens").int().default(4096)
    val auto by option("--auto").flag("--no-auto", default = false)
    override fun run() = Unit
}

class CliSettingsTest : FunSpec({
    fun store(json: String? = null, warnings: MutableList<String> = mutableListOf()): CliSettingsStore {
        val file = tempdir().toPath().resolve("settings.json")
        json?.let { file.writeText(it) }
        return CliSettingsStore(file) { warnings += it }
    }

    test("a saved value becomes the default and a flag beats it") {
        val s = store("""{"max-tokens":"999"}""")
        Root(s).apply { parse(emptyList()) }.let { it.maxTokens shouldBe 999; it.effectiveValues()["max-tokens"] shouldBe "999" }
        Root(s).apply { parse(listOf("--max-tokens", "5")) }.maxTokens shouldBe 5
        Root(store()).apply { parse(emptyList()) }.maxTokens shouldBe 4096
    }

    test("a saved boolean flag is read") {
        Root(store("""{"auto":"true"}""")).apply { parse(emptyList()) }.auto shouldBe true
        Root(store("""{"auto":"false"}""")).apply { parse(emptyList()) }.auto shouldBe false
    }

    test("a saved on-flag can be switched off for one run") {
        Root(store("""{"auto":"true"}""")).apply { parse(listOf("--no-auto")) }.auto shouldBe false
    }

    test("every on/off start flag has an opposite, so a saved value can be overridden for one run") {
        val bools = CLI_SETTINGS.filter { it.kind == SettingKind.Bool }.map { "--${it.key}" }.toSet()
        SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions()
            .filter { o -> o.names.any { it in bools } && o.secondaryNames.isEmpty() }
            .map { it.names }.shouldBeEmpty()
    }

    test("a bad or unknown saved value is dropped with a warning; the rest still apply, so sophi still starts") {
        val warnings = mutableListOf<String>()
        val s = store("""{"max-tokens":"abc","auto":"true","god-mode":"true","model":null}""", warnings)
        Root(s).apply { parse(emptyList()) }.let { it.maxTokens shouldBe 4096; it.auto shouldBe true }
        s.usable() shouldBe mapOf("auto" to "true")
        warnings.any { "max-tokens" in it } shouldBe true
    }

    test("subagent-worktrees is an on/off setting for the next start, off by default") {
        CLI_SETTINGS.single { it.key == "subagent-worktrees" } shouldBe Setting("subagent-worktrees", SettingKind.Bool, live = false, group = "TOOLS")
        SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions().single { "--subagent-worktrees" in it.names }
            .secondaryNames shouldBe setOf("--no-subagent-worktrees")
    }

    test("status-bar is a live on/off setting with --no-status-bar") {
        CLI_SETTINGS.single { it.key == "status-bar" } shouldBe Setting("status-bar", SettingKind.Bool, live = true, group = "DISPLAY")
        SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions().single { "--status-bar" in it.names }
            .secondaryNames shouldBe setOf("--no-status-bar")
    }

    test("octopus is a Display setting with --no-octopus") {
        CLI_SETTINGS.single { it.key == "octopus" } shouldBe Setting("octopus", SettingKind.Bool, group = "DISPLAY")
        defaultLabel("octopus") shouldBe "Octopus"
        SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions().single { "--octopus" in it.names }
            .secondaryNames shouldBe setOf("--no-octopus")
    }

    test("update-check is a Display setting with --no-update-check") {
        CLI_SETTINGS.single { it.key == "update-check" } shouldBe Setting("update-check", SettingKind.Bool, group = "DISPLAY")
        SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions().single { "--update-check" in it.names }
            .secondaryNames shouldBe setOf("--no-update-check")
    }

    test("labels default from the key; every setting has a known group and the list is grouped") {
        defaultLabel("auto-exit-token-view") shouldBe "Auto exit token view"
        CLI_SETTINGS.all { it.group in SETTING_GROUPS } shouldBe true
        CLI_SETTINGS.map { it.group } shouldBe CLI_SETTINGS.map { it.group }.sortedBy { SETTING_GROUPS.indexOf(it) }
        CLI_SETTINGS.single { it.key == "max-cost-usd" }.label shouldBe "Max cost per session"
    }

    test("numbers must be finite, whole numbers must fit, and hub-port is a port") {
        val st = store()
        val cost = CLI_SETTINGS.single { it.key == "max-cost-usd" }
        listOf("Infinity", "1e999", "NaN", "-1").forEach { st.validate(cost, it) shouldNotBe null }
        st.validate(cost, "0.5") shouldBe null
        val tokens = CLI_SETTINGS.single { it.key == "max-tokens" }
        st.validate(tokens, "99999999999") shouldBe "max-tokens is too large"
        st.validate(tokens, "abc") shouldBe "max-tokens is a whole number"
        val port = CLI_SETTINGS.single { it.key == "hub-port" }
        listOf("0", "65536").forEach { st.validate(port, it) shouldNotBe null }
        listOf("1", "8765", "65535").forEach { st.validate(port, it) shouldBe null }
        store("""{"max-cost-usd":"Infinity"}""").usable() shouldBe emptyMap()
    }

    test("a save keeps values the menu doesn't edit, whatever their JSON type") {
        val st = store("""{"future":{"a":[1,2]},"gone":null,"list":[1],"max-tokens":"5"}""")
        st.save("auto", "true") shouldBe null
        st.reset("max-tokens") shouldBe null
        val text = st.file.readText()
        text shouldContain """"future""""
        text shouldContain """"a""""
        text shouldContain """"gone": null"""
        text shouldContain """"list""""
        st.saved() shouldBe mapOf("auto" to "true")
    }

    test("two saves of the same size back to back both land") {
        val st = store("""{"max-tokens":"11"}""")
        st.saved() // warm the cache
        st.save("max-tokens", "12") shouldBe null
        st.save("max-tokens", "13") shouldBe null
        st.save("hub-port", "11") shouldBe null
        st.saved() shouldBe mapOf("max-tokens" to "13", "hub-port" to "11")
    }

    test("god mode is never a saved setting") {
        CLI_SETTINGS.none { it.key == "god-mode" } shouldBe true
    }

    test("a subcommand's option of the same name doesn't read the file") {
        val sub = Sub()
        Root(store("""{"max-tokens":"999"}""")).subcommands(sub).parse(listOf("sub"))
        sub.maxTokens shouldBe 1
    }

    test("every start flag is a setting or explicitly excluded") {
        val names = SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions()
            .flatMap { it.names }.filter { it.startsWith("--") }.map { it.removePrefix("--") }
            .filter { it != "help" && it != "version" } // actions, not settings
        val known = CLI_SETTINGS.map { it.key }.toSet() + EXCLUDED_FROM_SETTINGS
        names.filter { it !in known && it.removePrefix("no-") !in known }.shouldBeEmpty()
        CLI_SETTINGS.map { it.key }.filter { it !in names }.shouldBeEmpty()
    }

    test("a malformed settings.json warns and gives no saved values") {
        val warnings = mutableListOf<String>()
        store("{nope", warnings).saved() shouldBe emptyMap()
        warnings.size shouldBe 1
    }

    test("a broken settings.json warns once, however often it is read") {
        val warnings = mutableListOf<String>()
        val s = store("{nope", warnings)
        repeat(5) { s.saved() }
        warnings.size shouldBe 1
    }

    test("a save over a broken settings.json is refused and the file is kept") {
        val s = store("{nope")
        s.save("model", "x") shouldContain "isn't valid JSON"
        s.file.readText() shouldBe "{nope"
    }

    test("validate rejects a bad choice, a non-number and a non-boolean, and normalises booleans") {
        val s = store()
        fun setting(key: String) = CLI_SETTINGS.single { it.key == key }
        s.validate(setting("sandbox"), "vm") shouldNotBe null
        s.validate(setting("sandbox"), "docker") shouldBe null
        s.validate(setting("max-tokens"), "lots") shouldNotBe null
        s.validate(setting("max-tokens"), "-1") shouldNotBe null
        s.validate(setting("llm-max-retries"), "0") shouldBe null
        s.validate(setting("memory"), "maybe") shouldNotBe null
        s.normalise(setting("memory"), "on") shouldBe "true"
        s.normalise(setting("memory"), "off") shouldBe "false"
    }

    test("save and reset round-trip and keep unknown keys") {
        val s = store("""{"future-thing":"x"}""")
        s.save("model", "gemma-4")
        s.saved() shouldBe mapOf("future-thing" to "x", "model" to "gemma-4")
        s.reset("model")
        s.saved() shouldBe mapOf("future-thing" to "x")
    }

    test("origin says flag, saved or default") {
        val s = store("""{"model":"gemma-4"}""")
        origin("model", listOf("--model", "x"), s) shouldBe "flag"
        origin("model", listOf("--model=x"), s) shouldBe "flag"
        origin("model", emptyList(), s) shouldBe "saved"
        origin("max-tokens", emptyList(), s) shouldBe "default"
        origin("octopus", listOf("--no-octopus"), s) shouldBe "flag"
        origin("status-bar", listOf("--no-status-bar"), s) shouldBe "flag"
    }

    test("max-cost-usd takes a number >= 0") {
        val store = CliSettingsStore(Path.of("/nonexistent/settings.json")) {}
        val s = CLI_SETTINGS.single { it.key == "max-cost-usd" }
        (store.validate(s, "-1") != null) shouldBe true
        (store.validate(s, "abc") != null) shouldBe true
        store.validate(s, "0") shouldBe null
        store.validate(s, "2.5") shouldBe null
        s.live shouldBe true
        CLI_SETTINGS.single { it.key == "model" }.live shouldBe true
    }

    test("other-agent-skills is an on/off setting, read at the next start") {
        val s = CLI_SETTINGS.single { it.key == "other-agent-skills" }
        s.kind shouldBe SettingKind.Bool
        s.live shouldBe false
    }

    test("other-agent-user-hooks is an on/off setting next to other-agent-hooks, off by default") {
        CLI_SETTINGS.single { it.key == "other-agent-user-hooks" } shouldBe Setting("other-agent-user-hooks", SettingKind.Bool, group = "TOOLS")
        SophiCli(Path.of("/nonexistent/settings.json")).registeredOptions().single { "--other-agent-user-hooks" in it.names }
            .secondaryNames shouldBe setOf("--no-other-agent-user-hooks")
    }

    test("guardian is an on/off setting and guardian-model a text one, read at the next start") {
        CLI_SETTINGS.single { it.key == "guardian" }.let { it.kind shouldBe SettingKind.Bool; it.live shouldBe false }
        CLI_SETTINGS.single { it.key == "guardian-model" }.let { it.kind shouldBe SettingKind.Text; it.live shouldBe false }
    }

    test("the alert and workdir settings are Text settings") {
        val keys = listOf("schedule-workdir", "alert-channels", "alert-telegram-chat")
        keys.forEach { k ->
            CLI_SETTINGS.single { it.key == k }.let { it.kind shouldBe SettingKind.Text; it.group shouldBe "TOOLS"; it.live shouldBe false }
        }
        val order = CLI_SETTINGS.map { it.key }
        order.subList(order.indexOf("reports-dir") + 1, order.indexOf("reports-dir") + 4) shouldBe keys
    }

    test("result-page-chars is a number setting, read at the next start") {
        CLI_SETTINGS.single { it.key == "result-page-chars" } shouldBe Setting("result-page-chars", SettingKind.Int, live = false, group = "TOOLS", label = "Result page size")
    }

    test("code-mode is an on/off setting, read at the next start") {
        val s = CLI_SETTINGS.single { it.key == "code-mode" }
        s.kind shouldBe SettingKind.Bool
        s.live shouldBe false
    }

    test("task-brief is an on/off setting in TOOLS, read at the next start") {
        val s = CLI_SETTINGS.single { it.key == "task-brief" }
        s.kind shouldBe SettingKind.Bool
        s.group shouldBe "TOOLS"
        s.live shouldBe false
    }

    test("read-check is an off/shadow/hold choice, read at the next start") {
        val s = CLI_SETTINGS.single { it.key == "read-check" }
        s.kind shouldBe SettingKind.Choice(listOf("off", "shadow", "hold"))
        s.live shouldBe false
    }

    test("reports-dir is a Text setting right after schedule-dir") {
        CLI_SETTINGS.map { it.key }.let { it.indexOf("reports-dir") shouldBe it.indexOf("schedule-dir") + 1 }
        CLI_SETTINGS.single { it.key == "reports-dir" }.let { it.kind shouldBe SettingKind.Text; it.group shouldBe "TOOLS" }
    }
})
