package dev.sophi.core.tools

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Where name lookups go on Linux without IP: nscd, systemd-resolved's varlink socket and the system bus
 * (resolved also answers there). With the network off they'd still leak data out, as mDNSResponder does on a Mac.
 */
val LINUX_LOOKUP_SOCKETS: List<Path> = listOf("/run/nscd/socket", "/var/run/nscd/socket",
    "/run/systemd/resolve/io.systemd.Resolve", "/run/dbus/system_bus_socket", "/var/run/dbus/system_bus_socket").map(Path::of)

/**
 * Folders a command sees empty: the user's runtime folder (session D-Bus, `systemd --user`'s socket,
 * rootless Docker and Podman, Wayland), any of which runs a command outside the sandbox, and X11's
 * sockets, which can type into a terminal. Only those that exist: bwrap can't make a mount point on a read-only root.
 */
fun linuxHiddenDirs(xdgRuntimeDir: String? = System.getenv("XDG_RUNTIME_DIR"),
                    uid: Int? = runCatching { Files.getAttribute(Path.of("/proc/self"), "unix:uid") as Int }.getOrNull()): List<Path> =
    listOfNotNull(xdgRuntimeDir?.takeIf { it.startsWith("/") }, uid?.let { "/run/user/$it" }, "/tmp/.X11-unix")
        .map(Path::of).distinct().filter { Files.isDirectory(it) }

/**
 * Linux's counterpart of [SeatbeltSandbox], on bubblewrap (`bwrap`, what Flatpak uses): the whole
 * filesystem read-only, writes only under [writable] and /dev, its own PID namespace, Docker's sockets
 * covered and the session bus and other runtime sockets hidden ([linuxHiddenDirs]), and with the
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
    /** Mounted over with an empty tmpfs ([linuxHiddenDirs]). */
    private val hidden: List<Path> = linuxHiddenDirs(),
) {
    /** [command] run inside the sandbox; [network] false leaves only loopback and no name lookups. */
    fun wrap(command: List<String>, network: Boolean = true): List<String> = buildList {
        // own PID namespace and /proc: the host's /proc/<pid>/root leads to a filesystem that is writable
        addAll(listOf("bwrap", "--ro-bind", "/", "/", "--dev-bind", "/dev", "/dev", "--unshare-pid", "--proc", "/proc"))
        // -try: a cache folder that doesn't exist yet is skipped rather than failing the command
        writable.forEach { addAll(listOf("--bind-try", "$it", "$it")) }
        // after the binds, so /tmp/.X11-unix is hidden inside a writable /tmp
        hidden.forEach { addAll(listOf("--tmpfs", "$it")) }
        // only those that exist, at their real path: bwrap can't make a mount point on the read-only root, and it
        // resolves an absolute symlink (/var/run -> /run on Debian and Ubuntu) outside the sandbox, so that fails too
        (blockedSockets + if (network) emptyList() else lookupSockets)
            .mapNotNull { runCatching { it.toRealPath() }.getOrNull() }.distinct()
            .forEach { addAll(listOf("--ro-bind", "/dev/null", "$it")) }
        if (!network) add("--unshare-net")
        // die with SoPhi (a timeout kill reaches the command); a new session so it can't type into a terminal
        addAll(listOf("--die-with-parent", "--new-session", "--"))
        addAll(command)
    }

    companion object {
        /** `bwrap` runs here, network namespace included (AppArmor or a kernel switch can forbid user namespaces). */
        val available: Boolean by lazy {
            HostOs.current == HostOs.LINUX && runCatching {
                val p = ProcessBuilder("bwrap", "--ro-bind", "/", "/", "--unshare-net", "--unshare-pid", "--proc", "/proc", "--", "true").redirectErrorStream(true).start()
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
