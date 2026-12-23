package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.core.agent.AgentDefinition
import dev.sophi.sdk.ModelSetups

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
    val s = setups.get(setupName) ?: throw UsageError(
        "No setup named $setupName. Saved setups: ${setups.list().joinToString { it.name }.ifEmpty { "none" }} (sophi setup list)"
    )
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

/** True when nothing says which model to use: no setup, no provider, base URL or model flag or saved setting, and no [profile] naming one. */
internal fun nothingConfigured(setupName: String?, flagged: Set<String>, legacySaved: Set<String>, profile: AgentDefinition? = null): Boolean =
    setupName == null && (flagged + legacySaved).none { it in PROVIDER_KEYS } && profile?.provider == null && profile?.model == null

/** The first-run wizard runs only for an interactive terminal session that configured no model; anything else keeps the error. */
internal fun wizardAllowed(mode: String, serving: Boolean, nothingConfigured: Boolean, terminal: Boolean): Boolean =
    mode == "interactive" && !serving && nothingConfigured && terminal
