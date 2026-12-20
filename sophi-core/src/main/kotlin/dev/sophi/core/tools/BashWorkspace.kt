package dev.sophi.core.tools

import java.nio.file.Path

/** Places outside the workspace a command may always name: scratch space and device files. */
private val ALWAYS_ALLOWED = listOf("/tmp", "/private/tmp", "/dev", "/var/folders", "/private/var/folders")
private val OPERATORS = setOf(";", "&&", "||", "|", "&")
private val REDIRECT_PREFIX = Regex("""^\d*(>>|>|<)&?""")

/**
 * The first path a shell [command] names outside [root] (as written), or null when it stays inside.
 * The program word of each `;`/`&&`/`||`/`|` segment is not a path it reaches (`/opt/homebrew/bin/node`
 * is fine). `~` and `$HOME` expand to [home]; `..` resolves against [root]; /tmp and /dev are allowed.
 *
 * On [os] Windows the shell may be PowerShell (or Git for Windows' sh), so `\` separates folders,
 * `C:\`, `\\server` and `\x` are absolute, and `$env:USERPROFILE` is [home] too; elsewhere `\` is sh's escape.
 *
 * A heuristic, not a sandbox: a command that builds a path at runtime (variables, `$(...)`, scripts)
 * is not seen. It closes the quiet case — a read-only `cat ~/.ssh/id_rsa` rated CAUTION — and lets the
 * security level ask.
 */
fun bashReachesOutside(command: String, root: Path, home: String = System.getProperty("user.home"),
                       os: HostOs = HostOs.current): String? {
    if (os == HostOs.WINDOWS) return windowsReachesOutside(command, root.toString(), home)
    val workspace = root.toAbsolutePath().normalize()
    var programNext = true
    for (raw in tokenize(command)) {
        if (raw in OPERATORS) { programNext = true; continue }
        if (programNext) { programNext = false; continue }
        val token = REDIRECT_PREFIX.replace(raw, "").substringAfter('=', missingDelimiterValue = "").ifEmpty {
            REDIRECT_PREFIX.replace(raw, "")
        }
        val expanded = when {
            token == "~" || token.startsWith("~/") -> home + token.removePrefix("~")
            token.startsWith("\$HOME") -> home + token.removePrefix("\$HOME")
            token.startsWith("\${HOME}") -> home + token.removePrefix("\${HOME}")
            else -> token
        }
        val looksLikePath = expanded.startsWith("/") || expanded.split('/').contains("..")
        if (!looksLikePath) continue
        val resolved = workspace.resolve(expanded).normalize()
        val allowed = resolved.startsWith(workspace) ||
            ALWAYS_ALLOWED.any { resolved == Path.of(it) || resolved.startsWith(Path.of(it)) }
        if (!allowed) return token
    }
    return null
}

private val WINDOWS_HOME = Regex("""^(~|\${'$'}HOME|\${'$'}\{HOME}|\${'$'}env:USERPROFILE|\${'$'}\{env:USERPROFILE})(?=[\\/]|${'$'})""", RegexOption.IGNORE_CASE)
private val DRIVE = Regex("""^[A-Za-z]:""")

/** [bashReachesOutside] with Windows paths, worked out as text: this may run on any OS (tests), where `C:\` isn't a path. */
private fun windowsReachesOutside(command: String, root: String, home: String): String? {
    val ws = normalizeWindowsPath(root.replace('\\', '/'))
    var programNext = true
    for (raw in tokenize(command)) {
        if (raw in OPERATORS) { programNext = true; continue }
        if (programNext) { programNext = false; continue }
        val token = REDIRECT_PREFIX.replace(raw, "").substringAfter('=', missingDelimiterValue = "").ifEmpty {
            REDIRECT_PREFIX.replace(raw, "")
        }
        val t = WINDOWS_HOME.replace(token) { home }.replace('\\', '/')
        // Git for Windows' sh maps these to its own scratch space and NUL
        if (ALWAYS_ALLOWED.any { t == it || t.startsWith("$it/") }) continue
        val full = when {
            DRIVE.containsMatchIn(t) && t.getOrNull(2) == '/' || t.startsWith("//") -> t
            t.startsWith("/") -> (DRIVE.find(ws)?.value ?: "") + t // the workspace's drive's root
            t.split('/').contains("..") -> "$ws/$t"
            else -> continue // not a path, or a plain relative one
        }
        val n = normalizeWindowsPath(full)
        if (!(n.equals(ws, ignoreCase = true) || n.startsWith("$ws/", ignoreCase = true))) return token
    }
    return null
}

/** `.` and `..` folded, `/` separators, no trailing `/`; a `..` above the root stays and so never matches the workspace. */
private fun normalizeWindowsPath(path: String): String {
    val out = ArrayDeque<String>()
    path.split('/').forEachIndexed { i, seg ->
        when {
            seg == "." || (seg.isEmpty() && i > 0) -> {}
            seg == ".." && out.size > 1 && out.last() != ".." -> out.removeLast()
            else -> out.addLast(seg)
        }
    }
    return out.joinToString("/")
}

/** Words of a shell command with quotes removed; `;`, `&&`, `||`, `|`, `&` become their own tokens. */
private fun tokenize(command: String): List<String> {
    val out = mutableListOf<String>()
    val cur = StringBuilder()
    var quote: Char? = null
    fun flush() { if (cur.isNotEmpty()) { out.add(cur.toString()); cur.clear() } }
    var i = 0
    while (i < command.length) {
        val c = command[i]
        when {
            quote != null -> if (c == quote) quote = null else cur.append(c)
            c == '\'' || c == '"' -> quote = c
            c.isWhitespace() -> flush()
            c == ';' || c == '|' || c == '&' -> {
                // "2>&1" is a redirect, not an operator
                if (c == '&' && cur.endsWith(">")) { cur.append(c); i++; continue }
                flush()
                val two = command.getOrNull(i + 1)
                if ((c == '&' || c == '|') && two == c) { out.add("$c$c"); i++ } else out.add(c.toString())
            }
            else -> cur.append(c)
        }
        i++
    }
    flush()
    return out
}
