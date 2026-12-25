package dev.sophi.sdk

import dev.sophi.core.credentials.CredentialStore
import dev.sophi.core.credentials.SecretMask
import dev.sophi.core.credentials.osCredentialStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** The service name a host passes to `osCredentialStore` for setup tokens. */
@ExperimentalSophiApi
public const val MODEL_SETUPS_SERVICE: String = "dev.sophi.model-setups"

/** A saved model choice. The token lives in the secret store under [name]; [hasToken] only says it is there. */
@ExperimentalSophiApi
@Serializable
public data class ModelSetup(
    val name: String,
    val provider: String,
    val baseUrl: String? = null,
    val model: String,
    val hasToken: Boolean = false,
)

/** Why [name] can't name a setup, or null. */
@ExperimentalSophiApi
public fun setupNameProblem(name: String): String? =
    if (NAME.matches(name)) null else "a setup name is 1–32 of a-z, 0-9 and -"

private val NAME = Regex("[a-z0-9-]{1,32}")
/** `~/.sophi/setups.json`. */
@ExperimentalSophiApi
public val DEFAULT_SETUPS_FILE: Path = Path.of(System.getProperty("user.home"), ".sophi", "setups.json")

/** `~/.sophi/setups.json`: a list of [ModelSetup]. Tokens go to [credentials], never the file; each one read or saved joins [mask]. */
@ExperimentalSophiApi
public class ModelSetups(
    public val file: Path = DEFAULT_SETUPS_FILE,
    private val credentials: CredentialStore?,
    private val mask: SecretMask? = null,
    private val onWarning: (String) -> Unit,
) {
    /** The last parse, kept while the file's time and size are unchanged. */
    private class Parsed(val stamp: Pair<Long, Long>, val setups: List<ModelSetup>, val broken: Boolean)
    private var parsed: Parsed? = null
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val serializer = ListSerializer(ModelSetup.serializer())

    public fun list(): List<ModelSetup> = parse().setups
    public fun get(name: String): ModelSetup? = list().firstOrNull { it.name == name }

    private fun parse(): Parsed {
        val stamp = try { Files.getLastModifiedTime(file).toMillis() to Files.size(file) }
        catch (_: NoSuchFileException) { return Parsed(0L to -1L, emptyList(), broken = false) } // missing, or gone since we looked
        parsed?.takeIf { it.stamp == stamp }?.let { return it }
        return runCatching { Parsed(stamp, json.decodeFromString(serializer, Files.readString(file)), broken = false) }
            .getOrElse {
                onWarning("setups: $file isn't valid JSON — using no setups")
                Parsed(stamp, emptyList(), broken = true)
            }.also { parsed = it }
    }

    /** Why a change can't be saved now: overwriting a file that doesn't parse would lose what is in it. */
    public fun cannotSave(): String? = if (parse().broken) "$file isn't valid JSON — fix or delete it to save setups" else null

    /** Saves [setup] (its `hasToken` is set from [token]); a null [token] removes any stored one. */
    public fun save(setup: ModelSetup, token: String?) {
        setupNameProblem(setup.name)?.let { throw IllegalArgumentException(it) }
        cannotSave()?.let { throw IllegalStateException(it) }
        if (token != null) checkNotNull(credentials) { "No secret store to keep the token in" }
        val entry = setup.copy(hasToken = token != null)
        val old = credentials?.get(setup.name)
        if (token != null) { mask?.add(token); credentials!!.set(setup.name, token) }
        try {
            write(list().filterNot { it.name == setup.name } + entry)
        } catch (e: Exception) {
            if (token != null) (if (old != null) credentials!!.set(setup.name, old) else credentials!!.remove(setup.name))
            throw e
        }
        if (token == null) credentials?.remove(setup.name) // only once the file no longer points at it
    }

    public fun setModel(name: String, model: String) {
        cannotSave()?.let { throw IllegalStateException(it) }
        val old = requireNotNull(get(name)) { "no setup named $name" }
        write(list().map { if (it.name == name) old.copy(model = model) else it })
    }

    public fun remove(name: String) {
        cannotSave()?.let { throw IllegalStateException(it) }
        write(list().filterNot { it.name == name })
        credentials?.remove(name) // file first: an orphan token is safer than an entry pointing at no token
    }

    public fun token(name: String): String? = credentials?.get(name)?.also { mask?.add(it) }

    /** False when this machine has no secret store, so no token can be read or saved. */
    public val hasSecretStore: Boolean get() = credentials != null

    public companion object {
        /** Setups in [file] with their tokens in this machine's secret store (none: [hasSecretStore] is false). */
        @ExperimentalSophiApi
        public fun default(file: Path = DEFAULT_SETUPS_FILE, mask: SecretMask? = null, onWarning: (String) -> Unit): ModelSetups =
            ModelSetups(file, osCredentialStore(MODEL_SETUPS_SERVICE), mask, onWarning)
    }

    private fun write(setups: List<ModelSetup>) {
        parsed = null // never serve the old parse, even if time and size happen to match
        ModelCatalog.writeAtomically(file, json.encodeToString(serializer, setups).toByteArray())
    }
}
