package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class ShellProcessTest : FunSpec({

    fun run(env: Map<String, String>, command: String): String {
        val process = shellProcess(command) { putAll(env) }.redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().readText().trim().also { process.waitFor() }
    }

    // A comma-decimal locale made awk print 12,50 and the printf builtin reject 12.5 outright.
    test("numbers format with a dot under a comma-decimal LC_NUMERIC") {
        run(mapOf("LANG" to "de_DE.UTF-8", "LC_NUMERIC" to "de_DE.UTF-8"),
            """awk 'BEGIN{printf "%.2f\n", 12.5}'; printf '%.2f\n' 12.5""") shouldBe "12.50\n12.50"
    }

    test("an LC_ALL locale still gets dot decimals and keeps the rest of its settings") {
        run(mapOf("LC_ALL" to "de_DE.UTF-8"),
            """awk 'BEGIN{printf "%.2f\n", 12.5}'; echo "${'$'}LANG ${'$'}{LC_ALL-unset}"""") shouldBe
            "12.50\nde_DE.UTF-8 unset"
    }
})

class ShellArgvTest : FunSpec({
    test("os names map to the right host") {
        HostOs.of("Mac OS X") shouldBe HostOs.MAC
        HostOs.of("Linux") shouldBe HostOs.LINUX
        HostOs.of("Windows 11") shouldBe HostOs.WINDOWS
        HostOs.of("FreeBSD") shouldBe HostOs.OTHER
    }
    test("macOS runs sh -c") { shellArgv(HostOs.MAC, "ls", hasSh = true) shouldBe listOf("sh", "-c", "ls") }
    test("Linux runs sh -c") { shellArgv(HostOs.LINUX, "ls", hasSh = true) shouldBe listOf("sh", "-c", "ls") }
    test("Windows with sh on PATH (Git for Windows) runs sh -c") { shellArgv(HostOs.WINDOWS, "ls", hasSh = true) shouldBe listOf("sh", "-c", "ls") }
    test("Windows without sh runs PowerShell") {
        shellArgv(HostOs.WINDOWS, "dir", hasSh = false) shouldBe
            listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", "dir")
    }
    test("other systems still run sh -c") { shellArgv(HostOs.OTHER, "ls", hasSh = false) shouldBe listOf("sh", "-c", "ls") }
})
