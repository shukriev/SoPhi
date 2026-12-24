package dev.sophi.cli

import dev.sophi.ai.providers.LocalServer
import dev.sophi.ai.providers.ModelList
import dev.sophi.sdk.ModelSetup
import dev.sophi.sdk.ModelSetups
import dev.sophi.sdk.setupNameProblem
import java.net.URI

/** `claude` (any case) → `claude`; blank or not a URL → null; else an http(s) URL without a trailing `/`, `/v1` added when it has no path. */
internal fun normalizeEndpoint(input: String): String? {
    val s = input.trim().trimEnd('/')
    if (s.isEmpty()) return null
    if (s.equals("claude", ignoreCase = true)) return "claude"
    val url = if ("://" in s) s else (if (isLocalHost(s.substringBefore('/').substringBeforeLast(':'))) "http://" else "https://") + s
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (uri.host == null || uri.scheme?.lowercase() !in setOf("http", "https")) return null
    return if (uri.path.isNullOrEmpty()) "$url/v1" else url
}

/** The host's first label (`llm` for llm.corp.example), `-2`, `-3`… when [taken]. */
internal fun defaultSetupName(endpoint: String, taken: Set<String>): String {
    val host = if (endpoint == "claude") "claude" else runCatching { URI(endpoint).host }.getOrNull().orEmpty()
    val base = host.substringBefore('.').lowercase().replace(Regex("[^a-z0-9-]"), "-").take(28).ifEmpty { "setup" }
    return (sequenceOf(base) + generateSequence(2) { it + 1 }.map { "$base-$it" }).first { it !in taken }
}

/**
 * Asks for an endpoint, token, model and name, then saves one setup. Nothing is saved until every answer is in, so
 * EOF (a null from [ask] or [askSecret]) at any prompt leaves no setup and no token. [discovered] is a local server
 * that answered with no chat model. [name] skips the name prompt (`sophi setup add work` re-enters work).
 */
class SetupWizard(
    private val setups: ModelSetups,
    private val settings: CliSettingsStore,
    private val ask: (String) -> String?,
    private val askSecret: (String) -> String?,
    private val echo: (String) -> Unit,
    private val fetch: (String, String?) -> ModelList,
    private val claudeModels: () -> List<String>,
    private val storeName: String?,
    private val discovered: LocalServer?,
    private val setupLocal: () -> Unit,
    private val name: String? = null,
    /** SOPHI_API_KEY: what a start with no stored token sends, so the check sends it too. */
    private val envKey: String? = null,
) {
    private class Eof : RuntimeException(null, null, false, false)
    private class Conn(val url: String, val token: String?, val models: List<String>, val model: String? = null)

    private fun line(prompt: String) = ask(prompt)?.trim() ?: throw Eof()
    private fun secret(prompt: String) = askSecret(prompt) ?: throw Eof()

    /** The saved setup, or null when nothing was saved. */
    fun run(): ModelSetup? = try { flow() } catch (_: Eof) { echo(""); echo("Nothing saved."); null }

    private fun flow(): ModelSetup? {
        setups.cannotSave()?.let { echo(it); return null }
        val existing = setups.list()
        echo(if (existing.isEmpty()) "No model is set up yet. Let's set one up." else "Add a model setup.")
        val default = settings.saved()["setup"]
        if (existing.isNotEmpty() && existing.none { it.name == default })
            echo("You have saved setups: ${existing.joinToString { it.name }} — `sophi setup default <name>` picks one.")
        discovered?.let { echo("${serverName(it.kind)} is running at ${it.baseUrl} but has no model loaded. Load one and press Enter to retry, or pick below.") }
        var conn: Conn? = null
        while (conn == null) {
            echo("  1) Install a local model (sophi setup local)")
            echo("  2) Connect to an endpoint (OpenAI-compatible URL, or Claude)")
            when (line(if (discovered != null) "Choice [Enter retries]: " else "Choice [2]: ")) {
                "1" -> { setupLocal(); return null }
                "2" -> conn = connect()
                "" -> if (discovered == null) conn = connect() else {
                    when (val r = fetch(discovered.baseUrl, null)) {
                        is ModelList.Models -> if (r.ids.isNotEmpty()) conn = Conn(discovered.baseUrl, null, r.ids)
                            else echo("Still no model loaded at ${discovered.baseUrl}.")
                        ModelList.Refused -> echo("${discovered.baseUrl} now asks for a token: pick 2 and enter it.")
                        is ModelList.Unreachable -> echo("No answer from ${discovered.baseUrl}: ${r.reason}")
                    }
                }
                else -> echo("Type 1 or 2.")
            }
        }
        val model = conn.model ?: pickModel(conn.models)
        val others = existing.filter { it.name != name }
        val setupName = name ?: askName(defaultSetupName(conn.url, others.map { it.name }.toSet()), others.map { it.name }.toSet())
        val makeDefault = others.isEmpty() || line("Make it the default? [y/N] ").lowercase() in setOf("y", "yes")

        val host = runCatching { URI(conn.url).host }.getOrNull()
        val provider = when {
            conn.url == "claude" -> "claude"
            // `local` probes the server with no key, so one checked with a token or SOPHI_API_KEY is openai-compat.
            conn.token == null && envKey == null && isLocalHost(host) -> "local"
            else -> "openai-compat"
        }
        val setup = ModelSetup(setupName, provider, conn.url.takeUnless { it == "claude" }, model)
        try { setups.save(setup, conn.token) } catch (e: Exception) { echo("Couldn't save $setupName: ${e.message}"); return null }
        val defaultProblem = if (makeDefault) settings.save("setup", setupName) else null
        echo(
            "Saved \"$setupName\"" + (if (conn.token != null) " (token in $storeName)" else "") + ". " + when {
                defaultProblem != null -> "It isn't the default: $defaultProblem"
                makeDefault -> "It's your default; /models switches."
                else -> "Start it with `sophi --setup $setupName`, or make it the default with `sophi setup default $setupName`."
            }
        )
        return setups.get(setupName)
    }

    private fun connect(): Conn {
        if (storeName == null) echo("No secret store on this machine (install and unlock GNOME Keyring / KWallet, or set SOPHI_API_KEY for this shell).")
        endpoint@ while (true) {
            val url = normalizeEndpoint(line("Endpoint URL (ends in /v1, or \"claude\"): "))
                ?: run { echo("That isn't a URL: try http://localhost:1234/v1, https://openrouter.ai/api/v1 or claude."); null }
                ?: continue
            if (url == "claude") return Conn(url, claudeKey(), claudeModels())
            var token = token()
            while (true) {
                echo("Checking $url/models …" + if (token == null && envKey != null) " (with SOPHI_API_KEY)" else "")
                when (val r = fetch(url, token ?: envKey)) {
                    is ModelList.Models ->
                        if (r.ids.isNotEmpty()) { echo("${r.ids.size} model${if (r.ids.size == 1) "" else "s"}."); return Conn(url, token, r.ids) }
                        else echo("$url lists no chat model.")
                    ModelList.Refused -> if (storeName != null) { echo("$url: token refused. Enter it again."); token = token(); continue }
                        else echo("$url: token refused. Set SOPHI_API_KEY before starting sophi.")
                    is ModelList.Unreachable -> echo("No answer from $url: ${r.reason}")
                }
                when (val a = line("Enter retries, e changes the endpoint, or type a model id to save it unchecked: ")) {
                    "" -> {}
                    "e" -> continue@endpoint
                    else -> return Conn(url, token, emptyList(), model = a)
                }
            }
        }
    }

    private fun token(): String? = if (storeName == null) null else secret("Token (hidden, empty for none): ").trim().ifEmpty { null }

    private fun claudeKey(): String? {
        if (storeName == null) return null
        while (true) {
            secret("Anthropic API key (hidden): ").trim().takeIf { it.isNotEmpty() }?.let { return it }
            echo("Claude needs an API key.")
        }
    }

    private fun pickModel(ids: List<String>): String {
        if (ids.isEmpty()) while (true) line("Model id: ").takeIf { it.isNotEmpty() }?.let { return it }
        ids.forEachIndexed { i, id -> echo("  ${i + 1}) $id") }
        while (true) {
            val a = line("Model [1]: ")
            (if (a.isEmpty()) ids[0] else a.toIntOrNull()?.let { ids.getOrNull(it - 1) } ?: ids.firstOrNull { it == a })?.let { return it }
            echo("Type a number from 1 to ${ids.size}, or a model id.")
        }
    }

    private fun askName(suggested: String, taken: Set<String>): String {
        while (true) {
            val a = line("Name for this setup [$suggested]: ").ifEmpty { suggested }
            val problem = setupNameProblem(a) ?: if (a in taken) "$a is already a setup; pick another name" else null
            if (problem == null) return a
            echo(problem)
        }
    }
}
