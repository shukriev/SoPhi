package dev.sophi.cli

import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PlanRead
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.tools.RiskLevel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import java.time.LocalDateTime
import java.time.ZoneId

private val zone = ZoneId.of("Europe/Berlin")
private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

private fun plan(vararg steps: PlanStep, reads: List<PlanRead> = emptyList()) =
    ChangePlan("plan_r", 1L, "offboard jane@acme.com", "s1", reads = reads, steps = steps.toList())

private val okta = PlanStep(1, "okta__deactivate_user", """{"id":"00u9f","token":"sekret-value-123"}""", RiskLevel.DESTRUCTIVE, false)
private val github = PlanStep(2, "github__remove_org_member", """{"org":"acme","user":"jdoe"}""", RiskLevel.DESTRUCTIVE, true)

class PlanReviewTest : FunSpec({
    val mask: (String) -> String = { it.replace("sekret-value-123", "[REDACTED:secret]") }
    val now = { at(2026, 11, 2, 10, 0) }

    val third = PlanStep(3, "slack__deactivate_user", """{"user":"U04"}""", RiskLevel.DESTRUCTIVE, false)
    val plan3 = plan(okta, github, third)
    fun review(p: ChangePlan = plan3, lines: List<String>, out: MutableList<String> = mutableListOf()) =
        runBlocking { reviewPlan(p, ScriptedInputSource(lines), out::add, mask, now, zone) }

    test("a runbook plan: title carries the ref, notes are rows, {{sN}} args read as step arrows; other plans show it raw") {
        val rb = plan(PlanStep(1, "okta__find_user", """{"email":"a"}""", RiskLevel.DESTRUCTIVE, false),
            PlanStep(2, "github__remove_org_member", """{"id":"{{s1.id}}","group":"eng","tok":"{{s1.items[0].id}}"}""", RiskLevel.DESTRUCTIVE, false))
            .copy(runbook = "offboard@3", notes = listOf("skipped 2 github remove_org_member: no match for email = sam@acme.com in r2 (optional step) sekret-value-123\u001b[2J"))
        val block = renderPlan(rb, mask)
        block.lines().first() shouldBe "● Plan first · 2 changes in 2 systems wait for you · runbook offboard v3"
        block shouldContain "id ← step 1 id group=eng tok ← step 1 items[0].id"
        block shouldContain "[skipped] 2 github remove_org_member: no match for email = sam@acme.com in r2 (optional step) [REDACTED:secret]"
        block shouldNotContain "\u001b"
        renderPlan(rb.copy(runbook = null, notes = emptyList()), mask) shouldContain "id={{s1.id}}"
    }

    test("only a value that is exactly one placeholder reads as an arrow; anything else is shown as written") {
        fun row(v: String) = renderPlan(plan(PlanStep(1, "okta__x", """{"k":"$v"}""", RiskLevel.DESTRUCTIVE, false)).copy(runbook = "x@1"), mask)
        row("{{s1.id}}-{{s2.id}}") shouldContain "k={{s1.id}}-{{s2.id}}"
        row("{{s1id}}") shouldContain "k={{s1id}}"
        row("{{s1.id}} {{r1.x}}") shouldContain "k={{s1.id}} {{r1.x}}"
        row("{{ s1.id }}") shouldContain "k ← step 1 id"
        row("{{s2[0].name}}") shouldContain "k ← step 2 [0].name"
    }

    test("a long note is cut to the row, a one-word note has no trailing space") {
        val long = renderPlan(plan(okta).copy(runbook = "x@1", notes = listOf("skipped 2 a " + "word ".repeat(40))), mask, prompt = false)
        long.lines().first { "skipped" in it }.length shouldBe 114 // the 112-column row, plus the plain palette's brackets around the first word
        long shouldContain "…"
        renderPlan(plan(okta).copy(runbook = "x@1", notes = listOf("skipped")), mask, prompt = false).lines().first { "skipped" in it }.endsWith("[skipped]") shouldBe true
    }

    test("the block: title, aligned step rows, options A to D and the hint") {
        val block = renderPlan(plan3, mask)
        block.lines().first() shouldBe "● Plan first · 3 changes in 3 systems wait for you"
        block shouldContain "1  okta    deactivate_user    id=00u9f token=[REDACTED:secret]"
        block shouldContain "2  github  remove_org_member  org=acme user=jdoe (allowed by your rule)"
        block shouldContain "[A] Approve all"; block shouldContain "[D] Cancel"; block shouldContain PLAN_HINT
        block shouldNotContain "sekret-value-123"
    }

    test("rows align: args start at one offset; a name past the cap is shown whole") {
        val rows = renderPlan(plan3, mask).lines().filter { Regex("^┃ \\d  ").containsMatchIn(it) }
        rows.size shouldBe 3
        rows.map { r -> Regex("(id|org|user)=").find(r)!!.range.first }.distinct().size shouldBe 1
        val long = "x".repeat(30)
        renderPlan(plan(okta.copy(tool = "okta__$long")), mask) shouldContain "okta  $long  id=00u9f"
    }

    test("reads print above the block as read-only rows") {
        val out = mutableListOf<String>()
        review(plan(okta, github, reads = listOf(PlanRead("okta__find_user", "{}", "00u9f", viaHint = true))), listOf("s"), out)
        out.first() shouldContain "okta find_user"
        out.first() shouldContain "read-only per server"
        out[1] shouldContain "Plan first"
    }

    test("long values are cut in the list and shown whole with b") {
        val long = okta.copy(args = """{"note":"${"x".repeat(80)}"}""")
        renderPlan(plan(long), mask) shouldNotContain "x".repeat(80)
        renderPlan(plan(long), mask, full = true) shouldContain "x".repeat(80)
    }

    test("a lone letter picks; c 2,3 and the old d 1,3 drop; a lone d cancels") {
        val out = mutableListOf<String>()
        review(lines = listOf("c 2", "a")) shouldBe PlanChoice.Approve(setOf(2))
        review(lines = listOf("d 1,3", "a")) shouldBe PlanChoice.Approve(setOf(1, 3))
        review(lines = listOf("d")) shouldBe PlanChoice.Cancel
        review(lines = listOf("b", "a"), out = out) shouldBe PlanChoice.Approve(emptySet())
        out.joinToString("\n") shouldContain "token=[REDACTED:secret]"
        review(lines = listOf("c", "a"), out = out)
        out.joinToString("\n") shouldContain "Which steps? For example: c 2,3"
        review(lines = listOf("s")) shouldBe PlanChoice.Save
        review(lines = listOf("zzz", "s"), out = out)
        out.count { it == PLAN_KEYS } shouldBe 1
    }

    test("dropping a step a kept step reads through {{sN}} is refused, naming both; dropping both is fine") {
        val chain = plan(PlanStep(1, "okta__find_user", """{"email":"a"}""", RiskLevel.DESTRUCTIVE, false),
            PlanStep(2, "okta__make_group", """{"user":"{{s1.id}}"}""", RiskLevel.DESTRUCTIVE, false),
            PlanStep(3, "github__add", """{"group":"{{s2.id}}"}""", RiskLevel.DESTRUCTIVE, false)).copy(runbook = "x@1")
        val out = mutableListOf<String>()
        review(chain, listOf("c 2", "a"), out) shouldBe PlanChoice.Approve(emptySet())
        out.joinToString("\n") shouldContain "Step 3 reads step 2's result"
        review(chain, listOf("c 2,3", "a")) shouldBe PlanChoice.Approve(setOf(2, 3))
        review(chain, listOf("c 3", "c 2", "a")) shouldBe PlanChoice.Approve(setOf(2, 3))
    }

    test("a secret longer than the cut is masked before it is cut") {
        val secret = "sk-" + "a1b2".repeat(15) // 63 chars
        val p = plan(okta.copy(args = """{"id":"00u9f","token":"$secret"}"""))
        val shown = renderPlan(p, { it.replace(secret, "[REDACTED:secret]") })
        shown shouldContain "token=[REDACTED:secret]"
        shown shouldNotContain "sk-a1b2"
    }

    test("a one-step plan: A approves, B saves, C cancels, end of input saves") {
        val out = mutableListOf<String>()
        review(plan(okta), listOf("a"), out) shouldBe PlanChoice.Approve(emptySet())
        out.joinToString("\n") shouldContain "[A] Approve"
        out.joinToString("\n") shouldContain "[B] Save for later"
        out.joinToString("\n") shouldContain "[C] Cancel"
        review(plan(okta), listOf("y")) shouldBe PlanChoice.Approve(emptySet())
        review(plan(okta), listOf("b")) shouldBe PlanChoice.Save
        review(plan(okta), listOf("c")) shouldBe PlanChoice.Cancel
        review(plan(okta), listOf("n")) shouldBe PlanChoice.Cancel
        review(plan(okta), listOf("")) shouldBe PlanChoice.Save
        review(plan(okta), emptyList()) shouldBe PlanChoice.Save
    }

    test("t parses a time and schedules") {
        runBlocking { reviewPlan(plan(okta, github), ScriptedInputSource(listOf("t 18:00")), {}, mask, now, zone) } shouldBe
            PlanChoice.RunAt(at(2026, 11, 2, 18, 0), emptySet())
        // a time already past today means tomorrow
        runBlocking { reviewPlan(plan(okta, github), ScriptedInputSource(listOf("t 09:00")), {}, mask, now, zone) } shouldBe
            PlanChoice.RunAt(at(2026, 11, 3, 9, 0), emptySet())
        runBlocking { reviewPlan(plan(okta, github), ScriptedInputSource(listOf("t 2026-11-06 18:30")), {}, mask, now, zone) } shouldBe
            PlanChoice.RunAt(at(2026, 11, 6, 18, 30), emptySet())
    }

    test("a time it can't read asks again") {
        val out = mutableListOf<String>()
        runBlocking { reviewPlan(plan(okta, github), ScriptedInputSource(listOf("t friday", "s")), out::add, mask, now, zone) } shouldBe PlanChoice.Save
        out.joinToString("\n") shouldContain "HH:mm"
    }

    test("n cancels the plan; no answer keeps it saved") {
        runBlocking { reviewPlan(plan(okta, github), ScriptedInputSource(listOf("n")), {}, mask, now, zone) } shouldBe PlanChoice.Cancel
        runBlocking { reviewPlan(plan(okta, github), ScriptedInputSource(emptyList()), {}, mask, now, zone) } shouldBe PlanChoice.Save
    }

    test("settings menu lists plan-first and trust-read-only-hints") {
        CLI_SETTINGS.single { it.key == "plan-first" }.kind shouldBe SettingKind.Choice(listOf("outside", "every", "off"))
        CLI_SETTINGS.single { it.key == "trust-read-only-hints" }.kind shouldBe SettingKind.Bool
    }
})
