package dev.sophi.artifacts.export

import java.nio.file.Files
import java.nio.file.Path

/**
 * Where exports go by default: `%USERPROFILE%\Downloads` on Windows; `XDG_DOWNLOAD_DIR` or `~/Downloads` on Linux;
 * `~/Downloads` on macOS. [osName] is `os.name`.
 */
fun downloadsDir(
    osName: String = System.getProperty("os.name").orEmpty(),
    home: String = System.getProperty("user.home"),
    env: (String) -> String? = System::getenv,
): Path = when {
    osName.startsWith("Windows", ignoreCase = true) -> Path.of(env("USERPROFILE")?.takeIf { it.isNotBlank() } ?: home, "Downloads")
    osName.startsWith("Linux", ignoreCase = true) && !env("XDG_DOWNLOAD_DIR").isNullOrBlank() -> Path.of(env("XDG_DOWNLOAD_DIR")!!)
    else -> Path.of(home, "Downloads")
}

private val NOT_IN_NAMES = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+")

/** [title] as a file name every OS takes (no separators or reserved characters, no trailing dots); [fallback] if empty. */
fun fileBase(title: String, fallback: String): String =
    title.replace(NOT_IN_NAMES, " ").replace(Regex(" {2,}"), " ").trim(' ', '.').take(100).trim(' ', '.').ifEmpty { fallback }

/** `<dir>/<base>.<ext>`, or `<base> (2).<ext>`, `(3)`, … when that name is taken. */
fun freeFile(dir: Path, base: String, ext: String): Path =
    generateSequence(1) { it + 1 }
        .map { dir.resolve(if (it == 1) "$base.$ext" else "$base ($it).$ext") }
        .first { !Files.exists(it) }
