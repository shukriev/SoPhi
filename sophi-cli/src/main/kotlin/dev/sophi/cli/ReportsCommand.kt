package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import dev.sophi.core.reports.Report
import dev.sophi.core.reports.ReportStore
import dev.sophi.core.reports.defaultReportsDir
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId

private const val LIST_LIMIT = 20

/** The `reports-dir` setting as a path: null or blank is the default, a leading `~` or `~/` is the home folder. */
internal fun reportsDirOf(value: String?): Path {
    val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultReportsDir()
    return if (v == "~" || v.startsWith("~/")) Path.of(System.getProperty("user.home")).resolve(v.removePrefix("~").removePrefix("/")) else Path.of(v)
}

/** The warning for a `reports-dir` that read_file ignores as a read root (`/`, [home] or above it), else null. */
internal fun reportsDirWarning(dir: Path, home: Path = Path.of(System.getProperty("user.home"))): String? =
    if (!home.toAbsolutePath().normalize().startsWith(dir.toAbsolutePath().normalize())) null
    else "reports-dir $dir is / or your home folder (or above it): reports still save there, but read_file won't read them; pick a folder of its own"

/** The saved `reports-dir`, for scheduled runs (they take no start flags). */
internal fun savedReportsDir(store: CliSettingsStore = CliSettingsStore {}): Path = reportsDirOf(store.saved()["reports-dir"])

/** The pieces of a report row with the role each is painted in; [reportLine] joins their text, [paintReportLine] paints them. */
internal fun reportParts(r: Report): List<Pair<Role, String>> = buildList {
    add(Role.F to Instant.ofEpochMilli(r.createdAtMs).atZone(ZoneId.systemDefault()).toLocalDate().toString())
    add(Role.T to "  "); add(Role.CODE to r.id); add(Role.T to "  "); add(Role.T to r.title); add(Role.T to "  ")
    add(Role.M to "(${r.sources.size} source${if (r.sources.size == 1) "" else "s"})")
    if (!r.verified) { add(Role.T to "  "); add(Role.WARN to "unverified") }
}

/** `2026-12-17  <id>  <title>  (2 sources)`, plus `  unverified` when its citations didn't check out. */
internal fun reportLine(r: Report): String = reportParts(r).joinToString("") { it.second }

/** [reportLine], painted: date `F`, id `CODE`, title `T`, `(n sources)` `M`, `unverified` `WARN`. */
internal fun paintReportLine(r: Report): String = reportParts(r).joinToString("") { (role, text) -> paint(role, text) }

/** `[]` lists the newest 20, `["show", id]` prints that report's file, any other words search (top 20, every word must match). */
internal fun reportsAction(store: ReportStore, words: List<String>, output: (String) -> Unit, line: (Report) -> String = ::reportLine) {
    if (words.firstOrNull() == "show") {
        val id = words.getOrNull(1) ?: return output("Usage: sophi reports show <id>")
        output(store.get(id)?.let { java.nio.file.Files.readString(it.path).trimEnd() } ?: "No report $id")
        return
    }
    val found = if (words.isEmpty()) store.list().take(LIST_LIMIT) else store.search(words.joinToString(" "), LIST_LIMIT)
    if (found.isEmpty()) output(if (words.isEmpty()) "No reports yet." else "No reports match: ${words.joinToString(" ")}")
    else found.forEach { output(line(it)) }
}

class ReportsCommand : CliktCommand(name = "reports", help = "List saved reports; `show <id>` prints one, other words search them") {
    private val words: List<String> by argument(name = "words", help = "show <id>, or words every report must contain").multiple()
    override fun run() {
        val settings = CliSettingsStore { System.err.println(it) }.usable()
        reportsAction(ReportStore(reportsDirOf(settings["reports-dir"])), words, { echo(it) })
    }
}
