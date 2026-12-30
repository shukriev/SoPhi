package dev.sophi.cli

import java.nio.file.Path

private const val NATIVE_ACCESS = "--enable-native-access=ALL-UNNAMED"

/**
 * How to start this SoPhi again in session [sessionId]: the installed [launcher] (SOPHI_LAUNCHER), else the jpackage
 * [appPath], else [java] with this JVM's own [jvmArgs] (`-Duser.home`, `-X…`) and [jar]; null when none is known.
 * Launchers set their own JVM flags, so [jvmArgs] go only to the java fallback. [args] keep their options, minus any
 * session choice, the `resume <id>` subcommand and a first message; [valueOptions] (the root command's options that
 * take a value) keep a value from being mistaken for a first message.
 */
fun relaunchCommand(
    launcher: String?, appPath: String?, java: String?, jar: Path?, jvmArgs: List<String>, args: List<String>, sessionId: String,
    valueOptions: Set<String>,
): List<String>? {
    val program = launcher?.let(::listOf) ?: appPath?.let(::listOf)
        ?: if (java != null && jar != null) listOf(java) + (jvmArgs - NATIVE_ACCESS) + listOf(NATIVE_ACCESS, "-jar", jar.toString()) else return null
    val kept = mutableListOf<String>()
    var i = 0
    while (i < args.size) {
        val a = args[i++]
        when {
            a == "--session" || a == "-s" -> i++
            a.startsWith("--session=") -> {}
            a.startsWith("-") -> { kept += a; if (a in valueOptions && i < args.size) kept += args[i++] }
            else -> {} // the resume subcommand, its id, or a first message (already sent)
        }
    }
    return program + kept + listOf("--session", sessionId)
}

/**
 * A PowerShell one-off that waits for SoPhi ([pid]) to exit, installs [msi], then opens [launcher] on [sessionId] in a
 * new console window (also when the install failed or was cancelled, so the chat goes on in the old version).
 * No `"` in the line: Java does not escape one inside an argument on Windows, so [char]34 quotes the msi path.
 * No `-WindowStyle Hidden`: the helper shares the person's console, and hiding it would hide their terminal.
 */
fun windowsInstallHelper(pid: Long, msi: Path, launcher: String, sessionId: String): List<String> {
    fun q(s: String) = "'" + s.replace("'", "''") + "'"
    val script = "Wait-Process -Id $pid -ErrorAction SilentlyContinue; " +
        "Start-Process msiexec -ArgumentList '/i',([char]34+${q(msi.toString())}+[char]34),'/passive' -Wait; " +
        "Start-Process ${q(launcher)} -ArgumentList '--session',${q(sessionId)}"
    return listOf("powershell", "-NoProfile", "-Command", script)
}

/** The question `/restart` asks when background work would stop; [running] are its `/jobs` and `/subagents` rows. */
fun restartQuestion(running: List<String>): String =
    needsYou("Restart anyway? They stop", running.map { paint(Role.M, it) }, listOf(Option('A', "Restart"), Option('B', "Stay")),
        "Press A or B · Enter or Esc stays")
