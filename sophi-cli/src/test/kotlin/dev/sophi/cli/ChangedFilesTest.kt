package dev.sophi.cli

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
            listOf(FileStat("api/LoginRateLimiter.kt", 40, 0, "new"), FileStat("api/LoginController.kt", 3, 1, null)),
            "/undo reverts all two", 112
        ).lines() shouldBe listOf("Changed", "  api/LoginRateLimiter.kt  +40 new", "  api/LoginController.kt   +3 -1", "  /undo reverts all two")
    }

    test("changedFiles: a long path is cut on its left; no line is wider than the width, nothing throws at 1..40") {
        val stats = listOf(FileStat("api/src/main/kotlin/acme/auth/LoginRateLimiter.kt", 40, 2, "new"), FileStat("a.kt", 0, 5, "deleted"))
        for (w in 1..40) changedFiles(stats, "/revert e1 reverts all 12", w).lines().forEach { plainWidth(it) shouldBeLessThanOrEqual w }
        changedFiles(stats, "/undo reverts all two", 30).lines()[1].startsWith("  …") shouldBe true
    }
})
