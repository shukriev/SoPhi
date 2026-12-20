package dev.sophi.cli

import dev.sophi.core.tools.HostOs
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class SandboxStatusTest : FunSpec({
    test("macOS: native writes only to the workspace, temp folders and tool caches") {
        val line = nativeSandboxStatus(HostOs.MAC, network = false)
        line shouldContain "network off"
        line shouldContain "workspace, temp folders and tool caches"
    }

    test("Linux: native writes only to the workspace, temp folders and tool caches") {
        val line = nativeSandboxStatus(HostOs.LINUX, network = true)
        line shouldContain "network on"
        line shouldContain "workspace, temp folders and tool caches"
    }

    test("Windows: says tool caches under %LOCALAPPDATA% aren't writable and the network can't be turned off") {
        val line = nativeSandboxStatus(HostOs.WINDOWS, network = true)
        line shouldContain "network on"
        line shouldContain "%LOCALAPPDATA%"
        line shouldContain "can't be turned off"
        line shouldNotContain "temp folders and tool caches"
    }

    test("another system: no native sandbox, and says so") {
        nativeSandboxStatus(HostOs.OTHER, network = true) shouldContain "isn't available on this computer"
    }
})
