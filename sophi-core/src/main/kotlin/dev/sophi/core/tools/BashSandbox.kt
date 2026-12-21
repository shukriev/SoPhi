package dev.sophi.core.tools

import java.nio.file.Path

/** [NATIVE]: this computer's own sandbox ([nativeSandboxProblem]); [SEATBELT] is the macOS one by name. */
enum class SandboxMode { OFF, SEATBELT, DOCKER, NATIVE }

const val DEFAULT_DOCKER_IMAGE = "buildpack-deps:bookworm-scm"

/** Whether [os]'s own sandbox works on this computer; asked only for the OS SoPhi runs on. */
fun nativeSandboxAvailable(os: HostOs): Boolean = when (os) {
    HostOs.MAC -> SeatbeltSandbox.available
    HostOs.LINUX -> BubblewrapSandbox.available
    HostOs.WINDOWS -> HostOs.current == HostOs.WINDOWS // Windows PowerShell ships with every Windows
    HostOs.OTHER -> false
}

/** Null when [os]'s own sandbox can run with [network]; otherwise why not, in words for the user. */
fun nativeSandboxProblem(os: HostOs, network: Boolean, available: (HostOs) -> Boolean = ::nativeSandboxAvailable): String? = when (os) {
    HostOs.MAC -> if (available(os)) null else "seatbelt (sandbox-exec) isn't available on this Mac"
    HostOs.LINUX -> if (available(os)) null else "bubblewrap isn't installed or can't run on this computer: install it " +
        "(for example `sudo apt install bubblewrap`) to sandbox commands, or use the Docker sandbox"
    HostOs.WINDOWS -> when {
        !available(os) -> "Windows PowerShell isn't available on this computer"
        !network -> "turning the network off isn't available on Windows yet (the sandbox there limits writes only): " +
            "keep the network on, or use the Docker sandbox"
        else -> null
    }
    HostOs.OTHER -> "there's no built-in sandbox for this system yet; use the Docker sandbox"
}

/**
 * Where `bash` runs, switchable while a session runs: [BashTool] asks [wrap] once per command, so a
 * [set] applies from the next command. A second wall behind [bashReachesOutside], never instead of it.
 */
class BashSandbox(
    private val root: Path,
    private val seatbelt: SeatbeltSandbox = SeatbeltSandbox.forWorkspace(root),
    private val bubblewrap: BubblewrapSandbox = BubblewrapSandbox.forWorkspace(root),
    private val windows: WindowsSandbox = WindowsSandbox(root),
    private val os: HostOs = HostOs.current,
) : AutoCloseable {
    /** One value, swapped whole, so [wrap] never sees a half-switched sandbox. */
    private class State(val mode: SandboxMode, val network: Boolean, val image: String, val docker: DockerSandbox?)

    @Volatile private var state = State(SandboxMode.OFF, true, DEFAULT_DOCKER_IMAGE, null)
    @Volatile private var closed = false

    init { if (os == HostOs.WINDOWS) windows.sweep(os) }

    val mode: SandboxMode get() = state.mode
    val network: Boolean get() = state.network
    val image: String get() = state.image

    /** Null when switched; otherwise why [mode] can't run here, and nothing changed. */
    @Synchronized
    fun set(mode: SandboxMode = this.mode, network: Boolean = this.network, image: String = this.image): String? {
        if (image.startsWith("-")) return "a Docker image name can't start with '-'"
        val old = state
        var docker = old.docker
        when (mode) {
            SandboxMode.SEATBELT -> if (!SeatbeltSandbox.available) return "seatbelt isn't available on this machine (macOS only)"
            SandboxMode.DOCKER -> {
                if (':' in root.toString()) return "a workspace path with ':' can't be mounted in Docker"
                if (!DockerSandbox.available) return "Docker isn't running"
                // a new image or network needs a new container; started now, so a pull happens at switch time
                if (docker == null || network != old.network || image != old.image) {
                    val next = DockerSandbox(root, image, network)
                    try { next.start() } catch (e: Exception) { next.close(); return "Docker couldn't start $image: ${e.message}" }
                    docker = next
                }
            }
            SandboxMode.NATIVE -> {
                nativeSandboxProblem(os, network)?.let { return it }
                if (os == HostOs.WINDOWS && old.mode != SandboxMode.NATIVE) windows.prepare()?.let { return it }
            }
            SandboxMode.OFF -> {}
        }
        if (mode != SandboxMode.DOCKER) docker = null
        state = State(mode, network, image, docker)
        if (old.docker !== docker) old.docker?.close()
        return null
    }

    /**
     * [command] wrapped for the current mode; throws rather than run a Docker-mode command on the host.
     * Windows' native sandbox also needs [lease]'s environment: run commands through [lease].
     */
    fun wrap(command: List<String>): List<String> {
        val s = state
        return when (s.mode) {
            SandboxMode.OFF -> command
            SandboxMode.SEATBELT -> seatbelt.wrap(command, s.network)
            SandboxMode.NATIVE -> when (os) {
                HostOs.MAC -> seatbelt.wrap(command, s.network)
                HostOs.LINUX -> bubblewrap.wrap(command, s.network)
                HostOs.WINDOWS -> windows.wrap(command)
                HostOs.OTHER -> error("no native sandbox on this system")
            }
            SandboxMode.DOCKER -> checkNotNull(s.docker?.takeUnless { closed }) { "the Docker sandbox is closed" }.wrap(command)
        }
    }

    /** A command [lease]d to run, with what to add to its [environment]; [release] when it has finished. */
    class Lease(val command: List<String>, val environment: Map<String, String> = emptyMap(), val release: () -> Unit)

    /** Like [wrap], but a Docker container being switched away keeps running until this command is released. */
    fun lease(command: List<String>): Lease {
        val s = state
        if (s.mode == SandboxMode.NATIVE && os == HostOs.WINDOWS) return Lease(windows.wrap(command), windows.environment(command)) {}
        if (s.mode != SandboxMode.DOCKER) return Lease(wrap(command)) {}
        val docker = checkNotNull(s.docker?.takeUnless { closed }) { "the Docker sandbox is closed" }
        return Lease(docker.acquire(command), release = docker::release)
    }

    @Synchronized
    override fun close() {
        closed = true
        state.docker?.close()
        if (os == HostOs.WINDOWS) windows.release()?.let { System.err.println("sandbox: $it") }
    }
}
