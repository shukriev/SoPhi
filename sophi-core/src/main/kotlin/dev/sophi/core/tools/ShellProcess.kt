package dev.sophi.core.tools

import java.io.File

/** The operating system a pure function decides for; [current] is this computer. */
enum class HostOs {
    MAC, LINUX, WINDOWS, OTHER;

    companion object {
        fun of(osName: String): HostOs = osName.lowercase().let {
            when {
                it.startsWith("mac") || it.startsWith("darwin") -> MAC
                it.startsWith("windows") -> WINDOWS
                it.startsWith("linux") -> LINUX
                else -> OTHER
            }
        }
        val current: HostOs by lazy { of(System.getProperty("os.name").orEmpty()) }
    }
}

/** `sh` is on PATH: always on macOS/Linux, on Windows only with Git for Windows' `usr/bin` (or similar) on PATH. */
val hasSh: Boolean by lazy {
    HostOs.current != HostOs.WINDOWS || System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .any { it.isNotBlank() && File(it, "sh.exe").canExecute() }
}

/** The program and arguments that run [command] in a shell: `sh -c`, or PowerShell on a Windows without `sh`. */
fun shellArgv(os: HostOs, command: String, hasSh: Boolean): List<String> =
    if (os == HostOs.WINDOWS && !hasSh) listOf("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", command)
    else listOf("sh", "-c", command)

/** This computer's shell is PowerShell rather than `sh`. */
val shellIsPowerShell: Boolean get() = shellArgv(HostOs.current, "", hasSh).first() == "powershell.exe"

/**
 * `sh -c [command]` ([shellArgv]: PowerShell on a Windows without `sh`) with dot-decimal numbers: under a comma-decimal locale awk prints 12,50 and the
 * printf builtin rejects 12.5, which breaks the arithmetic a model writes. Only LC_NUMERIC changes;
 * text encoding and language stay the user's. [inherited] edits the inherited environment first (tests).
 */
fun shellProcess(command: String, inherited: MutableMap<String, String>.() -> Unit = {}): ProcessBuilder =
    ProcessBuilder(shellArgv(HostOs.current, command, hasSh)).apply {
        val env = environment().apply(inherited)
        // LC_ALL overrides every LC_*, so fold it into LANG (it was masking the other LC_* anyway).
        env.remove("LC_ALL")?.takeIf { it.isNotEmpty() }?.let { all ->
            env.keys.removeAll { it.startsWith("LC_") }
            env["LANG"] = all
        }
        env["LC_NUMERIC"] = "C"
    }
