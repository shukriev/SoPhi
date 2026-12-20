package dev.sophi.core.tools

import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Where name lookups go on Linux without IP: nscd, systemd-resolved's varlink socket and the system bus
 * (resolved also answers there). With the network off they'd still leak data out, as mDNSResponder does on a Mac.
 */
val LINUX_LOOKUP_SOCKETS: List<Path> = listOf("/run/nscd/socket", "/var/run/nscd/socket",
    "/run/systemd/resolve/io.systemd.Resolve", "/run/dbus/system_bus_socket", "/var/run/dbus/system_bus_socket").map(Path::of)

/**
 * Linux's counterpart of [SeatbeltSandbox], on bubblewrap (`bwrap`, what Flatpak uses): the whole
 * filesystem read-only, writes only under [writable] and /dev, Docker's socket covered, and with the
 * network off a fresh network namespace (only loopback) and the name-lookup sockets covered.
 * Paths go in as separate arguments, so a workspace name can't change the rules.
 *
 * When bwrap is missing or user namespaces are forbidden ([available] false) commands run as before.
 */
class BubblewrapSandbox(
    /** As given, not resolved: bwrap follows a symlinked path the same way inside the sandbox as outside. */
    val writable: List<Path>,
    /** Unix sockets no command may connect to; a read-only mount doesn't stop connect(), so each is covered with /dev/null. */
    private val blockedSockets: List<Path> = dockerSockets() + Path.of("/run/docker.sock"),
    private val lookupSockets: List<Path> = LINUX_LOOKUP_SOCKETS,
) {
    /** [command] run inside the sandbox; [network] false leaves only loopback and no name lookups. */
    fun wrap(command: List<String>, network: Boolean = true): List<String> = buildList {
        addAll(listOf("bwrap", "--ro-bind", "/", "/", "--dev-bind", "/dev", "/dev"))
        // -try: a cache folder that doesn't exist yet is skipped rather than failing the command
        writable.forEach { addAll(listOf("--bind-try", "$it", "$it")) }
        (blockedSockets + if (network) emptyList() else lookupSockets).distinct()
            .forEach { addAll(listOf("--ro-bind-try", "/dev/null", "$it")) }
        if (!network) add("--unshare-net")
        // die with SoPhi (a timeout kill reaches the command); a new session so it can't type into a terminal
        addAll(listOf("--die-with-parent", "--new-session", "--"))
        addAll(command)
    }

    companion object {
        /** `bwrap` runs here, network namespace included (AppArmor or a kernel switch can forbid user namespaces). */
        val available: Boolean by lazy {
            HostOs.current == HostOs.LINUX && runCatching {
                val p = ProcessBuilder("bwrap", "--ro-bind", "/", "/", "--unshare-net", "--", "true").redirectErrorStream(true).start()
                p.outputStream.close()
                p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0
            }.getOrDefault(false)
        }

        /** Same places as [SeatbeltSandbox.forWorkspace], with Linux's temp folders. */
        fun forWorkspace(root: Path, home: Path = Path.of(System.getProperty("user.home"))) = BubblewrapSandbox(
            listOf(root, Path.of("/tmp"), Path.of("/var/tmp"), Path.of(System.getProperty("java.io.tmpdir"))) +
                listOf(".cache", ".npm", ".gradle/caches", ".m2/repository").map(home::resolve)
        )
    }
}
