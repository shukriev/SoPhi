package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists

private fun BashTool.run(command: String) = runBlocking {
    execute(kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }.toString())
}

class BubblewrapSandboxTest : FunSpec({
    val ws = Path.of("/home/me/ws")
    val sb = BubblewrapSandbox(listOf(ws, Path.of("/tmp")), blockedSockets = listOf(Path.of("/run/docker.sock")),
        lookupSockets = listOf(Path.of("/run/nscd/socket")))

    test("everything read-only, /dev usable, writable places bound read-write, then the command") {
        val argv = sb.wrap(listOf("sh", "-c", "echo hi"), network = true)
        argv.take(7) shouldBe listOf("bwrap", "--ro-bind", "/", "/", "--dev-bind", "/dev", "/dev")
        argv shouldContainInOrder listOf("--bind-try", "/home/me/ws", "/home/me/ws")
        argv shouldContainInOrder listOf("--bind-try", "/tmp", "/tmp")
        argv shouldContain "--die-with-parent"
        argv shouldContain "--new-session"
        argv.takeLast(4) shouldBe listOf("--", "sh", "-c", "echo hi")
    }

    test("Docker's socket is always covered; network on keeps name lookups and the network") {
        val argv = sb.wrap(listOf("true"), network = true)
        argv shouldContainInOrder listOf("--ro-bind-try", "/dev/null", "/run/docker.sock")
        argv shouldNotContain "--unshare-net"
        argv shouldNotContain "/run/nscd/socket"
    }

    test("network off unshares the network and covers the name-lookup sockets") {
        val argv = sb.wrap(listOf("true"), network = false)
        argv shouldContain "--unshare-net"
        argv shouldContainInOrder listOf("--ro-bind-try", "/dev/null", "/run/nscd/socket")
    }

    test("a path that starts with -- stays a path, never an option: bwrap takes options and paths positionally") {
        // bwrap parses each option's arguments by position, so a weird name can't be read as a flag
        val odd = BubblewrapSandbox(listOf(Path.of("/w/--unshare-all")), emptyList(), emptyList())
        odd.wrap(listOf("true"), true) shouldContainInOrder listOf("--bind-try", "/w/--unshare-all", "/w/--unshare-all")
    }

    test("by default the workspace, temp and tool caches are writable, not the rest of home") {
        val home = Path.of("/home/someone")
        val w = BubblewrapSandbox.forWorkspace(createTempDirectory("ws"), home).writable
        w shouldContain Path.of("/tmp")
        w shouldContain Path.of("/var/tmp")
        w shouldContain home.resolve(".cache")
        w shouldContain home.resolve(".m2/repository")
        w shouldNotContain home
        w shouldNotContain home.resolve(".gradle")
    }

    context("on Linux with bubblewrap (skipped elsewhere: real bwrap runs need Linux)").config(enabled = BubblewrapSandbox.available) {
        test("a write outside the workspace fails; inside works; reading anywhere works; network off blocks the network") {
            val ws = createTempDirectory("ws")
            val elsewhere = createTempDirectory(Path.of(System.getProperty("user.home")), "sophi-bwrap-test")
            try {
                val sandbox = BashSandbox(ws, bubblewrap = BubblewrapSandbox(listOf(ws), dockerSockets(), emptyList()))
                sandbox.set(SandboxMode.NATIVE) shouldBe null
                val tool = BashTool(ws, sandbox)
                tool.run("touch '$elsewhere/x'") shouldContain "Read-only file system"
                elsewhere.resolve("x").exists() shouldBe false
                tool.run("touch inside && echo made") shouldContain "made"
                tool.run("cat /etc/hostname /etc/passwd") shouldContain "root"
                sandbox.set(SandboxMode.NATIVE, network = false) shouldBe null
                // /proc/net follows the command's own network namespace: only loopback is left
                tool.run("tail -n +3 /proc/net/dev | cut -d: -f1 | tr -d ' '") shouldBe "lo\n"
            } finally { elsewhere.toFile().deleteRecursively() }
        }
    }
})
