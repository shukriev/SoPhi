package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists

private fun BashTool.run(command: String) = runBlocking {
    execute(kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }.toString())
}

class WindowsSandboxTest : FunSpec({
    test("argv becomes one Windows command line that CommandLineToArgvW splits back the same") {
        windowsCommandLine(listOf("a", "b c", "d\"e", "f\\", "g h\\", "i\\\"j", "", "k\\l")) shouldBe
            "a \"b c\" \"d\\\"e\" f\\ \"g h\\\\\" \"i\\\\\\\"j\" \"\" k\\l"
    }

    test("the wrapped command is PowerShell running the low-integrity helper with the command line inside") {
        val argv = WindowsSandbox(Path.of("C:\\ws"), Path.of("C:\\Temp\\sophi-low")).wrap(listOf("powershell.exe", "-Command", "dir 'a b'"))
        argv.dropLast(1) shouldBe listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand")
        val script = String(Base64.getDecoder().decode(argv.last()), Charsets.UTF_16LE)
        script shouldContain "S-1-16-4096" // low integrity
        script shouldContain "0x2000" // kill the whole tree when the job closes
        val b64 = { s: String -> Base64.getEncoder().encodeToString(s.toByteArray()) }
        script shouldContain b64("powershell.exe -Command \"dir 'a b'\"")
        script shouldContain b64("C:\\Temp\\sophi-low")
    }

    test("the labels the workspace and the sandbox temp folder get: low, inherited by files and folders") {
        WindowsSandbox(Path.of("C:\\ws"), Path.of("C:\\Temp\\sophi-low")).labelCommands() shouldBe listOf(
            listOf("icacls", "C:\\ws", "/setintegritylevel", "(OI)(CI)L"),
            listOf("icacls", "C:\\Temp\\sophi-low", "/setintegritylevel", "(OI)(CI)L"),
        )
    }

    test("Windows sandboxes writes but can't turn the network off, and says so") {
        nativeSandboxProblem(HostOs.WINDOWS, network = true, available = { true }) shouldBe null
        nativeSandboxProblem(HostOs.WINDOWS, network = false, available = { true })!! shouldContain "network"
    }

    context("on Windows (skipped elsewhere: low-integrity tokens and Job objects need Windows)").config(enabled = HostOs.current == HostOs.WINDOWS) {
        test("a write outside the workspace is denied; inside works") {
            val ws = createTempDirectory("ws")
            val elsewhere = createTempDirectory(Path.of(System.getProperty("user.home")), "sophi-win-test")
            try {
                val sandbox = BashSandbox(ws)
                sandbox.set(SandboxMode.NATIVE) shouldBe null
                val tool = BashTool(ws, sandbox)
                val outside = elsewhere.resolve("x")
                tool.run(if (shellIsPowerShell) "New-Item -ItemType File '$outside'" else "touch '$outside'")
                outside.exists() shouldBe false
                tool.run(if (shellIsPowerShell) "New-Item -ItemType File inside | Out-Null; 'made'" else "touch inside && echo made") shouldContain "made"
                ws.resolve("inside").exists() shouldBe true
            } finally { elsewhere.toFile().deleteRecursively() }
        }
    }
})
