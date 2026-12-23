package dev.sophi.core.tools

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists

private fun BashTool.run(command: String) = runBlocking {
    execute(kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }.toString())
}

class BubblewrapSandboxTest : FunSpec({
    val ws = Path.of("/home/me/ws")
    // real files at their real path (macOS's temp folder is under a symlink): wrap covers only sockets that exist
    val run = createTempDirectory("run").toRealPath()
    val docker = run.resolve("docker.sock").createFile().toString()
    val nscd = run.resolve("nscd.socket").createFile().toString()
    val sb = BubblewrapSandbox(listOf(ws, Path.of("/tmp")), blockedSockets = listOf(Path.of(docker)),
        lookupSockets = listOf(Path.of(nscd)))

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
        argv shouldContainInOrder listOf("--ro-bind", "/dev/null", docker)
        argv shouldNotContain "--unshare-net"
        argv shouldNotContain nscd
    }

    test("network off unshares the network and covers the name-lookup sockets") {
        val argv = sb.wrap(listOf("true"), network = false)
        argv shouldContain "--unshare-net"
        argv shouldContainInOrder listOf("--ro-bind", "/dev/null", nscd)
    }

    test("a socket is covered at its real path, once; one that doesn't exist is skipped (bwrap can't make its mount point)") {
        // as /var/run -> /run on Debian and Ubuntu: bwrap resolves that symlink outside the sandbox and fails
        val varRun = createTempDirectory("var").resolve("run").createSymbolicLinkPointingTo(run)
        val argv = BubblewrapSandbox(listOf(ws), listOf(varRun.resolve("docker.sock"), Path.of(docker), run.resolve("gone.sock")),
            emptyList(), emptyList()).wrap(listOf("true"), network = true)
        argv.windowed(3).count { it == listOf("--ro-bind", "/dev/null", docker) } shouldBe 1
        argv.none { it.contains("gone.sock") || it.startsWith(varRun.toString()) } shouldBe true
    }

    test("own PID namespace and /proc: /proc/<pid>/root of a process outside can't reach the host's writable filesystem") {
        val argv = sb.wrap(listOf("true"), network = true)
        argv shouldContain "--unshare-pid"
        argv shouldContainInOrder listOf("--proc", "/proc")
        argv.indexOf("--proc") shouldBeGreaterThan argv.indexOf("--ro-bind")
    }

    test("hidden folders (session bus, systemd, rootless Docker/Podman, X11) get an empty tmpfs, after the writable binds") {
        val run = Path.of("/run/user/1000")
        val hid = BubblewrapSandbox(listOf(Path.of("/tmp")), emptyList(), emptyList(), hidden = listOf(run, Path.of("/tmp/.X11-unix")))
        val argv = hid.wrap(listOf("true"), true)
        argv shouldContainInOrder listOf("--tmpfs", "/run/user/1000")
        argv shouldContainInOrder listOf("--bind-try", "/tmp", "/tmp", "--tmpfs", "/tmp/.X11-unix")
    }

    test("by default the user's runtime folder is hidden when it exists, and Docker Desktop for Linux's socket is covered") {
        val run = createTempDirectory("run")
        val home = Path.of("/home/someone")
        linuxHiddenDirs(run.toString(), uid = null) shouldContain run
        linuxHiddenDirs(null, uid = 4242) shouldNotContain Path.of("/run/user/4242") // doesn't exist here
        dockerSockets(home) shouldContain home.resolve(".docker/desktop/docker.sock")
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
                // /proc/net follows the command's own network namespace: no route out. Not "only lo": a kernel with
                // tunnel modules loaded (Docker Desktop's) puts down, addressless tunl0/gre0/sit0 in every namespace
                tool.run("tail -n +2 /proc/net/route | wc -l | tr -d ' '") shouldBe "0\n"
                // its own PID namespace: SoPhi's JVM (and every other host process) isn't there to reach through /proc/<pid>/root
                tool.run("test -e /proc/${ProcessHandle.current().pid()}/root$elsewhere && echo seen || echo hidden") shouldContain "hidden"
            } finally { elsewhere.toFile().deleteRecursively() }
        }
    }
})
