package dev.sophi.cli

import dev.sophi.ai.providers.LocalServerKind
import dev.sophi.ai.providers.LocalServer
import com.github.ajalt.clikt.testing.test
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Regression: SophiCli registers subcommands (mcp-serve/lessons/feedback/export). Clikt's
 * default for a command with subcommands is invokeWithoutSubcommand = false, which makes
 * `parse()` require one and print usage instead of ever reaching `run()` — silently breaking
 * the primary `sophi --model ...` chat path with no error, only the help screen. Verified live
 * against the built jar: before this flag, `sophi --provider ... --model ...` printed usage;
 * with it, a chat session starts. run()'s own `if (currentContext.invokedSubcommand != null)
 * return` is what then keeps `sophi lessons ...` etc. from also starting a chat session.
 */
class SophiCliTest : FunSpec({
    test("sophi --version prints the version and starts nothing") {
        val r = SophiCli(kotlin.io.path.createTempDirectory("settings").resolve("settings.json")).test("--version")
        r.output shouldBe "sophi version ${sophiVersion()}\n"
    }

    test("the version comes from the jar manifest, or reads dev when run from classes") {
        sophiVersion() shouldBe "dev"
    }

    test("invokeWithoutSubcommand is enabled so the no-subcommand chat path can still run") {
        SophiCli(kotlin.io.path.createTempDirectory("settings").resolve("settings.json")).invokeWithoutSubcommand shouldBe true
    }

    test("providerLabel names local or cloud, the model and the server") {
        val r = ResolvedProvider("local", "http://localhost:1234/v1", "qwen3-30b-a3b", 32768, null, emptyList(),
            server = LocalServer(LocalServerKind.LM_STUDIO, "http://localhost:1234/v1", emptyList()))
        providerLabel(r) shouldBe "local · qwen3-30b-a3b on LM Studio"
    }

    test("startupCounts drops a part whose source throws") {
        startupCounts({ error("store down") }, { 23 }, { 0 }) shouldBe listOf("Skills · 23")
        startupCounts({ 412 }, { error("x") }, { 2 }) shouldBe listOf("Memory · 412 facts", "MCP · 2 servers connected")
    }
})
