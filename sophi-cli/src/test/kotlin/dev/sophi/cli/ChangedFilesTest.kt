package dev.sophi.cli

import dev.sophi.core.undo.FileKind
import dev.sophi.core.undo.FileStat
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe

class ChangedFilesTest : FunSpec({
    test("undoHint: /undo for one round, /revert <first id> for several; small numbers are words") {
        undoHint(listOf("e1"), 3) shouldBe "/undo reverts all three"
        undoHint(listOf("e1", "e2"), 12) shouldBe "/revert e1 reverts all 12"
        undoHint(listOf("e1"), 1) shouldBe "/undo reverts it"
        undoHint(listOf("e1", "e2"), null) shouldBe "/revert e1 reverts this turn"
    }

    test("changedFiles: a Changed line, one row per file, then the hint") {
        changedFiles(
            listOf(FileStat("api/LoginRateLimiter.kt", 40, 0, FileKind.NEW), FileStat("api/LoginController.kt", 3, 1, null)),
            "/undo reverts all two", 112
        ).lines() shouldBe listOf("Changed", "  api/LoginRateLimiter.kt  +40 new", "  api/LoginController.kt   +3 -1", "  /undo reverts all two")
    }

    test("changedFiles: a long path is cut on its left; no line is wider than the width, nothing throws at 1..40") {
        val stats = listOf(FileStat("api/src/main/kotlin/acme/auth/LoginRateLimiter.kt", 40, 2, FileKind.NEW), FileStat("a.kt", 0, 5, FileKind.DELETED))
        for (w in 1..40) changedFiles(stats, "/revert e1 reverts all 12", w).lines().forEach { plainWidth(it) shouldBeLessThanOrEqual w }
        changedFiles(stats, "/undo reverts all two", 30).lines()[1].startsWith("  …") shouldBe true
    }

    test("changedFiles caps the rows at 10 and counts the rest; columns follow the shown rows, the hint keeps the total") {
        val stats = (1..25).map { FileStat("f$it.kt", 1, 0, null) } + FileStat("x".repeat(60), 1, 0, null)
        val lines = changedFiles(stats, "/revert e1 reverts all 26", 112).lines()
        lines.size shouldBe 1 + 10 + 1 + 1
        lines[11] shouldBe "  … 16 more"
        lines[1] shouldBe "  f1.kt   +1"
        lines.last() shouldBe "  /revert e1 reverts all 26"
    }

    test("changedFiles strips control sequences and newlines from paths, one row per file") {
        val out = changedFiles(listOf(FileStat("a\u001b]0;x\u0007b\nc.kt", 1, 0, null), FileStat("d.kt", 1, 0, null)), "/undo reverts all two", 112)
        out.contains('\u001b') shouldBe false
        out.lines().size shouldBe 4
    }

    test("a change with no counts and no kind reads changed") {
        changedFiles(listOf(FileStat("run.sh", 0, 0, null)), "/undo reverts it", 112).lines()[1] shouldBe "  run.sh  changed"
    }

    test("when the whole hint doesn't fit but the command does, the tail goes and the command stays whole and painted") {
        withDslPalette {
            val last = changedFiles(listOf(FileStat("a.kt", 1, 0, null)), "/revert e1 reverts all 12", 15).lines().last()
            last shouldBe paint(Role.F, "  ") + paint(Role.CODE, "/revert e1")
            plainWidth(last) shouldBeLessThanOrEqual 15
        }
    }

    test("26 files at widths 1..40: the cap and the more row stay within the width") {
        val stats = (1..26).map { FileStat("api/src/main/kotlin/acme/auth/File$it.kt", it, 0, null) }
        for (w in 1..40) changedFiles(stats, "/revert e1 reverts all 26", w).lines().forEach { plainWidth(it) shouldBeLessThanOrEqual w }
    }

    test("no files gives an empty string") {
        changedFiles(emptyList(), "/undo reverts it", 112) shouldBe ""
    }
})
