package dev.sophi.core.credentials

import dev.sophi.core.tools.HostOs
import dev.sophi.core.tools.SystemDesktop
import dev.sophi.core.tools.findOnPath
import kotlinx.coroutines.runBlocking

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
    onPath: (String) -> Boolean = { findOnPath(it) != null },
    run: (List<String>, String) -> Pair<Int, String> = { args, stdin -> runBlocking { SystemDesktop.runCommand(args, stdin) } },
): CredentialStore? = when (os) {
    HostOs.MAC -> KeychainCredentialStore(service, mask)
    HostOs.WINDOWS -> WindowsCredentialStore(service, mask)
    HostOs.LINUX -> if (onPath("secret-tool")) SecretToolCredentialStore(service, mask, run).takeIf { it.available() } else null
    HostOs.OTHER -> null
}
