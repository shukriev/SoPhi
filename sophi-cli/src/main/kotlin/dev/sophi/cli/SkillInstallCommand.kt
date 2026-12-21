package dev.sophi.cli

import dev.sophi.skills.SkillInstaller
import java.nio.file.Path

class SkillInstall(
    private val installer: SkillInstaller,
    private val targetDir: Path,
    private val source: String,
    private val only: String?,
    private val update: Boolean = false,
    /** Asked once per skill the install scan flags, after its findings are shown. */
    private val confirm: (prompt: String) -> Boolean = { false },
    private val echo: (String) -> Unit
) {
    fun run() {
        val onlySet = only?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet() ?: emptySet()
        val result = installer.install(source, targetDir, onlySet, update, confirm = { id, findings ->
            echo("Scan findings for $id:")
            findings.forEach { echo("  ${it.file}: ${it.reason}") }
            confirm("Install $id anyway? [y/N] ")
        })
        if (result.installed.isEmpty() && result.skipped.isEmpty() && result.notFound.isEmpty() && result.findings.isEmpty()) {
            echo("No skills found under $source.")
        } else {
            (result.findings.keys - result.installed.toSet()).forEach { echo("Not installed: $it") }
            result.installed.forEach { echo("Installed: $it") }
            result.skipped.forEach { echo("Already installed: $it (skipped)") }
            result.notFound.forEach { echo("Not found: $it") }
        }
    }
}
