package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.long
import dev.sophi.core.tools.oneLine
import dev.sophi.schedule.engine.shellQuote
import dev.sophi.sdk.SCHEDULER_LOG
import java.nio.file.Files
import java.nio.file.Path

/** Element text for the plist; a control character other than tab would make the file invalid XML. */
private fun xml(s: String): String {
    if (s.any { it.isISOControl() && it != '\t' }) throw UsageError("launchd can't carry a control character: ${oneLine(s)}")
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}

/** The scheduler's log file: where launchd and cron send run-due's stderr, and where `sophi doctor` reads it. */
internal fun schedulerLog(): Path = defaultScheduleDir().resolve(SCHEDULER_LOG)

/** The sophi executable the scheduler will run: `--sophi-bin`, else the launcher's `SOPHI_LAUNCHER`; always absolute (launchd and cron have no useful cwd or PATH). */
internal fun launcherPath(option: String?, env: (String) -> String? = System::getenv): String {
    val bin = (option ?: env("SOPHI_LAUNCHER"))?.takeIf { it.isNotBlank() }
    if (bin == null || !Path.of(bin).isAbsolute) throw UsageError("pass --sophi-bin /absolute/path (e.g. \"\$(command -v sophi)\")")
    return bin
}

// cron turns a % in the command into a newline even inside quotes, and a newline ends the line: refuse both rather than print a different line than the one meant.
private fun cronSafe(v: String): String =
    if ('%' in v || '\n' in v || '\r' in v) throw UsageError("cron can't carry a % or a newline: ${oneLine(v)}") else v

internal fun cronLine(sophiBin: String, workdir: Path, path: String, log: Path): String =
    "* * * * * cd ${shellQuote(cronSafe(workdir.toString()))} && PATH=${shellQuote(cronSafe(path))} ${shellQuote(cronSafe(sophiBin))} schedule run-due >> ${shellQuote(cronSafe(log.toString()))} 2>&1"

object LaunchdPlist {
    fun build(sophiBin: String, intervalSeconds: Long, workdir: Path, logDir: Path, path: String): String {
        val log = xml(logDir.resolve(Path.of(SCHEDULER_LOG).fileName).toString())
        return """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
            <key>Label</key>
            <string>dev.sophi.schedule</string>
            <key>ProgramArguments</key>
            <array>
                <string>${xml(sophiBin)}</string>
                <string>schedule</string>
                <string>run-due</string>
            </array>
            <key>WorkingDirectory</key>
            <string>${xml(workdir.toString())}</string>
            <key>EnvironmentVariables</key>
            <dict>
                <key>PATH</key>
                <string>${xml(path)}</string>
            </dict>
            <key>StandardOutPath</key>
            <string>$log</string>
            <key>StandardErrorPath</key>
            <string>$log</string>
            <key>StartInterval</key>
            <integer>$intervalSeconds</integer>
            <key>RunAtLoad</key>
            <true/>
        </dict>
        </plist>
        """.trimIndent()
    }
}

/** `--workdir`, held to the same rule as the schedule-workdir setting; unset falls back to the setting, then the default folder. */
internal fun installWorkdir(option: String?): Path =
    scheduleWorkdir(if (option != null) mapOf("schedule-workdir" to option) else savedSettings(), daemon = false, label = "--workdir")!!

internal fun savedSettings(): Map<String, String> = CliSettingsStore(DEFAULT_SETTINGS_FILE, onWarning = {}).saved()

class ScheduleInstallLaunchdCommand : CliktCommand(
    name = "install-launchd",
    help = "Write and load a launchd agent that runs 'sophi schedule run-due' on an interval (macOS only)"
) {
    private val sophiBin: String? by option("--sophi-bin", help = "Absolute path to the sophi executable (default: the launcher that started this)")
    private val intervalSeconds: Long by option("--interval-seconds").long().default(60)
    private val workdir: String? by option("--workdir", help = "Folder the scheduler runs in (default: schedule-workdir setting, else ~/.sophi/schedule/work)")

    override fun run() {
        val bin = launcherPath(sophiBin)
        val dir = installWorkdir(workdir)
        val plistPath = Path.of(System.getProperty("user.home"), "Library", "LaunchAgents", "dev.sophi.schedule.plist")
        val logDir = schedulerLog().parent
        Files.createDirectories(logDir)
        Files.createDirectories(plistPath.parent)
        Files.writeString(plistPath, LaunchdPlist.build(bin, intervalSeconds, dir, logDir, System.getenv("PATH") ?: ""))
        val exit = ProcessBuilder("launchctl", "load", "-w", plistPath.toString())
            .inheritIO().start().waitFor()
        if (exit == 0) echo("Installed and loaded ${oneLine(plistPath.toString())}")
        else echo("Wrote ${oneLine(plistPath.toString())} but 'launchctl load' exited with code $exit")
    }
}
