package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.sdk.ModelSetups

/** What a session starts with: provider, URL, model and key, and the setup they came from (null: flags and settings). */
data class ProviderPick(val type: String, val baseUrl: String?, val model: String?, val apiKey: String?, val setup: String?)

private val PROVIDER_KEYS = setOf("provider", "base-url", "model")

/**
 * [setupName]'s provider, URL and model, each beaten by its flag (in [flagged]); the key is `--api-key`, else the
 * setup's stored token, else [envKey]. The stored token goes only to the setup's own server. With no setup the
 * inputs pass through unchanged.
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
): ProviderPick {
    if (setupName == null) return ProviderPick(type, baseUrl, model, apiKey, null)
    val s = setups.get(setupName) ?: throw UsageError(
        "No setup named $setupName. Saved setups: ${setups.list().joinToString { it.name }.ifEmpty { "none" }} (sophi setup list)"
    )
    if (legacySaved.isNotEmpty()) warn("settings: provider/base-url/model are ignored while setup=$setupName")
    val t = if ("provider" in flagged) type else s.provider
    val url = if ("base-url" in flagged) baseUrl else s.baseUrl.takeIf { t == s.provider }
    val m = if ("model" in flagged) model else s.model
    val ownServer = t == s.provider && url == s.baseUrl
    val stored = if (s.hasToken && ownServer && apiKey == null) setups.token(s.name) else null
    val key = apiKey ?: stored ?: envKey
    if (key == null && s.hasToken && ownServer) throw UsageError(
        "The token for ${s.name} isn't in the secret store. Run `sophi setup add ${s.name}` to save it again, or set SOPHI_API_KEY."
    )
    return ProviderPick(t, url, m, key, s.name)
}

/** True when nothing says which model to use: no setup, and no provider, base URL or model flag or saved setting. */
internal fun nothingConfigured(setupName: String?, flagged: Set<String>, legacySaved: Set<String>): Boolean =
    setupName == null && (flagged + legacySaved).none { it in PROVIDER_KEYS }
