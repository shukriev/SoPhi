package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import dev.sophi.ai.providers.LocalServer
import dev.sophi.ai.providers.discoverLocalServer
import dev.sophi.ai.providers.fetchModels
import dev.sophi.ai.providers.isChatModel
import dev.sophi.core.credentials.CredentialStore
import dev.sophi.core.credentials.osCredentialStore
import dev.sophi.core.credentials.secretStoreName
import dev.sophi.sdk.DEFAULT_SETUPS_FILE
import dev.sophi.sdk.MODEL_SETUPS_SERVICE
import dev.sophi.sdk.ModelSetups
import dev.sophi.sdk.setupNameProblem
import java.nio.file.Path

/**
 * The wizard on this terminal, or null when there is none (stdin piped, CI). Opens the secret store; [discovered] is a
 * local server that answered with no chat model.
 */
internal fun terminalSetupWizard(
    setupsFile: Path, settings: CliSettingsStore, discovered: LocalServer?, name: String? = null,
): SetupWizard? {
    val console = System.console()?.takeIf { hasTerminal(it) } ?: return null
    val credentials = osCredentialStore(MODEL_SETUPS_SERVICE)
    return SetupWizard(
        ModelSetups(setupsFile, credentials) { System.err.println(it) }, settings,
        ask = { p -> print(p); System.out.flush(); console.readLine() },
        askSecret = { p -> console.readPassword(p)?.let(::String) },
        echo = ::println,
        fetch = { url, token -> fetchModels(url, token) },
        claudeModels = { loadModelCatalog { }.search("anthropic/").filter { it.provider == "anthropic" && it.tools }.map { it.id } },
        storeName = credentials?.let { secretStoreName() },
        discovered = discovered,
        setupLocal = { SetupLocalCommand().parse(emptyList()) },
        name = name,
        envKey = System.getenv("SOPHI_API_KEY"),
    )
}

/**
 * True when stdin and stdout are a terminal. From JDK 22 `System.console()` is non-null even when redirected, so its
 * `isTerminal()` (looked up by name: the build targets 21) must say so too.
 */
internal fun hasTerminal(console: java.io.Console? = System.console()): Boolean {
    if (console == null) return false
    val isTerminal = runCatching { java.io.Console::class.java.getMethod("isTerminal") }.getOrNull() ?: return true // JDK 21
    return runCatching { isTerminal.invoke(console) as Boolean }.getOrDefault(false) // unknown: no wizard
}

/** A local server that answers but lists no chat model, for the wizard to point at. */
internal fun modelessLocalServer(): LocalServer? = discoverLocalServer()?.takeIf { s -> s.models.none(::isChatModel) }

private fun settingsStore() = CliSettingsStore(DEFAULT_SETTINGS_FILE) { System.err.println(it) }

class SetupAddCommand(
    private val setupsFile: Path = DEFAULT_SETUPS_FILE,
) : CliktCommand(name = "add", help = "Save a model setup: endpoint, token (kept in the OS secret store), model and name") {
    private val name by argument(help = "Its name; an existing one is replaced (to enter its token again)").optional()

    override fun run() {
        name?.let { n -> setupNameProblem(n)?.let { throw CliktError(it) } }
        val wizard = terminalSetupWizard(setupsFile, settingsStore(), modelessLocalServer(), name)
            ?: throw CliktError("sophi setup add asks questions, so it needs a terminal")
        wizard.run()
    }
}

class SetupListCommand(
    private val setupsFile: Path = DEFAULT_SETUPS_FILE,
    private val settingsFile: Path = DEFAULT_SETTINGS_FILE,
) : CliktCommand(name = "list", help = "List saved model setups; * marks the default") {
    override fun run() {
        val setups = ModelSetups(setupsFile, null) { echo(it, err = true) }.list()
        if (setups.isEmpty()) return echo("No setups saved. Run `sophi setup add` to set one up.")
        val default = CliSettingsStore(settingsFile) { echo(it, err = true) }.saved()["setup"]
        setups.forEach { s ->
            echo("${if (s.name == default) "*" else " "} ${s.name}  ${s.provider}  ${s.baseUrl ?: "-"}  ${s.model}  token:${if (s.hasToken) "yes" else "no"}")
        }
    }
}

class SetupRemoveCommand(
    private val setupsFile: Path = DEFAULT_SETUPS_FILE,
    private val settingsFile: Path = DEFAULT_SETTINGS_FILE,
    private val credentials: () -> CredentialStore? = { osCredentialStore(MODEL_SETUPS_SERVICE) },
) : CliktCommand(name = "remove", help = "Remove a model setup and its stored token") {
    private val name by argument()

    override fun run() {
        val setups = ModelSetups(setupsFile, credentials()) { echo(it, err = true) }
        setups.cannotSave()?.let { fail(it) }
        if (setups.get(name) == null) fail("No setup named $name. Saved setups: ${setups.list().joinToString { it.name }.ifEmpty { "none" }}")
        setups.remove(name)
        val settings = CliSettingsStore(settingsFile) { echo(it, err = true) }
        if (settings.saved()["setup"] == name) settings.reset("setup")?.let { fail("Removed $name, but it is still the default: $it") }
        echo("Removed $name.")
    }
}

class SetupDefaultCommand(
    private val setupsFile: Path = DEFAULT_SETUPS_FILE,
    private val settingsFile: Path = DEFAULT_SETTINGS_FILE,
) : CliktCommand(name = "default", help = "Make a saved setup the one `sophi` starts with") {
    private val name by argument()

    override fun run() {
        val setups = ModelSetups(setupsFile, null) { echo(it, err = true) }
        setups.cannotSave()?.let { fail(it) }
        if (setups.get(name) == null) fail("No setup named $name. Saved setups: ${setups.list().joinToString { it.name }.ifEmpty { "none" }}")
        CliSettingsStore(settingsFile) { echo(it, err = true) }.save("setup", name)?.let(::fail)
        echo("$name is the default.")
    }
}

private fun CliktCommand.fail(message: String): Nothing {
    echo(message, err = true)
    throw ProgramResult(1)
}
