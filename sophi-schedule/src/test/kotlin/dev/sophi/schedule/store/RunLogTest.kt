package dev.sophi.schedule.store

import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe

class RunLogTest : FunSpec({
    fun log() = RunLog(tempdir().toPath().resolve("runs.jsonl"))
    fun record(taskId: String, started: Long) = RunRecord(taskId, started, started + 1, RunOutcome.Succeeded, "ok")

    test("append then readAll round-trips records in order") {
        val l = log()
        l.append(record("t1", 1L))
        l.append(record("t1", 2L))
        l.readAll() shouldBe listOf(record("t1", 1L), record("t1", 2L))
    }

    test("a record written before pendingPlanId existed still loads, with it null") {
        val file = tempdir().toPath().resolve("runs.jsonl")
        java.nio.file.Files.writeString(file, """{"taskId":"t1","startedAtMs":1,"finishedAtMs":2,""" +
            """"outcome":{"type":"dev.sophi.schedule.model.RunOutcome.Succeeded"},"summary":"ok","replans":null,""" +
            """"decompositions":null,"sessionId":"s1","planId":null}""" + "\n")
        RunLog(file).readAll().single().pendingPlanId shouldBe null
    }

    test("readAll on a missing file returns empty") {
        log().readAll() shouldBe emptyList()
    }

    test("forTask filters by taskId") {
        val l = log()
        l.append(record("t1", 1L))
        l.append(record("t2", 2L))
        l.forTask("t2") shouldBe listOf(record("t2", 2L))
    }

    test("tail returns the last n records") {
        val l = log()
        l.append(record("t1", 1L))
        l.append(record("t1", 2L))
        l.append(record("t1", 3L))
        l.tail(2) shouldBe listOf(record("t1", 2L), record("t1", 3L))
    }

    test("a log over its cap is cut to the last half at a line start, so it is not rewritten on every append") {
        val file = tempdir().toPath().resolve("runs.jsonl")
        val l = RunLog(file, maxBytes = 4_000)
        (1L..100L).forEach { l.append(record("t1", it)) }
        val size = java.nio.file.Files.size(file)
        (size <= 4_000) shouldBe true
        l.readAll().last() shouldBe record("t1", 100L)
        java.nio.file.Files.readString(file).startsWith("{") shouldBe true
        // Just under the cap after a trim: the next append doesn't trim again.
        val before = l.readAll().size
        l.append(record("t1", 101L))
        l.readAll().size shouldBe before + 1
    }

    test("trimToTail keeps the last half once over the cap, and leaves small or missing files alone") {
        val log = tempdir().toPath().resolve("scheduler.log")
        java.nio.file.Files.writeString(log, (1..40_000).joinToString("") { "line $it ${"x".repeat(30)}\n" })
        trimToTail(log, 1_000_000)
        val kept = java.nio.file.Files.readString(log)
        (java.nio.file.Files.size(log) <= 500_000) shouldBe true
        (java.nio.file.Files.size(log) > 499_000) shouldBe true
        kept.startsWith("line ") shouldBe true
        kept.endsWith("line 40000 ${"x".repeat(30)}\n") shouldBe true
        val small = tempdir().toPath().resolve("small.log").also { java.nio.file.Files.writeString(it, "a\n") }
        trimToTail(small, 1_000_000); java.nio.file.Files.readString(small) shouldBe "a\n"
        trimToTail(tempdir().toPath().resolve("missing.log"), 1_000_000)
    }

    test("the run log's trim swaps in a new file, so a reader that opened it first still reads it whole") {
        val l = RunLog(tempdir().toPath().resolve("runs.jsonl"), maxBytes = 2_000)
        repeat(15) { l.append(record("t1", it.toLong())) }
        val before = java.nio.file.Files.readAllBytes(l.path)
        java.nio.file.Files.newInputStream(l.path).use { reader ->
            repeat(15) { l.append(record("t1", 100L + it)) }
            val seen = reader.readAllBytes()
            seen.copyOfRange(0, before.size) shouldBe before
            String(seen).lines().filter { it.isNotBlank() }.all { it.startsWith("{") && it.endsWith("}") } shouldBe true
        }
        (java.nio.file.Files.size(l.path) <= 2_000) shouldBe true
        java.nio.file.Files.list(l.path.parent).use { it.count() } shouldBe 1L
    }
})
