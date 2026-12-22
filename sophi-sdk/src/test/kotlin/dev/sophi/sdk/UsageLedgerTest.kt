package dev.sophi.sdk

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneOffset

private val UTC = ZoneOffset.UTC
private fun at(s: String) = LocalDateTime.parse(s).toInstant(UTC).toEpochMilli()
private fun rec(ts: String, model: String = "m", usd: Double? = null, source: String = "chat", input: Int = 100, ms: Long = 1000) =
    UsageRecord(at(ts), "s1", model, "p", input, 10, 5, usd, ms, source)

class UsageLedgerTest : FunSpec({
    test("append then read gives the records back; a bad line is skipped") {
        val ledger = UsageLedger(tempdir().toPath().resolve("deep/usage.jsonl"))
        ledger.append(rec("2026-12-19T10:00:00", usd = 0.01))
        Files.writeString(ledger.path, "not json\n", java.nio.file.StandardOpenOption.APPEND)
        ledger.append(rec("2026-12-20T10:00:00"))
        ledger.read() shouldBe listOf(rec("2026-12-19T10:00:00", usd = 0.01), rec("2026-12-20T10:00:00"))
    }

    test("read with sinceMs keeps only later records; a missing file reads as empty") {
        val ledger = UsageLedger(tempdir().toPath().resolve("usage.jsonl"))
        ledger.read() shouldBe emptyList()
        ledger.append(rec("2026-12-19T10:00:00"))
        ledger.append(rec("2026-12-20T10:00:00"))
        ledger.read(sinceMs = at("2026-12-20T00:00:00")).map { it.ts } shouldBe listOf(at("2026-12-20T10:00:00"))
    }

    test("a writer's lock (Windows locks are mandatory) is waited out; one that stays is a note, not a crash") {
        val path = tempdir().toPath().resolve("usage.jsonl")
        UsageLedger(path).append(rec("2026-12-19T10:00:00"))
        val locked = java.io.IOException("The process cannot access the file because another process has locked a portion of the file")
        var tries = 0
        UsageLedger(path, onWarning = {}, readLines = { if (++tries < 3) throw locked else Files.readAllLines(it) }).read() shouldBe listOf(rec("2026-12-19T10:00:00"))

        val notes = mutableListOf<String>()
        UsageLedger(path, onWarning = { notes += it }, readLines = { throw locked }).read() shouldBe emptyList()
        notes.single() shouldBe "usage ledger busy, skipped ($path): ${locked.message}"
    }

    test("totals by day, week and month sort by time") {
        val rs = listOf(rec("2026-12-21T09:00:00"), rec("2026-12-19T10:00:00"), rec("2026-12-19T23:00:00"))
        UsageLedger.totals(rs, UsageGroup.DAY, UTC).map { it.key to it.calls } shouldBe listOf("2026-12-19" to 2, "2026-12-21" to 1)
        UsageLedger.totals(rs, UsageGroup.WEEK, UTC).map { it.key to it.calls } shouldBe listOf("2026-W51" to 2, "2026-W52" to 1)
        UsageLedger.totals(rs, UsageGroup.MONTH, UTC).map { it.key to it.calls } shouldBe listOf("2026-12" to 3)
    }

    test("days follow the given zone") {
        UsageLedger.totals(listOf(rec("2026-12-19T23:00:00")), UsageGroup.DAY, ZoneOffset.ofHours(2)).single().key shouldBe "2026-12-20"
    }

    test("totals by model sum tokens and time; cost is null when nothing was priced and sums the priced calls otherwise") {
        val rs = listOf(rec("2026-12-19T10:00:00", "local"), rec("2026-12-19T11:00:00", "cloud", usd = 0.02),
            rec("2026-12-19T12:00:00", "cloud", usd = null), rec("2026-12-19T13:00:00", "cloud", usd = 0.03))
        val t = UsageLedger.totals(rs, UsageGroup.MODEL, UTC)
        t.map { it.key } shouldBe listOf("cloud", "local")
        t[0].usd!! shouldBe (0.05 plusOrMinus 1e-12)
        t[0].input shouldBe 300L
        t[0].ms shouldBe 3000L
        t[1].usd shouldBe null
        t[1].cached shouldBe 5L
    }

    test("totals by source, and the overall total") {
        val rs = listOf(rec("2026-12-19T10:00:00", source = "schedule", usd = 0.5), rec("2026-12-19T10:00:00"), rec("2026-12-19T10:00:00"))
        UsageLedger.totals(rs, UsageGroup.SOURCE, UTC).map { it.key to it.calls } shouldBe listOf("schedule" to 1, "chat" to 2)
        val total = UsageLedger.total(rs)
        total.key shouldBe "total"
        total.calls shouldBe 3
        total.usd shouldBe 0.5
    }
})
