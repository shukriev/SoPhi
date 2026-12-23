package dev.sophi.core.credentials

import dev.sophi.core.tools.HostOs
import dev.sophi.core.tools.SystemDesktop
import kotlinx.coroutines.runBlocking
import java.io.File

/** What [osCredentialStore] uses on [os], for messages. */
fun secretStoreName(os: HostOs = HostOs.current): String = when (os) {
    HostOs.MAC -> "macOS Keychain"
    HostOs.LINUX -> "Secret Service (secret-tool)"
    HostOs.WINDOWS -> "Windows Credential Manager"
    HostOs.OTHER -> "no supported secret store"
}

/**
 * This machine's secret store: the Keychain, `secret-tool` (only when it is on PATH and a secret service answers a
 * probe lookup) or the Credential Manager; null elsewhere. There is no plaintext fallback.
 */
fun osCredentialStore(
    service: String = "dev.sophi.credentials",
    mask: SecretMask? = null,
    os: HostOs = HostOs.current,
    onPath: (String) -> Boolean = ::onSystemPath,
    run: (List<String>, String) -> Pair<Int, String> = { args, stdin -> runBlocking { SystemDesktop.runCommand(args, stdin) } },
): CredentialStore? = when (os) {
    HostOs.MAC -> KeychainCredentialStore(service, mask)
    HostOs.WINDOWS -> WindowsCredentialStore(service, mask)
    HostOs.LINUX -> {
        // A lookup that finds nothing exits 1 with no output; a missing D-Bus or secret service says so on stderr.
        val probe = if (onPath("secret-tool")) run(listOf("secret-tool", "lookup", "service", service, "account", "__sophi_probe__"), "") else null
        if (probe != null && (probe.first == 0 || probe.first == 1 && probe.second.isBlank())) SecretToolCredentialStore(service, mask) else null
    }
    HostOs.OTHER -> null
}

private fun onSystemPath(program: String) =
    System.getenv("PATH").orEmpty().split(File.pathSeparator).any { it.isNotBlank() && File(it, program).canExecute() }
