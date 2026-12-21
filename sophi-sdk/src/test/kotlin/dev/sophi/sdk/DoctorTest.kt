package dev.sophi.sdk

import dev.sophi.mcp.config.McpServerConfig
import dev.sophi.mcp.config.McpTransport
import dev.sophi.skills.SkillLock
import dev.sophi.skills.SkillPin
import dev.sophi.skills.skillContentHash
import dev.sophi.mcp.McpClientManager
import dev.sophi.mcp.McpConnector
import dev.sophi.mcp.McpSession
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.delay
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun skillsDir(): Path = Files.createTempDirectory("doctor-skills").also {
    it.resolve("greet.md").writeText("---\nname: greet\ndescription: says hi\n---\nSay hi.\n")
}

private fun server(name: String) = McpServerConfig(name, McpTransport.STDIO, command = listOf(name))

class DoctorTest : FunSpec({
    test("a pinned skill whose files changed is a failing check carrying the refused line") {
        val dir = skillsDir()
        SkillLock.write(dir, mapOf("greet" to SkillPin(source = "github.com/x/y", sha256 = "0".repeat(64))))
        val checks = checkSkillPins(dir, Path.of("/nonexistent-project-skills"))
        checks shouldHaveSize 1
        checks[0].ok shouldBe false
        checks[0].detail shouldContain "Skill 'greet'"
        checks[0].fix!! shouldContain "--update"
    }

    test("an intact pin is ok") {
        val dir = skillsDir()
        SkillLock.write(dir, mapOf("greet" to SkillPin(source = "github.com/x/y", sha256 = skillContentHash(dir, "greet"))))
        checkSkillPins(dir, Path.of("/nonexistent-project-skills")).single().ok shouldBe true
    }

    test("MCP: ok shows the tool count, a throw and a hang past the timeout fail with fix lines") {
        val checks = checkMcpServers(
            listOf(server("good"), server("broken"), server("slow")),
            Path.of("/tmp/mcp.json"),
            connect = { c ->
                when (c.name) {
                    "good" -> 3
                    "broken" -> throw IllegalStateException("command not found: broken")
                    else -> { delay(10.seconds); 1 }
                }
            },
            timeout = 200.milliseconds,
        )
        checks.map { it.ok } shouldBe listOf(true, false, false)
        checks[0].detail shouldContain "3 tools"
        checks[1].detail shouldContain "command not found"
        checks[1].fix!! shouldContain "/tmp/mcp.json"
        checks[2].detail shouldContain "timed out"
        checks[2].fix!! shouldContain "/tmp/mcp.json"
    }

    test("MCP: disabled servers are skipped, and no servers is ok") {
        checkMcpServers(listOf(server("off").copy(enabled = false)), Path.of("mcp.json"), { 1 }, 1.seconds)
            .single().ok shouldBe true
    }

    test("checkCommand: a missing required command fails with the hint as fix; not required is ok with the hint") {
        val required = checkCommand("docker", listOf("no-such-command-xyz", "info"), 2.seconds, required = true, hint = "start Docker Desktop")
        required.ok shouldBe false
        required.fix shouldBe "start Docker Desktop"
        val info = checkCommand("claude", listOf("no-such-command-xyz", "--version"), 2.seconds, required = false, hint = "invoke_claude_code needs the claude CLI")
        info.ok shouldBe true
        info.detail shouldContain "invoke_claude_code needs the claude CLI"
    }

    test("checkCommand: a command that exits 0 is ok") {
        checkCommand("true", listOf("true"), 2.seconds, required = true, hint = "x").ok shouldBe true
    }

    test("mcpToolCounter closes the session even when listing tools fails after the connect") {
        var closed = false
        val session = object : McpSession {
            override suspend fun listTools() = error("list failed")
            override suspend fun callTool(name: String, argumentsJson: String) = ""
            override suspend fun close() { closed = true }
        }
        val counter = mcpToolCounter(McpClientManager(stdioConnector = object : McpConnector {
            override suspend fun connect(config: McpServerConfig) = session
        }))
        shouldThrowAny { counter(server("broken")) }
        closed shouldBe true
    }

    context("checkScheduler") {
        fun bare(): Path = Files.createTempDirectory("sched")
        // A schedule dir with one enabled task, so a missing launchd job matters.
        fun dir(vararg logLines: String): Path = bare().also { d ->
            dev.sophi.schedule.store.TaskStore(d.resolve("tasks.json")).add(dev.sophi.schedule.model.ScheduledTask(
                name = "t", trigger = dev.sophi.schedule.model.Trigger.Manual, mode = dev.sophi.schedule.model.TaskMode.Recurring, prompt = "p"))
            if (logLines.isNotEmpty()) {
                Files.createDirectories(d.resolve(SCHEDULER_LOG).parent)
                d.resolve(SCHEDULER_LOG).writeText(logLines.joinToString("\n", postfix = "\n"))
            }
        }
        fun plist(binary: String): Path = Files.createTempFile("p", ".plist").also {
            it.writeText("<plist><dict><key>ProgramArguments</key><array><string>$binary</string><string>schedule</string></array></dict></plist>")
        }
        val bin = Files.createTempFile("sophi", "").also { it.toFile().setExecutable(true) }.toString()
        val mac = "Mac OS X"

        test("no plist on macOS is a problem with the install-launchd fix") {
            val c = checkScheduler(dir(), Path.of("/nonexistent/x.plist"), mac, launchctl = { 0 }).single { !it.ok }
            c.fix!! shouldContain "install-launchd"
        }
        test("no scheduled tasks: a missing launchd job is fine") {
            val c = checkScheduler(bare(), Path.of("/nonexistent/x.plist"), mac, launchctl = { 1 })
            c.all { it.ok } shouldBe true
            c.any { it.detail.contains("scheduler not needed") } shouldBe true
        }
        test("no tasks but an installed plist is still checked") {
            val c = checkScheduler(bare(), plist("/nonexistent/sophi"), mac, launchctl = { 0 })
            c.any { !it.ok && it.detail.contains("/nonexistent/sophi") } shouldBe true
        }
        test("only disabled tasks count as no scheduled tasks") {
            val d = bare()
            val store = dev.sophi.schedule.store.TaskStore(d.resolve("tasks.json"))
            store.add(dev.sophi.schedule.model.ScheduledTask(
                name = "t", trigger = dev.sophi.schedule.model.Trigger.Manual, mode = dev.sophi.schedule.model.TaskMode.Recurring, prompt = "p", enabled = false))
            checkScheduler(d, Path.of("/nonexistent/x.plist"), mac, launchctl = { 1 }).all { it.ok } shouldBe true
        }
        test("an XML-escaped binary path in the plist is read back un-escaped") {
            val odd = Files.createTempDirectory("a&b").resolve("sophi").also { Files.writeString(it, ""); it.toFile().setExecutable(true) }
            checkScheduler(dir(), plist(odd.toString().replace("&", "&amp;")), mac, launchctl = { 0 }).all { it.ok } shouldBe true
        }
        test("a plist whose binary is missing is a problem") {
            val c = checkScheduler(dir(), plist("/nonexistent/sophi"), mac, launchctl = { 0 })
            c.any { !it.ok && it.detail.contains("/nonexistent/sophi") } shouldBe true
        }
        test("a plist that is not loaded is a problem") {
            checkScheduler(dir(), plist(bin), mac, launchctl = { 1 }).any { !it.ok } shouldBe true
        }
        test("a good install is all ok") {
            checkScheduler(dir("2026-12-17T10:55:00 run-due: 0 due, 0 failed"), plist(bin), mac, launchctl = { 0 }).all { it.ok } shouldBe true
        }
        test("an error line with no clean run-due line after it is shown") {
            val d = dir("2026-12-17T10:55:00 run-due: 1 due, 1 failed (t_1: boom)")
            checkScheduler(d, plist(bin), mac, launchctl = { 0 }).single { !it.ok }.detail shouldContain "boom"
        }
        test("an old error followed by a clean run-due line is not reported") {
            val d = dir("2026-12-17T10:55:00 run-due: 1 due, 1 failed (t_1: boom)", "2026-12-17T10:56:00 run-due: 1 due, 0 failed")
            checkScheduler(d, plist(bin), mac, launchctl = { 0 }).all { it.ok } shouldBe true
        }
        test("an error after the last clean line is reported, the older one is not") {
            val d = dir("x old-error", "2026-12-17T10:56:00 run-due: 2 due, 0 failed", "2026-12-17T10:57:00 run-due: 1 due, 1 failed (t_2: fresh)")
            val c = checkScheduler(d, plist(bin), mac, launchctl = { 0 }).single { !it.ok }
            c.detail shouldContain "fresh"
            c.detail shouldNotContain "old-error"
        }
        test("a warning before a tick that counted it stays reported until a later clean tick") {
            val warned = schedulerTickLine(1, emptyList(), 1)
            val d = dir("alert send failed: discord 500", "2026-12-17T10:55:00 $warned")
            checkScheduler(d, plist(bin), mac, launchctl = { 0 }).single { !it.ok }.detail shouldContain "discord 500"
            val d2 = dir("alert send failed: discord 500", "2026-12-17T10:55:00 $warned", "2026-12-17T10:56:00 ${schedulerTickLine(1, emptyList(), 0)}")
            checkScheduler(d2, plist(bin), mac, launchctl = { 0 }).all { it.ok } shouldBe true
        }
        test("an idle tick neither clears a problem nor counts as one") {
            val warning = "2026-12-17T10:55:00 run-due: alert via telegram failed for t_1: telegram answered 401"
            val warned = "2026-12-17T10:55:01 ${schedulerTickLine(1, emptyList(), 1)}"
            val idle = "2026-12-17T10:56:00 ${schedulerTickLine(0, emptyList(), 0)}"
            val stillBad = checkScheduler(dir(warning, warned, idle, idle), plist(bin), mac, launchctl = { 0 }).single { !it.ok }
            stillBad.detail shouldContain "telegram answered 401"
            stillBad.detail shouldNotContain "0 due"
            val cleared = dir(warning, warned, idle, "2026-12-17T10:58:00 ${schedulerTickLine(1, emptyList(), 0)}", idle)
            checkScheduler(cleared, plist(bin), mac, launchctl = { 0 }).all { it.ok } shouldBe true
            checkScheduler(dir(idle, idle, idle), plist(bin), mac, launchctl = { 0 }).all { it.ok } shouldBe true
        }
        test("the tick line a writer produces round-trips through isCleanTick") {
            isCleanTick(schedulerTickLine(0, emptyList(), 0)) shouldBe false
            isIdleTick(schedulerTickLine(0, emptyList(), 0)) shouldBe true
            isIdleTick("2026-12-17T10:55:00 " + schedulerTickLine(0, emptyList(), 0)) shouldBe true
            isIdleTick(schedulerTickLine(0, emptyList(), 1)) shouldBe false
            isIdleTick(schedulerTickLine(1, emptyList(), 0)) shouldBe false
            isCleanTick("2026-12-17T10:55:00 " + schedulerTickLine(3, emptyList(), 0)) shouldBe true
            isCleanTick(schedulerTickLine(1, emptyList(), 1)) shouldBe false
            isCleanTick(schedulerTickLine(1, listOf("t_1: boom"), 0)) shouldBe false
            schedulerTickLine(1, listOf("t_1: boom"), 0) shouldBe "run-due: 1 due, 1 failed (t_1: boom)"
            schedulerTickLine(0, emptyList(), 2) shouldBe "run-due: 0 due, 0 failed, 2 warnings"
            schedulerTickLine(0, emptyList(), 1) shouldBe "run-due: 0 due, 0 failed, 1 warning"
        }
        test("an interrupt restores the flag and rethrows") {
            var flag = false; var thrown: Throwable? = null
            val th = Thread {
                try { runBounded(listOf("sleep", "30"), 60.seconds) } catch (e: InterruptedException) { thrown = e; flag = Thread.currentThread().isInterrupted }
            }
            th.start(); Thread.sleep(300); th.interrupt(); th.join(10_000)
            (thrown is InterruptedException) shouldBe true
            flag shouldBe true
        }
        test("a fresh install with no log gives no false alarm") {
            checkScheduler(dir(), plist(bin), mac, launchctl = { 0 }).all { it.ok } shouldBe true
        }
        test("a launchctl that outlives its timeout is killed and counts as failed") {
            val t0 = System.currentTimeMillis()
            runBounded(listOf("sleep", "30"), 300.milliseconds) shouldBe 1
            (System.currentTimeMillis() - t0 < 10_000) shouldBe true
            runBounded(listOf("true"), 5.seconds) shouldBe 0
        }
        test("an escape in a log line is not printed") {
            val d = dir("x \u001b[31mboom\u001b[0m")
            checkScheduler(d, plist(bin), mac, launchctl = { 0 }).single { !it.ok }.detail shouldNotContain "\u001b"
        }
        test("on Linux only the log is checked") {
            var called = false
            val d = dir("2026-12-17T10:55:00 run-due: 1 due, 1 failed (t_1: boom)")
            val cs = checkScheduler(d, Path.of("/nonexistent/x.plist"), "Linux", launchctl = { called = true; 1 })
            called shouldBe false
            cs.size shouldBe 1
            cs.single().ok shouldBe false
            checkScheduler(dir(), Path.of("/nonexistent/x.plist"), "Linux", launchctl = { 1 }).all { it.ok } shouldBe true
        }
    }
})
