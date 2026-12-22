package dev.sophi.cli

import dev.sophi.core.reports.ReportSource
import dev.sophi.core.reports.ReportStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId

class ReportsCommandTest : FunSpec({
    fun at(day: String, hour: Int) = LocalDate.parse(day).atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun store(): ReportStore = ReportStore(tempdir().toPath()).also {
        it.save("Zebra migration", "research", "Zebras migrate [1] [2].",
            listOf(ReportSource(1, "https://z.example/a", null), ReportSource(2, "https://z.example/b", null)), null, "m", nowMs = at("2026-12-16", 9))
        it.save("Heron census", "research", "Herons nest in reeds.", emptyList(), null, "m", verified = false, nowMs = at("2026-12-17", 9))
    }

    fun run(s: ReportStore, vararg words: String): List<String> = buildList { reportsAction(s, words.toList(), { add(it) }) }

    test("lists newest first: date, id, title, sources, unverified tag") {
        val s = store()
        val lines = run(s)
        lines.size shouldBe 2
        lines[0] shouldBe "2026-12-17  2026-12-17-heron-census  Heron census  (0 sources)  unverified"
        lines[1] shouldBe "2026-12-16  2026-12-16-zebra-migration  Zebra migration  (2 sources)"
    }

    test("a custom row formatter is used for every row") {
        val out = mutableListOf<String>()
        reportsAction(store(), emptyList(), { out += it }) { "<${it.title}>" }
        out shouldBe listOf("<Heron census>", "<Zebra migration>")
    }

    test("one source reads (1 source), others (n sources)") {
        val s = ReportStore(tempdir().toPath())
        val one = s.save("One", "research", "x [1].", listOf(ReportSource(1, "https://a.example", null)), null, "m")
        reportLine(one) shouldContain "(1 source)"
        reportLine(one) shouldNotContain "sources"
        reportLine(s.save("Two", "research", "x", listOf(ReportSource(1, "https://a.example", null), ReportSource(2, "https://b.example", null)), null, "m")) shouldContain "(2 sources)"
    }

    test("show without an id prints usage") {
        run(store(), "show") shouldBe listOf("Usage: sophi reports show <id>")
    }

    test("show prints the file; an unknown id says so") {
        val s = store()
        val text = run(s, "show", "2026-12-16-zebra-migration").joinToString("\n")
        text shouldContain "Zebras migrate"
        text shouldContain "## Sources"
        run(s, "show", "nope") shouldBe listOf("No report nope")
    }

    test("words search, every word must match") {
        val s = store()
        run(s, "zebra").single() shouldContain "Zebra migration"
        run(s, "zebra", "reeds") shouldBe listOf("No reports match: zebra reeds")
        run(s, "herons", "reeds").single() shouldContain "Heron census"
    }

    test("no reports at all says so") {
        run(ReportStore(tempdir().toPath())) shouldBe listOf("No reports yet.")
    }

    test("only the newest 20 are listed") {
        val s = ReportStore(tempdir().toPath())
        repeat(25) { s.save("Report $it", "research", "body", emptyList(), null, "m", nowMs = at("2026-12-01", 8) + it * 60_000L) }
        run(s).size shouldBe 20
    }

    test("reportsDirOf expands ~ and defaults") {
        reportsDirOf("~/r") shouldBe Path.of(System.getProperty("user.home"), "r")
        reportsDirOf("~") shouldBe Path.of(System.getProperty("user.home"))
        reportsDirOf("/x/y") shouldBe Path.of("/x/y")
        reportsDirOf(null) shouldBe dev.sophi.core.reports.defaultReportsDir()
        reportsDirOf(" ") shouldBe dev.sophi.core.reports.defaultReportsDir()
    }

    test("savedReportsDir reads the reports-dir setting") {
        val file = tempdir().toPath().resolve("settings.json")
        savedReportsDir(CliSettingsStore(file) {}) shouldBe dev.sophi.core.reports.defaultReportsDir()
        java.nio.file.Files.writeString(file, """{"reports-dir":"/somewhere/r"}""")
        savedReportsDir(CliSettingsStore(file) {}) shouldBe Path.of("/somewhere/r")
    }

    test("reportLine is plain: no escape codes") {
        reportLine(store().list().first()) shouldNotContain "\u001b"
        reportLine(store().list().first()) shouldEndWith "unverified"
    }
    test("a reports-dir that is /, home or above home gets a warning (read_file won't read it); a normal one none") {
        val home = tempdir().toPath().resolve("me").also { java.nio.file.Files.createDirectories(it) }
        for (bad in listOf(Path.of("/"), home, home.parent)) reportsDirWarning(bad, home)!! shouldContain "read_file"
        reportsDirWarning(home.resolve(".sophi/reports"), home) shouldBe null
    }
})
