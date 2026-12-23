package dev.sophi.core.credentials

import dev.sophi.core.tools.HostOs
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe

class WindowsCredentialStoreTest : FunSpec({
    val store = WindowsCredentialStore(service = "dev.sophi.test")
    afterTest { store.remove("roundtrip") }

    test("set, get, names and remove round-trip a tricky value").config(enabledIf = { HostOs.current == HostOs.WINDOWS }) {
        val value = """a"b ${'$'}c\d e"""
        store.set("roundtrip", value)
        store.get("roundtrip") shouldBe value
        store.names() shouldContain "roundtrip"
        store.remove("roundtrip")
        store.get("roundtrip") shouldBe null
    }
})
