package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.providers.LocalServer
import dev.sophi.ai.providers.ModelList
import dev.sophi.ai.providers.discoverLocalServer
import dev.sophi.ai.providers.fetchModels
import dev.sophi.ai.providers.isChatModel
import dev.sophi.core.agent.AgentDefinition
import dev.sophi.sdk.ModelCatalog
import dev.sophi.sdk.ModelSetup
import dev.sophi.sdk.ModelSetups
import dev.sophi.sdk.SophiRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.time.Duration

/** What a session starts with: provider, URL, model and key, and the setup they came from (null: flags and settings). */
data class ProviderPick(val type: String, val baseUrl: String?, val model: String?, val apiKey: String?, val setup: String?)

private val PROVIDER_KEYS = setOf("provider", "base-url", "model")

/**
 * [setupName]'s provider, URL and model, each beaten by its flag (in [flagged]), then [profile] over them as
 * [profileProvider] does. The key is `--api-key`, else the setup's stored token, else [envKey]. The stored token goes
 * only to the setup's own server: never after a flag or profile moves away, and never to whatever local server
 * discovery finds (a setup with no base URL, other than claude). With no setup only [profile] applies.
 */
internal fun pickProvider(
    setupName: String?,
    setups: ModelSetups,
    type: String,
    baseUrl: String?,
    model: String?,
    apiKey: String?,
    flagged: Set<String>,
    legacySaved: Set<String>,
    warn: (String) -> Unit,
    envKey: String? = System.getenv("SOPHI_API_KEY"),
    profile: AgentDefinition? = null,
): ProviderPick {
    if (setupName == null) return profileProvider(type, baseUrl, model, profile, flagged).let { (t, u, m) -> ProviderPick(t, u, m, apiKey, null) }
    val s = setups.get(setupName) ?: throw UsageError(noSuchSetup(setupName, setups.list().map { it.name }))
    if (legacySaved.isNotEmpty()) warn("settings: provider/base-url/model are ignored while setup=$setupName")
    val t0 = if ("provider" in flagged) type else s.provider
    val (t, url, m) = profileProvider(
        t0,
        if ("base-url" in flagged) baseUrl else s.baseUrl.takeIf { t0 == s.provider },
        if ("model" in flagged) model else s.model,
        profile, flagged,
    )
    val ownServer = t == s.provider && url == s.baseUrl && (url != null || t == "claude")
    val usesToken = s.hasToken && ownServer && apiKey == null
    val key = apiKey ?: (if (usesToken) setups.token(s.name) else null) ?: envKey
    if (key == null && usesToken) throw UsageError(
        if (!setups.hasSecretStore) "The token for ${s.name} can't be read: this machine has no secret store. Set SOPHI_API_KEY."
        else "The token for ${s.name} isn't in the secret store. Run `sophi setup add ${s.name}` to save it again, or set SOPHI_API_KEY."
    )
    return ProviderPick(t, url, m, key, s.name)
}

/** [e], the start's error, with a pointer to the other setups when [setup] (the session's setup) is what failed. */
internal fun withSetupHint(e: UsageError, setup: String?): UsageError =
    if (setup == null) e else UsageError("${e.message}\n/models or `sophi setup default` picks another setup")

/** "No setup named [name]", and the [saved] names. */
internal fun noSuchSetup(name: String, saved: List<String>) =
    "No setup named $name. Saved setups: ${saved.joinToString().ifEmpty { "none" }} (sophi setup list)"

/** True when nothing says which model to use: no setup, no provider, base URL or model flag or saved setting, and no [profile] naming one. */
internal fun nothingConfigured(setupName: String?, flagged: Set<String>, legacySaved: Set<String>, profile: AgentDefinition? = null): Boolean =
    setupName == null && (flagged + legacySaved).none { it in PROVIDER_KEYS } && profile?.provider == null && profile?.model == null

/** The first-run wizard runs only for an interactive terminal session that configured no model; anything else keeps the error. */
internal fun wizardAllowed(mode: String, serving: Boolean, nothingConfigured: Boolean, terminal: Boolean): Boolean =
    mode == "interactive" && !serving && nothingConfigured && terminal

private val PROBE = Duration.ofSeconds(2)

/** [pickProvider] for setup [name] running [model], nothing flagged: its key is that setup's own token, else [envKey]. */
private fun setupPick(name: String, setups: ModelSetups, model: String, envKey: String?) =
    pickProvider(name, setups, "local", null, model, null, setOf("model"), emptySet(), {}, envKey)

/**
 * Every saved setup with the models its server lists now (asked in parallel, each with that setup's own key; [envKey]
 * only for [current], the session's setup, whose server already gets it); claude setups list the catalog's Anthropic
 * models. With none saved, one [THIS_SESSION] group for [session]'s server.
 */
internal suspend fun setupModels(
    setups: ModelSetups,
    catalog: ModelCatalog,
    session: ResolvedProvider,
    sessionKey: String?,
    envKey: String? = System.getenv("SOPHI_API_KEY"),
    current: String? = null,
    fetch: (String, String?) -> ModelList = { url, key -> fetchModels(url, key, PROBE) },
    discover: () -> LocalServer? = { discoverLocalServer() },
): List<SetupModels> {
    fun ask(g: SetupModels, type: String, url: String?, key: String?): SetupModels = when {
        type == "claude" -> g.copy(models = catalog.search("").filter { it.provider == "anthropic" }.map { it.id })
        url != null -> when (val l = fetch(url, key)) {
            is ModelList.Models -> g.copy(models = l.ids)
            ModelList.Refused -> g.copy(error = "token refused")
            is ModelList.Unreachable -> g.copy(error = l.reason)
        }
        else -> discover()?.let { g.copy(models = it.models.filter(::isChatModel)) } ?: g.copy(error = "no local server found")
    }
    val saved = setups.list()
    if (saved.isEmpty()) {
        val g = SetupModels(ModelSetup(THIS_SESSION, session.type, session.baseUrl, session.model), emptyList(), null)
        val server = session.server
        return listOf(withContext(Dispatchers.IO) {
            if (server != null) g.copy(models = server.models.filter(::isChatModel)) else ask(g, session.type, session.baseUrl, sessionKey)
        })
    }
    return coroutineScope {
        saved.map { s ->
            async(Dispatchers.IO) {
                val g = SetupModels(s, emptyList(), null)
                try {
                    // the catalog lists claude's models: no token to read
                    val key = if (s.provider == "claude") null else setupPick(s.name, setups, s.model, envKey.takeIf { s.name == current }).apiKey
                    ask(g, s.provider, s.baseUrl, key)
                } catch (e: CancellationException) { throw e } catch (e: Exception) { g.copy(error = e.message ?: e.javaClass.simpleName) }
            }
        }.awaitAll()
    }
}

/**
 * Switches [runtime] to [model] of setup [target]. On [current], the session's setup, it is [sameEndpoint]; with no
 * setup ([THIS_SESSION]) it is [asModelCommand], so it saves as `/model <id>` does. Another setup's provider is built
 * by [build] with that setup's own key, never the session's, and only once its server answered. The model is saved
 * into the setup (a failure to save is only [warn]ed: the switch stands); settings.json is never touched here.
 * Returns why it couldn't switch, and then nothing changed.
 */
internal suspend fun switchToSetup(
    target: String,
    model: String,
    current: String?,
    setups: ModelSetups,
    runtime: SophiRuntime,
    catalog: ModelCatalog,
    sameEndpoint: suspend (String) -> String?,
    asModelCommand: suspend (String) -> String?,
    resolve: (type: String, baseUrl: String?, model: String) -> ResolvedProvider,
    build: (ResolvedProvider, key: String?) -> LLMProvider,
    switched: (setup: String, ResolvedProvider, key: String?) -> Unit,
    warn: (String) -> Unit,
    fetch: (String, String?) -> ModelList = { url, key -> fetchModels(url, key, PROBE) },
    envKey: String? = System.getenv("SOPHI_API_KEY"),
): String? {
    fun save(name: String): String? {
        try { setups.setModel(name, model) } catch (e: Exception) { warn("switched to $name/$model; couldn't save it to setup $name: ${e.message}") }
        return null
    }
    // Anything thrown here becomes the reason (the REPL would only print a bare error), before anything changed.
    return try {
        if (current == null && target == THIS_SESSION) return asModelCommand(model)
        if (target == current) return sameEndpoint(model) ?: save(current)
        val s = setups.get(target) ?: return "no setup named $target"
        val pick = setupPick(s.name, setups, model, envKey)
        val r = withContext(Dispatchers.IO) { resolve(pick.type, pick.baseUrl, model) }
        r.server?.let { if (model !in it.models) return "$model isn't on the server at ${it.baseUrl}" }
        val url = r.baseUrl
        if (r.type == "openai-compat" && url != null) when (val l = withContext(Dispatchers.IO) { fetch(url, pick.apiKey) }) {
            ModelList.Refused -> return "$url refused ${s.name}'s token"
            is ModelList.Unreachable -> return "couldn't reach $url: ${l.reason}"
            is ModelList.Models -> {}
        }
        val provider = build(r, pick.apiKey)
        runtime.switchProvider(provider, r.model, r.contextWindowTokens) { m -> if (r.cloud) catalog.find(m, r.catalogProvider) else null }
        switched(s.name, r, pick.apiKey)
        save(s.name)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.message ?: "can't switch to $target (${e.javaClass.simpleName})"
    }
}
