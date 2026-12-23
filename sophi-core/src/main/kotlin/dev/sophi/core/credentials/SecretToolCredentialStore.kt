package dev.sophi.core.credentials

import dev.sophi.core.tools.SystemDesktop
import kotlinx.coroutines.runBlocking

/**
 * The Linux secret service (GNOME Keyring, KWallet) through `secret-tool`. The value goes to `store` on stdin, so it
 * never appears in a process's arguments. Every value read or written joins [mask].
 */
class SecretToolCredentialStore(
    private val service: String = "dev.sophi.credentials",
    private val mask: SecretMask? = null,
    private val run: (List<String>, String) -> Pair<Int, String> = { args, stdin -> runBlocking { SystemDesktop.runCommand(args, stdin) } },
) : CredentialStore {
    override fun get(name: String, actor: String): String? {
        // ponytail: runCommand merges stderr into stdout, so a warning printed at exit 0 would join the token; Keychain's
        // `find-generic-password -w` shares this ceiling. A fix needs a runner that keeps the streams apart.
        val (code, out) = run(listOf("secret-tool", "lookup", "service", service, "account", account(name, actor)), "")
        return out.takeIf { code == 0 && it.isNotEmpty() }?.also { mask?.add(it) }
    }

    override fun set(name: String, value: String, actor: String) {
        require(value.none { it == '\n' || it == '\r' || it == '\u0000' }) { "A secret can't contain line breaks." }
        val acct = account(name, actor)
        require(acct.none { it.isISOControl() }) { "A secret's name can't contain control characters." }
        val (code, out) = run(listOf("secret-tool", "store", "--label=SoPhi: $acct", "service", service, "account", acct), value)
        check(code == 0) { "Couldn't save it in the secret store: ${out.trim().ifEmpty { "exit $code" }}" }
        mask?.add(value)
    }

    override fun remove(name: String, actor: String) {
        run(listOf("secret-tool", "clear", "service", service, "account", account(name, actor)), "")
    }

    override fun names(actor: String): List<String> {
        // ponytail: `search` prints every `secret = ...` value and runCommand buffers output in a 0600 temp file; secret-tool
        // has no flag to omit secrets (Keychain's dump-keychain is similar). --unlock keeps locked items from being skipped.
        val (code, out) = run(listOf("secret-tool", "search", "--all", "--unlock", "service", service), "")
        if (code != 0) return emptyList()
        val prefix = if (actor == LOCAL_ACTOR) "" else "$actor/"
        return out.lineSequence().filter { it.startsWith(ACCOUNT_LINE) }.map { it.removePrefix(ACCOUNT_LINE) }
            .filter { if (prefix.isEmpty()) '/' !in it else it.startsWith(prefix) }.map { it.removePrefix(prefix) }.sorted().toList()
    }

    private companion object { const val ACCOUNT_LINE = "attribute.account = " }
}
