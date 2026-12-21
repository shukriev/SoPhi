package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.extensions.HookPoint
import dev.sophi.extensions.hooks.ForeignHook
import dev.sophi.extensions.hooks.ForeignHooks
import dev.sophi.extensions.hooks.HookFile
import java.nio.file.Path

/**
 * Where Claude Code and Codex hooks are read from, and where project trust is kept (shared with permissions).
 * User files (~/.claude, ~/.codex) run only when [userHooks] is on (`--other-agent-user-hooks`, off by default).
 */
data class HookDirs(val home: Path, val codexHome: Path, val cwd: Path, val trustFile: Path, val userHooks: Boolean = false) {
    fun load(): List<HookFile> = ForeignHooks.load(home, codexHome, cwd, trustFile)
    fun runs(f: HookFile) = f.active && (f.project || userHooks)

    companion object {
        fun default(userHooks: Boolean): HookDirs {
            val home = Path.of(System.getProperty("user.home"))
            return HookDirs(home, ForeignHooks.codexHome(home), Path.of("").toAbsolutePath(), home.resolve(".sophi/permissions-trust.json"), userHooks)
        }
    }
}

private const val USER_HOOKS_HOW = "turn on with --other-agent-user-hooks or the other-agent-user-hooks setting"

/** The hooks the chat runs, and a start-line notice when user hook files are off or project ones wait for trust. */
data class LoadedHooks(val hooks: List<ForeignHook>, val notice: String?)

fun loadForeignHooks(dirs: HookDirs): LoadedHooks {
    val files = dirs.load()
    val off = files.filter { !it.project && !dirs.userHooks }
    val waiting = files.filter { !it.active }
    val notices = listOfNotNull(
        off.takeIf { it.isNotEmpty() }?.let { o ->
            "${o.size} user hook file(s) (${o.joinToString { it.path.toString() }}) are off — $USER_HOOKS_HOW."
        },
        waiting.takeIf { it.isNotEmpty() }?.let { w ->
            "${w.size} project hook file(s) (${w.joinToString { dirs.cwd.relativize(it.path).toString() }}) are not trusted yet — " +
                "sophi hooks list to review, sophi hooks trust to run them."
        },
    )
    return LoadedHooks(files.filter(dirs::runs).flatMap { it.parsed.hooks }, notices.takeIf { it.isNotEmpty() }?.joinToString(" "))
}

private val POINT_LABEL = mapOf(
    HookPoint.BEFORE_TOOL to "before a tool", HookPoint.ON_CONFIRMATION to "when SoPhi asks to confirm",
    HookPoint.AFTER_TOOL to "after a tool (feedback reaches the next message)", HookPoint.BEFORE_TURN to "on each message",
    HookPoint.ON_SESSION_START to "when a session starts", HookPoint.AFTER_TURN to "after each reply (can't make SoPhi keep going)",
    HookPoint.ON_SESSION_END to "when a session ends", HookPoint.BEFORE_COMPACTION to "before compaction",
    HookPoint.AFTER_COMPACTION to "after compaction",
)

class HooksList(private val dirs: HookDirs, private val echo: (String) -> Unit) {
    fun run() {
        val files = dirs.load()
        if (files.isEmpty()) {
            echo("No Claude Code or Codex hooks found. Looked in: " +
                ForeignHooks.files(dirs.home, dirs.codexHome, dirs.cwd).joinToString { it.first.toString() })
            return
        }
        for (f in files) {
            val state = when {
                !f.project -> if (dirs.userHooks) "" else ", off: user hooks are off; $USER_HOOKS_HOW"
                f.trusted -> ", trusted"
                else -> ", not trusted: sophi hooks trust to run it"
            }
            echo("${f.path} — ${f.source.label}, ${if (f.project) "project" else "user"}$state")
            f.parsed.hooks.forEach { h ->
                echo("  ${h.event}${h.matcher?.let { " [$it]" } ?: ""} -> ${POINT_LABEL[h.point] ?: h.point.name}: ${h.command} (timeout ${h.timeoutSeconds}s)")
            }
            f.parsed.notes.forEach { echo("  note: $it") }
            f.parsed.skipped.forEach { echo("  skipped: $it") }
        }
    }
}

class HooksTrust(private val dirs: HookDirs, private val echo: (String) -> Unit) {
    fun run() {
        val waiting = dirs.load().filter { !it.active }
        if (waiting.isEmpty()) { echo("Nothing to trust: no untrusted project hook files here."); return }
        waiting.forEach {
            PermissionRules.trustContent(dirs.trustFile, it.path)
            echo("Trusted ${it.path} (${it.parsed.hooks.size} hook(s)). Editing the file makes it untrusted again.")
            it.parsed.hooks.forEach { h -> echo("  ${h.event}: ${h.command}") }
        }
    }
}

class HooksCommand : CliktCommand(name = "hooks", help = "Claude Code and Codex hooks SoPhi runs") {
    override fun run() = Unit
}

class HooksListCommand : CliktCommand(name = "list", help = "Show the hooks SoPhi loaded, and the ones it skipped and why") {
    override fun run() = HooksList(HookDirs.default(savedUserHooks())) { echo(it) }.run()
}

class HooksTrustCommand : CliktCommand(name = "trust", help = "Run this project's hook files (until they change)") {
    override fun run() = HooksTrust(HookDirs.default(savedUserHooks())) { echo(it) }.run()
}

/** The saved `other-agent-user-hooks` setting: subcommands don't read the settings file (see [readSettingsFrom]). */
private fun CliktCommand.savedUserHooks() = CliSettingsStore { echo(it, err = true) }.usable()["other-agent-user-hooks"] == "true"
