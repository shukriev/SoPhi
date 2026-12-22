package dev.sophi.core.reports

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldMatch
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class ReportStoreTest : FunSpec({
    val zone = ZoneOffset.ofHours(1)
    val now = 1_797_500_000_000L // a fixed instant; its local date in `zone` is the file-name date
    fun store() = ReportStore(tempdir().toPath(), zone)
    val src = listOf(ReportSource(1, "https://bucket4j.com/8.10.1/toc.html", "Bucket4j reference"), ReportSource(2, "~/code/acme/Gateway.kt"))

    test("save then get round-trips front matter and body") {
        val s = store()
        val r = s.save("Rate limiting: options", "research", "Bucket4j fits [1][2].", src, "3f9c1a2e", "qwen3-8b", nowMs = now)
        r.id shouldBe "${LocalDate.ofInstant(Instant.ofEpochMilli(now), zone)}-rate-limiting-options"
        s.get(r.id) shouldBe r
        s.get(r.id)!!.createdAtMs shouldBe now            // millis kept: the engine compares against a run's start
    }
    test("quotes and optional keys survive; unknown keys are ignored") {
        val s = store()
        val r = s.save("He said \"hi\"", "research", "b", listOf(ReportSource(1, "a\"b", "t\\x")), null, null, taskId = "task_8c1e", verified = false, nowMs = now)
        val text = Files.readString(r.path)
        text shouldContain "task: \"task_8c1e\""
        text shouldContain "verified: false"
        Files.writeString(r.path, text.replace("kind: research\n", "kind: research\nfuture: 1\n"))
        s.get(r.id) shouldBe r
    }
    test("get refuses ids that are paths, and returns null for a missing report") {
        val s = store()
        s.get("../x") shouldBe null
        s.get(".hidden") shouldBe null
        s.get(" ") shouldBe null
        s.get("nope") shouldBe null
    }
    test("a name collision gives -2, -3; nothing is overwritten") {
        val s = store()
        val ids = (1..3).map { s.save("Same", "research", "b", emptyList(), null, null, nowMs = now).id }
        ids.map { it.substringAfterLast("same") } shouldBe listOf("", "-2", "-3")
    }
    test("a title with no ascii letters gets the slug 'report'") {
        store().save("Ограничение запросов", "research", "b", emptyList(), null, null, nowMs = now).id shouldEndWith "-report"
    }
    test("the slug is lowercase [a-z0-9-], at most 60 chars") {
        val id = store().save("A".repeat(80) + " !! B", "research", "b", emptyList(), null, null, nowMs = now).id
        id shouldMatch Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}-[a-z0-9-]+")
        id.drop(11).length shouldBeLessThanOrEqualTo 60   // after "YYYY-MM-DD-"
    }
    test("broken front matter is skipped by list, not thrown") {
        val s = store()
        s.save("Good", "research", "b", emptyList(), null, null, nowMs = now)
        Files.writeString(s.dir.resolve("2026-01-01-bad.md"), "no front matter at all")
        s.list().map { it.title } shouldBe listOf("Good")
    }
    test("list is newest first") {
        val s = store()
        s.save("Old", "research", "b", emptyList(), null, null, nowMs = now)
        s.save("New", "research", "b", emptyList(), null, null, nowMs = now + 1000)
        s.list().map { it.title } shouldBe listOf("New", "Old")
    }
    test("search needs every word, any case, over title, body and source refs") {
        val s = store()
        s.save("Rate limiting", "research", "token bucket", src, null, null, nowMs = now)
        s.search("RATE bucket4j", 10).size shouldBe 1
        s.search("rate redis", 10) shouldBe emptyList()
    }
    test("the rendered ## Sources matches sources, and a model-written one is dropped") {
        val s = store()
        val r = s.save("T", "research", "Answer [1].\n\n## Sources\n1. made up", listOf(ReportSource(1, "https://a.io", "A")), null, null, nowMs = now)
        val text = Files.readString(r.path)
        Regex("## Sources").findAll(text).count() shouldBe 1
        text shouldContain "1. A — https://a.io"
        r.body shouldBe "Answer [1]."
    }
    test("memory and session refs render readably") {
        val r = store().save("T", "research", "x [1][2]", listOf(ReportSource(1, "memory:no Redis in dev"), ReportSource(2, "session:a71b02c4", "Earlier decision")), null, null, nowMs = now)
        Files.readString(r.path) shouldContain "1. From memory: no Redis in dev"
        Files.readString(r.path) shouldContain "2. Session a71b02c4: Earlier decision"
    }
    test("a session ref with no title renders without a colon") {
        val r = store().save("T", "research", "x", listOf(ReportSource(1, "session:a71b02c4")), null, null, nowMs = now)
        Files.readString(r.path) shouldContain "1. Session a71b02c4\n"
    }
    test("withoutSourcesSection: none, one, and two headings (cut at the first)") {
        withoutSourcesSection("  plain body \n") shouldBe "plain body"
        withoutSourcesSection("A [1].\n\n## Sources\n1. x") shouldBe "A [1]."
        withoutSourcesSection("A\n## Sources\n1. x\nB\n## Sources\n2. y") shouldBe "A"
    }
    test("withoutSourcesSection cuts at ##/### Sources or References, any case, optional colon; not at other headings") {
        for (h in listOf("## Sources:", "### Sources", "## References", "## sources", "### REFERENCES:"))
            withoutSourcesSection("A [1].\n\n$h\n1. x") shouldBe "A [1]."
        for (h in listOf("# Sources", "#### Sources", "## Sources of truth", "**Sources**"))
            withoutSourcesSection("A\n$h\nB") shouldBe "A\n$h\nB"
    }
    test("a secret in the title never reaches the file name") {
        val r = store().save("Key sk-abcdefghijklmnopqrstuvwxyz0123 rotated", "research", "b", emptyList(), null, null, nowMs = now)
        r.id.contains("abcdefghijklmnop") shouldBe false
        r.id shouldContain "rotated"
    }
    test("a token-shaped word no redaction pattern knows stays out of the file name; ordinary words and versions stay") {
        val r = store().save("Rotate zq81mxk2p4v9tr7w for ktor 3.1.2 in 2026", "research", "b", emptyList(), null, null, nowMs = now)
        r.id shouldEndWith "-rotate-for-ktor-3-1-2-in-2026"
    }
    test("list and search on a reports path that is a file are empty, not thrown") {
        val file = tempdir().toPath().resolve("afile")
        Files.writeString(file, "x")
        ReportStore(file, zone).list() shouldBe emptyList()
        ReportStore(file, zone).search("x", 5) shouldBe emptyList()
    }
    test("two titles with the slug 'report' collide to report-2") {
        val s = store()
        val ids = listOf("Один", "Два").map { s.save(it, "research", "b", emptyList(), null, null, nowMs = now).id }
        ids.map { it.drop(11) } shouldBe listOf("report", "report-2")
    }
    test("list on a missing dir is empty, and a blank query finds nothing") {
        val s = ReportStore(tempdir().toPath().resolve("absent"), zone)
        s.list() shouldBe emptyList()
        val t = store()
        t.save("T", "research", "b", emptyList(), null, null, nowMs = now)
        t.search("   ", 10) shouldBe emptyList()
    }
    test("equal timestamps list by id descending") {
        val s = store()
        s.save("A", "research", "b", emptyList(), null, null, nowMs = now)
        s.save("B", "research", "b", emptyList(), null, null, nowMs = now)
        s.list().map { it.title } shouldBe listOf("B", "A")
    }
    test("a kind that is not [a-z]+ is refused and leaves no file") {
        val s = store()
        shouldThrow<IllegalArgumentException> { s.save("T", "re search\nx", "b", emptyList(), null, null, nowMs = now) }
        s.dir.toFile().list()?.toList().orEmpty() shouldBe emptyList()
    }
    test("a save leaves only the report file, no temp file") {
        val s = store()
        s.save("T", "research", "b", emptyList(), null, null, nowMs = now)
        s.dir.toFile().list()!!.toList().map { it.substringAfterLast('.') } shouldBe listOf("md")
    }

    test("since returns only reports created at or after the cutoff, newest first") {
        val s = store()
        s.save("Old", "research", "b", emptyList(), null, null, nowMs = now - 5_000)
        val a = s.save("New a", "research", "b", emptyList(), null, null, nowMs = now)
        val b = s.save("New b", "research", "b", emptyList(), null, null, nowMs = now + 1_000)
        s.since(now).map { it.id } shouldBe listOf(b.id, a.id)
    }
    test("since skips a file whose mtime is older than the cutoff without reading it") {
        val s = store()
        val old = s.save("Old file", "research", "b", emptyList(), null, null, nowMs = now)
        val fresh = s.save("Fresh", "research", "b", emptyList(), null, null, nowMs = now)
        // created: says in-window, but the file was last written long before the cutoff
        Files.setLastModifiedTime(old.path, java.nio.file.attribute.FileTime.fromMillis(now - 86_400_000))
        Files.setLastModifiedTime(fresh.path, java.nio.file.attribute.FileTime.fromMillis(now))
        s.list().map { it.id }.toSet() shouldBe setOf(old.id, fresh.id)
        s.since(now).map { it.id } shouldBe listOf(fresh.id)
    }
    test("since survives a file it can't parse and a dir that isn't one") {
        val s = store()
        Files.writeString(s.dir.resolve("junk.md"), "not a report")
        val ok = s.save("Fine", "research", "b", emptyList(), null, null, nowMs = now)
        Files.setLastModifiedTime(ok.path, java.nio.file.attribute.FileTime.fromMillis(now))
        s.since(0).map { it.id } shouldBe listOf(ok.id)
        val file = tempdir().toPath().resolve("afile")
        Files.writeString(file, "x")
        ReportStore(file, zone).since(0) shouldBe emptyList()
    }
})
