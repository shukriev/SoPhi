package dev.sophi.core.credentials

import dev.sophi.core.tools.HostOs
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf

class OsCredentialStoreTest : FunSpec({
    val never: (List<String>, String) -> Pair<Int, String> = { _, _ -> error("no command expected") }

    test("macOS and Windows pick their own store without probing") {
        osCredentialStore(os = HostOs.MAC, onPath = { false }, run = never).shouldBeInstanceOf<KeychainCredentialStore>()
        osCredentialStore(os = HostOs.WINDOWS, onPath = { false }, run = never).shouldBeInstanceOf<WindowsCredentialStore>()
        osCredentialStore(os = HostOs.OTHER, onPath = { true }, run = never) shouldBe null
    }

    test("Linux needs secret-tool on PATH") {
        osCredentialStore(os = HostOs.LINUX, onPath = { false }, run = never) shouldBe null
    }

    test("Linux probes with a lookup that finds nothing") {
        val calls = mutableListOf<List<String>>()
        val store = osCredentialStore(os = HostOs.LINUX, onPath = { it == "secret-tool" }, run = { args, _ -> calls += args; 1 to "" })
        store.shouldBeInstanceOf<SecretToolCredentialStore>()
        calls.single() shouldBe listOf("secret-tool", "lookup", "service", "dev.sophi.credentials", "account", "__sophi_probe__")
    }

    test("Linux without a running secret service has no store") {
        for (msg in listOf("Cannot autolaunch D-Bus without X11 \$DISPLAY", "The name org.freedesktop.secrets was not provided by any .service files")) {
            osCredentialStore(os = HostOs.LINUX, onPath = { true }, run = { _, _ -> 1 to msg }) shouldBe null
        }
    }

    test("store names") {
        secretStoreName(HostOs.MAC) shouldBe "macOS Keychain"
        secretStoreName(HostOs.LINUX) shouldBe "Secret Service (secret-tool)"
        secretStoreName(HostOs.WINDOWS) shouldBe "Windows Credential Manager"
    }
})
