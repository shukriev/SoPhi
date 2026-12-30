package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith

class ConsoleTest : FunSpec({
    test("toolRow: name column, arg, right-aligned time, then the result line") {
        val row = toolRow("bash", """{"command":"mvn test"}""", "BUILD SUCCESS\nmore", false, 41_000, width = 60)
        row.lines()[0] shouldStartWith "✓ bash       mvn test"
        row.lines()[0] shouldEndWith "41s"; row.lines()[0].length shouldBe 60
        row.lines()[1] shouldBe "    → BUILD SUCCESS"
    }
    test("toolRow: an error uses ✗, a blank result has no result line, note replaces the time") {
        toolRow("x", "{}", "", true, 10, width = 40).lines() shouldHaveSize 1
        toolRow("x", "{}", "boom", true, 10, width = 40) shouldStartWith "✗ x"
        toolRow("move_file", "{}", "ok", false, 5, note = "undoable with /undo", width = 80).lines()[0] shouldEndWith "undoable with /undo"
    }
    test("toolRow never exceeds its width and never throws on a narrow terminal") {
        listOf(1, 8, 20, 40).forEach { w ->
            toolRow("okta__find_user", """{"query":"${"x".repeat(200)}"}""", "y".repeat(300), false, 125_000, width = w)
                .lines().forEach { plainWidth(it) shouldBeLessThanOrEqualTo w }
        }
    }
    test("the result line drops ANSI codes, CR and tabs, and skips blank leading lines") {
        toolRow("bash", "{}", "\n  \n\u001b[31mred\u001b[0m\tdone\r\nnext", false, 0, width = 80).lines()[1] shouldBe "    → red done"
    }
    test("argSummary picks command, path, file_path, pattern, url, query, else the first primitive") {
        argSummary("""{"path":"a.kt","command":"ls"}""") shouldBe "ls"
        argSummary("""{"limit":3,"x":{"y":1}}""") shouldBe "3"
    }
    test("argSummary is one line and never throws on odd input") {
        listOf("", "not json", "[1,2]", "{}", """{"command":"a\nb"}""").forEach { argSummary(it).contains('\n') shouldBe false }
        argSummary("""{"command":"a\nb"}""") shouldBe "a b"
    }
    test("argSummary sanitises tabs, runs of spaces and ANSI, and the row stays within width") {
        val args = """{"command":"a\n\tb   c\u001b[31m"}"""
        argSummary(args) shouldBe "a b c"
        toolRow("bash", args, "x".repeat(300), false, 1000, width = 40).lines().forEach { plainWidth(it) shouldBeLessThanOrEqualTo 40 }
    }
    test("argSummary skips JSON null and empty values") {
        argSummary("""{"path":null}""") shouldBe ""
        argSummary("""{"command":"","path":"a.kt"}""") shouldBe "a.kt"
    }
    test("formatDuration rounds up to 10s and never goes negative") {
        formatDuration(9_960) shouldBe "10s"; formatDuration(-100) shouldBe "0.0s"
        formatDuration(59_600) shouldBe "1m 0s"; formatDuration(59_400) shouldBe "59s"
    }
    test("DSL: roles for diff, todo and thought lines; width 0 and a long error result stay bounded") {
        withDslPalette {
            dslLines(diffLines("+++ a\n+x\n--- b\n-y\n@@ h\n c").joinToString("\n")) shouldBe listOf("t:+++ a", "add:+x", "t:--- b", "rm:-y", "hunk:@@ h", "f: c")
            dslLines(todoLines(listOf(dev.sophi.core.tools.TodoItem("a", "done")))) shouldBe listOf("ok:✓|t: a")
            dslLines(thoughtLine(1.0, false)) shouldBe listOf("f:◇ Thought for 1.0s")
            toolRow("bash", "{}", "e".repeat(300), true, 5, width = 0).lines().forEach { plainWidth(it) shouldBeLessThanOrEqualTo 0 }
            dslLines(toolRow("bash", "{}", "boom", true, 5, width = 30)).last() shouldBe "t:    |del:→ boom"
        }
    }
    test("formatDuration") { formatDuration(400) shouldBe "0.4s"; formatDuration(12_300) shouldBe "12s"; formatDuration(252_000) shouldBe "4m 12s" }
    test("rule is capped at 112: dashes at NONE, ─ in the DSL") {
        rule(200) shouldBe "-".repeat(112)
        withDslPalette { dslLines(rule(200)) shouldBe listOf("rule:" + "─".repeat(112)) }
    }
    test("diffLines keeps the text of every line and colours only diff lines") {
        diffLines("@@ a @@\n+x\n-y\n ctx\nplain") shouldBe listOf("@@ a @@", "+x", "-y", " ctx", "plain")
    }
    test("thoughtLine adds the Ctrl+O hint only when asked") {
        thoughtLine(3.24, hint = true) shouldBe "◇ Thought for 3.2s · Ctrl+O to read it"
        thoughtLine(3.24, hint = false) shouldBe "◇ Thought for 3.2s"
    }
    test("todoLines marks done, in progress and pending; empty list says cleared") {
        todoLines(listOf(dev.sophi.core.tools.TodoItem("a", "done"), dev.sophi.core.tools.TodoItem("b", "in_progress"), dev.sophi.core.tools.TodoItem("c", "pending"))) shouldBe "✓ a\n◉ b\n○ c"
        todoLines(emptyList()) shouldBe "(todo list cleared)"
    }
    test("DSL: plainWidth ignores markers, toolRow paints roles") {
        withDslPalette {
            plainWidth(paint(Role.OK, "✓") + " x") shouldBe 3
            plainWidth(toolRow("bash", "{}", "r", false, 1000, width = 50).lines()[0]) shouldBe 50
        }
    }

    test("header: title, session, counts, hint, rule; empty counts drop their line") {
        val h = header("1.2.1", "local · qwen3-30b-a3b on LM Studio", "New session · ~/code/acme-api", listOf("Memory · 412 facts", "Skills · 23"), 112)
        h.lines() shouldBe listOf(
            "SoPhi 1.2.1   local · qwen3-30b-a3b on LM Studio", "New session · ~/code/acme-api", "Memory · 412 facts   Skills · 23",
            "/help for commands · Esc stops a turn · Ctrl+T token view", rule(112),
        )
        header("1", "m", "s", emptyList(), 50).lines() shouldHaveSize 4
    }

    test("consoleWidth: non-positive means 80, and the width is capped at 112") {
        consoleWidth(0) shouldBe 80
        consoleWidth(-3) shouldBe 80
        consoleWidth(60) shouldBe 60
        consoleWidth(300) shouldBe 112
    }

    test("toolRow does not throw on a negative width") {
        toolRow("bash", """{"command":"x"}""", "r", false, 10, width = -5).lines().size shouldBe 2
    }

    test("the result line drops OSC, charset selects and other control characters") {
        val r = "\u001b]8;;http://x\u0007link\u001b]8;;\u001b\\ \u001b(Bok\u0007\b\u0000done"
        toolRow("bash", "{}", r, false, 0, width = 80).lines()[1] shouldBe "    → link okdone"
    }
    test("needsYou lays out the bar, options and hint") {
        needsYou("SoPhi needs your approval to:", listOf("bash"), listOf(Option('A', "Allow once"), Option('B', "Deny")), "Press A to B · Enter or Esc denies").lines() shouldBe
            listOf("● SoPhi needs your approval to:", "┃", "┃ bash", "┃", "┃ [A] Allow once", "┃ [B] Deny", "┃", "  Press A to B · Enter or Esc denies")
    }
    test("needsYou with an empty body prints a single bar before the options") {
        needsYou("Commit this?", emptyList(), listOf(Option('A', "Yes")), "hint").lines() shouldBe
            listOf("● Commit this?", "┃", "┃ [A] Yes", "┃", "  hint")
    }
    test("riskTag is null for SAFE") {
        riskTag(dev.sophi.core.tools.RiskLevel.SAFE) shouldBe null
        riskTag(dev.sophi.core.tools.RiskLevel.CAUTION) shouldBe "[CAUTION]"
    }
    test("riskTag marks DESTRUCTIVE") {
        riskTag(dev.sophi.core.tools.RiskLevel.DESTRUCTIVE) shouldBe "[DESTRUCTIVE]"
    }
    test("needsYou with no body and no options prints the hint under one bar, never two bars in a row") {
        needsYou("Type a reply", emptyList(), emptyList(), "Type a reply · Esc skips").lines() shouldBe
            listOf("● Type a reply", "┃", "  Type a reply · Esc skips")
    }
    test("needsYou keeps model text on its own row: a newline in a title, label or note becomes a space, control codes go") {
        val out = needsYou("Which\ndatabase?\u001b[2J", emptyList(),
            listOf(Option('A', "Post\ngres\u001b]0;x\u0007", "one\nserver\u001b[31m")), "hint").lines()
        out shouldBe listOf("● Which database?", "┃", "┃ [A] Post gres  one server", "┃", "  hint")
    }
    test("a long option note is cut to one row at the window's width") {
        val row = needsYou("T", emptyList(), listOf(Option('B', "Allow for this session", "allows bash " + "# a thought ".repeat(30) + "until sophi exits")), "", width = 60).lines()[2]
        plainWidth(row) shouldBe 60
        row shouldBe "┃ [B] Allow for this session  allows bash # a thought # a t…"
        needsYou("T", emptyList(), listOf(Option('B', "Allow", "short")), "", width = 60).lines()[2] shouldBe "┃ [B] Allow  short"
    }
    test("an option note keeps its spacing, so a shown rule pattern equals the saved one") {
        needsYou("T", emptyList(), listOf(Option('A', "Allow", "allows bash echo  hi\u001b[2J\nx until sophi exits")), "").lines()[2] shouldBe
            "┃ [A] Allow  allows bash echo  hi x until sophi exits"
    }
    test("diffLines drops control sequences from a preview line and keeps its indentation") {
        diffLines("+    val x = 1\u001b[2J\u0007\u001b]0;t\u0007").single() shouldBe "+    val x = 1"
    }
    test("approvalLines never cuts a surrogate pair at the 400-char limit") {
        val value = "x".repeat(399) + "\uD83D\uDE00" + "tail"
        val shown = approvalLines("""{"command":"$value"}""").single()
        shown shouldBe "x".repeat(399) + "… (${value.length} chars)"
    }
})
