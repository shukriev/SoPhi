package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.collections.shouldNotContain
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun BashTool.run(command: String) = runBlocking {
    execute(kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }.toString())
}

class WindowsSandboxTest : FunSpec({
    test("argv becomes one Windows command line that CommandLineToArgvW splits back the same") {
        windowsCommandLine(listOf("a", "b c", "d\"e", "f\\", "g h\\", "i\\\"j", "", "k\\l")) shouldBe
            "a \"b c\" \"d\\\"e\" f\\ \"g h\\\\\" \"i\\\\\\\"j\" \"\" k\\l"
    }

    test("the wrapped command is PowerShell running the low-integrity helper; the command line and temp folder go in the environment") {
        val box = WindowsSandbox(Path.of("C:\\ws"), Path.of("C:\\Temp\\sophi-low"))
        val argv = box.wrap(listOf("powershell.exe", "-Command", "dir 'a b'"))
        argv.dropLast(1) shouldBe listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-EncodedCommand")
        val script = String(Base64.getDecoder().decode(argv.last()), Charsets.UTF_16LE)
        script shouldContain "S-1-16-4096" // low integrity
        script shouldContain "0x2000" // kill the whole tree when the job closes
        script shouldContain SANDBOX_COMMAND_ENV
        box.environment(listOf("powershell.exe", "-Command", "dir 'a b'")) shouldBe mapOf(
            SANDBOX_COMMAND_ENV to "powershell.exe -Command \"dir 'a b'\"",
            SANDBOX_TEMP_ENV to "C:\\Temp\\sophi-low",
            SANDBOX_HELPER_ENV to defaultHelperDll().toString(),
        )
    }

    test("the helper is compiled once to a DLL in SoPhi's cache, named by a hash of its source, and loaded from there") {
        defaultHelperDll().parent shouldBe Path.of(System.getProperty("user.home"), ".sophi", "cache")
        defaultHelperDll().fileName.toString() shouldMatch Regex("sandbox-helper-[0-9a-f]{16}\\.dll")
        val script = String(Base64.getDecoder().decode(WindowsSandbox(Path.of("C:\\ws")).wrap(listOf("x")).last()), Charsets.UTF_16LE)
        script shouldContain "-OutputAssembly"
        script shouldContain "Add-Type -Path"
        script shouldContain SANDBOX_HELPER_ENV
    }

    test("a DLL where sandboxed commands can write (workspace, sandbox temp) is never used: one could swap it") {
        val ws = Path.of("C:\\ws"); val low = Path.of("C:\\Temp\\sophi-low")
        for (dll in listOf(ws.resolve("h.dll"), low.resolve("cache").resolve("h.dll"))) {
            WindowsSandbox(ws, low, dll).environment(listOf("x")).keys shouldNotContain SANDBOX_HELPER_ENV
        }
        WindowsSandbox(ws, low, null).environment(listOf("x")).keys shouldNotContain SANDBOX_HELPER_ENV
    }

    test("a long command doesn't grow the command line past Windows' 32,767-character limit") {
        val box = WindowsSandbox(Path.of("C:\\ws"))
        val long = "x".repeat(30_000)
        val argv = box.wrap(listOf("powershell.exe", "-Command", long))
        windowsCommandLine(argv).length shouldBeLessThan 32_767
        argv shouldBe box.wrap(listOf("true")) // the command isn't in it at all
        box.environment(listOf("powershell.exe", "-Command", long))[SANDBOX_COMMAND_ENV]!! shouldContain long
    }

    test("the labels the workspace and the sandbox temp folder get: low, inherited by files and folders") {
        WindowsSandbox(Path.of("C:\\ws"), Path.of("C:\\Temp\\sophi-low")).labelCommands() shouldBe listOf(
            listOf("icacls", "C:\\ws", "/setintegritylevel", "(OI)(CI)L"),
            listOf("icacls", "C:\\Temp\\sophi-low", "/setintegritylevel", "(OI)(CI)L"),
        )
    }

    test("folders to take the Low label off: on Windows, those whose SoPhi has gone and no running SoPhi still uses") {
        val records = listOf(LabelRecord(1, "C:\\a"), LabelRecord(2, "C:\\b"), LabelRecord(3, "c:\\B"), LabelRecord(4, "C:\\c"))
        val alive = { pid: Long -> pid == 3L || pid == 4L }
        staleLabels(HostOs.WINDOWS, records, alive) shouldBe listOf("C:\\a") // b is still used by 3 (case doesn't matter on Windows)
        for (os in listOf(HostOs.MAC, HostOs.LINUX, HostOs.OTHER)) staleLabels(os, records, alive) shouldBe emptyList()
    }

    test("taking the label off resets the folder and everything in it to Medium, the level of an unlabelled file") {
        unlabelCommand("C:\\ws") shouldBe listOf("icacls", "C:\\ws", "/setintegritylevel", "(OI)(CI)M", "/T", "/C", "/Q")
    }

    context("the record of labelled folders") {
        val ws = Path.of("C:\\ws")
        fun box(record: Path, pid: Long, alive: Set<Long>, ran: MutableList<List<String>>, fail: Set<String> = emptySet()) =
            WindowsSandbox(ws, createTempDirectory("low"), null, record, pid, { it in alive }) { cmd ->
                ran += cmd; if (cmd[1] in fail) "denied" else null
            }

        test("prepare writes the workspace down before labelling it; release takes it out and the label off") {
            val record = createTempDirectory("home").resolve("sandbox-labels.txt")
            val ran = mutableListOf<List<String>>()
            val b = box(record, 7, setOf(7), ran)
            b.prepare() shouldBe null
            record.readText() shouldBe "7\tC:\\ws\n"
            b.release() shouldBe null
            record.readText() shouldBe ""
            ran.last() shouldBe unlabelCommand("C:\\ws")
        }

        test("release leaves the label when another running SoPhi uses the same workspace") {
            val record = createTempDirectory("home").resolve("sandbox-labels.txt")
            val ran = mutableListOf<List<String>>()
            box(record, 8, setOf(7, 8), ran).prepare() shouldBe null
            val b = box(record, 7, setOf(7, 8), ran)
            b.prepare() shouldBe null
            ran.clear()
            b.release() shouldBe null
            ran shouldBe emptyList()
            record.readText() shouldBe "8\tC:\\ws\n"
        }

        test("preparing twice (sandbox turned off and on again) writes the workspace down once, and release still unlabels") {
            val record = createTempDirectory("home").resolve("sandbox-labels.txt")
            val ran = mutableListOf<List<String>>()
            val b = box(record, 7, setOf(7), ran)
            b.prepare() shouldBe null
            b.prepare() shouldBe null
            record.readText() shouldBe "7\tC:\\ws\n"
            b.release() shouldBe null
            record.readText() shouldBe ""
            ran.last() shouldBe unlabelCommand("C:\\ws")
        }

        test("release does nothing when this sandbox never labelled anything") {
            val record = createTempDirectory("home").resolve("sandbox-labels.txt")
            val ran = mutableListOf<List<String>>()
            box(record, 7, setOf(7), ran).release() shouldBe null
            ran shouldBe emptyList()
        }

        test("sweep takes the label off what a crashed SoPhi left, keeps what a running one uses, and retries what failed") {
            val record = createTempDirectory("home").resolve("sandbox-labels.txt")
            val stuck = createTempDirectory("stuck").toString()
            val leftovers = "1\tC:\\gone\n2\t$stuck\n3\tC:\\deleted\n9\tC:\\live\n"
            record.writeText(leftovers)
            val ran = mutableListOf<List<String>>()
            for (os in listOf(HostOs.MAC, HostOs.LINUX, HostOs.OTHER)) box(record, 7, setOf(7, 9), ran).sweep(os)
            ran shouldBe emptyList()
            box(record, 7, setOf(7, 9), ran, fail = setOf(stuck, "C:\\deleted")).sweep(HostOs.WINDOWS)
            ran shouldBe listOf(unlabelCommand("C:\\gone"), unlabelCommand(stuck), unlabelCommand("C:\\deleted"))
            record.readText() shouldBe "2\t$stuck\n9\tC:\\live\n" // C:\deleted no longer exists: nothing left to unlabel
        }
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
                // longer than -EncodedCommand could carry: the command line goes in through the environment
                val long = "x".repeat(12_000)
                tool.run(if (shellIsPowerShell) "'$long'.Length" else "printf %s $long | wc -c") shouldContain "12000"
            } finally { elsewhere.toFile().deleteRecursively() }
        }

        fun lowLabelled(dir: Path): Boolean {
            val p = ProcessBuilder("icacls", dir.toString()).redirectErrorStream(true).start()
            return p.inputStream.bufferedReader().readText().contains("Low Mandatory Level").also { p.waitFor() }
        }

        test("the workspace loses its Low label when the session ends, and a crashed session's label goes at the next start") {
            val ws = createTempDirectory("ws")
            val record = createTempDirectory("home").resolve("sandbox-labels.txt")
            val windows = { root: Path -> WindowsSandbox(root, createTempDirectory("low"), null, record) }
            val sandbox = BashSandbox(ws, windows = windows(ws))
            sandbox.set(SandboxMode.NATIVE) shouldBe null
            BashTool(ws, sandbox).run(if (shellIsPowerShell) "New-Item -ItemType File made | Out-Null" else "touch made")
            lowLabelled(ws) shouldBe true
            lowLabelled(ws.resolve("made")) shouldBe true
            sandbox.close()
            lowLabelled(ws) shouldBe false
            lowLabelled(ws.resolve("made")) shouldBe false

            // a crash: labelled, written down under a SoPhi that has since exited
            val dead = ProcessBuilder("cmd", "/c", "exit").start().also { it.waitFor() }.pid()
            WindowsSandbox(ws, createTempDirectory("low"), null, record, pid = dead).prepare() shouldBe null
            lowLabelled(ws) shouldBe true
            BashSandbox(createTempDirectory("other"), windows = windows(createTempDirectory("other")))
            lowLabelled(ws) shouldBe false
            record.readText() shouldBe ""
        }

        // starts a grandchild by CreateProcess, writes its pid to pid.txt, then waits; from sh, through powershell.exe
        fun spawner(): String {
            val ps = "\$p = [Diagnostics.Process]::Start('powershell.exe', '-NoProfile -Command Start-Sleep 120'); " +
                "Set-Content pid.txt \$p.Id; Start-Sleep 120"
            return if (shellIsPowerShell) ps else "powershell.exe -NoProfile -Command '$ps'"
        }
        fun pidIn(ws: Path): Long {
            val f = ws.resolve("pid.txt")
            val deadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < deadline) {
                runCatching { f.toFile().readText().trim().toLong() }.getOrNull()?.let { return it }
                Thread.sleep(200)
            }
            error("the sandboxed command never wrote its child's pid")
        }
        fun gone(pid: Long): Boolean {
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                if (ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)) return true
                Thread.sleep(200)
            }
            return false
        }

        test("a timeout takes down the whole low-integrity process tree") {
            val ws = createTempDirectory("ws")
            val sandbox = BashSandbox(ws)
            sandbox.set(SandboxMode.NATIVE) shouldBe null
            val out = runBlocking {
                BashTool(ws, sandbox).execute(kotlinx.serialization.json.buildJsonObject {
                    put("command", kotlinx.serialization.json.JsonPrimitive(spawner()))
                    put("timeoutSeconds", kotlinx.serialization.json.JsonPrimitive(20))
                }.toString())
            }
            out shouldContain "timed out"
            gone(pidIn(ws)) shouldBe true
        }

        test("bash_kill takes down the whole low-integrity process tree") {
            val ws = createTempDirectory("ws")
            val sandbox = BashSandbox(ws)
            sandbox.set(SandboxMode.NATIVE) shouldBe null
            val jobs = BashJobs(createTempDirectory("jobs"))
            try {
                val started = runBlocking {
                    BashTool(ws, sandbox, jobs).execute(kotlinx.serialization.json.buildJsonObject {
                        put("command", kotlinx.serialization.json.JsonPrimitive(spawner()))
                        put("background", kotlinx.serialization.json.JsonPrimitive(true))
                    }.toString())
                }
                val id = Regex("job (\\S+) started").find(started)!!.groupValues[1]
                val pid = pidIn(ws)
                jobs.kill(null, id)
                gone(pid) shouldBe true
            } finally { jobs.close() }
        }
    }
})
