package dev.sophi.flows

import java.io.IOException
import java.util.concurrent.TimeUnit

/** The user's own GitHub CLI: SoPhi reaches GitHub only through it and its login, never a key of ours. */
enum class GhStatus { READY, MISSING, LOGGED_OUT }

/** What to do when gh isn't ready, for this OS ([osName] as in `os.name`); null when it is. */
fun ghAdvice(osName: String, status: GhStatus): String? {
    val os = osName.lowercase()
    val install = when {
        os.startsWith("mac") -> "brew install gh (or get it from https://cli.github.com)"
        os.startsWith("windows") -> "winget install --id GitHub.cli (or get it from https://cli.github.com)"
        else -> "the package from https://cli.github.com (for example: sudo apt install gh)"
    }
    return when (status) {
        GhStatus.READY -> null
        GhStatus.MISSING -> "GitHub's gh command isn't on this computer. Install it with $install, then run: gh auth login"
        GhStatus.LOGGED_OUT -> "gh isn't logged in to GitHub. Run: gh auth login"
    }
}

/** [exec] gives `gh auth status`'s exit code, or null when gh can't be started. */
fun ghStatus(exec: () -> Int? = ::ghAuthExit): GhStatus = when (exec()) {
    null -> GhStatus.MISSING
    0 -> GhStatus.READY
    else -> GhStatus.LOGGED_OUT
}

private fun ghAuthExit(): Int? = try {
    val p = ProcessBuilder("gh", "auth", "status").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    p.outputStream.close()
    if (p.waitFor(15, TimeUnit.SECONDS)) p.exitValue() else { p.destroyForcibly(); 1 }
} catch (_: IOException) { null }
