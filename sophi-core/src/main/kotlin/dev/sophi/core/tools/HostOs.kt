package dev.sophi.core.tools

import java.nio.file.Files
import java.nio.file.Path

/** The OS family a pure function branches on; tests pass each one in, production passes [current]. */
enum class Os {
    MAC, LINUX, WINDOWS;

    companion object {
        val current: Os = System.getProperty("os.name").orEmpty().lowercase().let {
            when {
                "win" in it -> WINDOWS
                "mac" in it || "darwin" in it -> MAC
                else -> LINUX
            }
        }
    }
}

/**
 * The first [name] in [path] (`PATH`'s value), or null. Windows splits on `;` and also tries `.exe`, `.cmd`
 * (npm's shims) and `.bat`; elsewhere `:`. [isProgram] is the file check (tests fake it).
 */
fun findOnPath(name: String, path: String? = System.getenv("PATH"), os: Os = Os.current,
               isProgram: (Path) -> Boolean = { Files.isRegularFile(it) && Files.isExecutable(it) }): Path? {
    val dirs = path?.split(if (os == Os.WINDOWS) ';' else ':')?.filter { it.isNotBlank() } ?: return null
    val names = if (os == Os.WINDOWS) listOf(".exe", ".cmd", ".bat", "").map { name + it } else listOf(name)
    return dirs.firstNotNullOfOrNull { d -> names.firstNotNullOfOrNull { n -> runCatching { Path.of(d).resolve(n) }.getOrNull()?.takeIf(isProgram) } }
}
