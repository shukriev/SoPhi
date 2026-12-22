package dev.sophi.cli

import com.github.ajalt.clikt.core.UsageError
import dev.sophi.sdk.UsageGroup
import dev.sophi.sdk.UsageLedger
import dev.sophi.sdk.UsageRecord
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.ZoneOffset

private val UTC = ZoneOffset.UTC
private fun at(s: String) = LocalDateTime.parse(s).toInstant(UTC).toEpochMilli()

private val RECORDS = listOf(
    UsageRecord(at("2026-12-19T10:00:00"), "s1", "claude-sonnet", "claude", 1000, 200, 800, 0.0100, 3000, "chat"),
    UsageRecord(at("2026-12-19T11:00:00"), "s1", "claude-sonnet", "claude", 500, 100, 0, 0.0023, 1200, "schedule"),
    UsageRecord(at("2026-12-20T09:00:00"), null, "qwen3-8b", "local", 900, 50, 0, null, 1000, "chat"),
)

class UsageCommandTest : FunSpec({
    test("text table by day, with a total row; unpriced rows show -") {
        usageReport(RECORDS, UsageGroup.DAY, null, Path.of("usage.jsonl"), UTC) shouldBe """
            DAY         CALLS   INPUT  OUTPUT  CACHED     COST     TIME
            2026-12-19      2    1.5k     300     800  ${'$'}0.0123     4.2s
            2026-12-20      1     900      50       0        -     1.0s
            TOTAL           3    2.4k     350     800  ${'$'}0.0123     5.2s
        """.trimIndent()
    }

    test("by model pads the key column to the widest model") {
        usageReport(RECORDS, UsageGroup.MODEL, null, Path.of("usage.jsonl"), UTC).lines().first() shouldBe
            "MODEL          CALLS   INPUT  OUTPUT  CACHED     COST     TIME"
    }

    test("nothing recorded says so, with the date and the file") {
        usageReport(emptyList(), UsageGroup.DAY, "2026-12-01", Path.of("usage.jsonl"), UTC) shouldBe
            "No model calls recorded since 2026-12-01 (usage.jsonl)."
        usageReport(emptyList(), UsageGroup.DAY, null, Path.of("usage.jsonl"), UTC) shouldBe
            "No model calls recorded since the start (usage.jsonl)."
    }

    test("json has by, since, rows and total") {
        usageJson(RECORDS.take(1), UsageGroup.SOURCE, "2026-12-01", UTC) shouldBe
            """{"by":"source","since":"2026-12-01","rows":[{"key":"chat","calls":1,"input":1000,"output":200,"cached":800,"usd":0.01,"ms":3000}],""" +
            """"total":{"key":"total","calls":1,"input":1000,"output":200,"cached":800,"usd":0.01,"ms":3000}}"""
        usageJson(RECORDS.drop(2), UsageGroup.DAY, null, UTC) shouldBe
            """{"by":"day","since":null,"rows":[{"key":"2026-12-20","calls":1,"input":900,"output":50,"cached":0,"usd":null,"ms":1000}],""" +
            """"total":{"key":"total","calls":1,"input":900,"output":50,"cached":0,"usd":null,"ms":1000}}"""
    }

    test("counts and durations") {
        count(999) shouldBe "999"
        count(12_345) shouldBe "12.3k"
        count(2_500_000) shouldBe "2.5M"
        duration(4_249) shouldBe "4.2s"
        duration(185_000) shouldBe "3m 5s"
        duration(7_380_000) shouldBe "2h 3m"
    }

    test("rounding never prints a unit's limit: 59.95s is 1m 0s, 999,950 is 1.0M") {
        duration(59_949) shouldBe "59.9s"
        duration(59_950) shouldBe "1m 0s"
        duration(59_999) shouldBe "1m 0s"
        duration(3_599_999) shouldBe "1h 0m"
        count(999_949) shouldBe "999.9k"
        count(999_950) shouldBe "1.0M"
        count(999_999) shouldBe "1.0M"
    }

    test("since is the start of that day in the zone; anything else is a usage error") {
        sinceMs("2026-12-20", UTC) shouldBe at("2026-12-20T00:00:00")
        sinceMs("2026-12-20", ZoneOffset.ofHours(2)) shouldBe at("2026-12-19T22:00:00")
        shouldThrow<UsageError> { sinceMs("yesterday", UTC) }.message shouldBe "--since must be a date like 2026-12-01"
    }

    test("the command reads the ledger it is given") {
        val path = kotlin.io.path.createTempDirectory("usage").resolve("usage.jsonl")
        UsageLedger(path).append(RECORDS[2])
        val out = StringBuilder()
        UsageCommand(ledger = UsageLedger(path), zone = UTC, out = { out.append(it) }).parse(listOf("--by", "source", "--since", "2026-12-20"))
        out.toString().lines().first() shouldBe "SOURCE      CALLS   INPUT  OUTPUT  CACHED     COST     TIME"
    }
})
