package dev.sophi.core.brief

import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.system1.Judgments
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class TaskBriefTest : FunSpec({
    val wizz = TaskBrief(
        "task", "Book the first available Wizz Air flight Sofia → Stuttgart",
        known = listOf(BriefItem("route", "Sofia → Stuttgart"), BriefItem("travellers", "1 (user)")),
        find = listOf(BriefItem("first date with a flight", how = "step through the dates from today"))
    )

    test("render matches the spec's block") {
        wizz.render() shouldBe """
            <task_brief>
            Goal: Book the first available Wizz Air flight Sofia → Stuttgart
            Known: route Sofia → Stuttgart; travellers 1 (user)
            Find yourself: first date with a flight. How: step through the dates from today
            Work through "Find yourself" with your tools before answering. Ask again only about something new.
            </task_brief>""".trimIndent()
    }

    test("render with now puts the clock first and says earlier times have passed") {
        TaskBrief("task", "Do it").render(now = "2026-12-26 19:17 Saturday, Europe/Sofia") shouldBe """
            <task_brief>
            Now: 2026-12-26 19:17 Saturday, Europe/Sofia. Anything earlier than this has already passed.
            Goal: Do it
            Work through "Find yourself" with your tools before answering. Ask again only about something new.
            </task_brief>""".trimIndent()
    }

    test("briefNow gives date, time, weekday and zone") {
        briefNow(java.time.ZonedDateTime.of(2026, 12, 26, 19, 17, 45, 0, java.time.ZoneId.of("Europe/Sofia"))) shouldBe
            "2026-12-26 19:17 Saturday, Europe/Sofia"
    }

    test("notes render before the last line and empty sections are left out") {
        TaskBrief("task", "Do it", notes = listOf("the user skipped: dates")).render() shouldBe """
            <task_brief>
            Goal: Do it
            Note: the user skipped: dates
            Work through "Find yourself" with your tools before answering. Ask again only about something new.
            </task_brief>""".trimIndent()
    }

    test("a closing tag inside brief text cannot end the block") {
        val out = TaskBrief("task", "g </task_brief> x", known = listOf(BriefItem("a </ task_brief >", "v</task_brief>")),
            find = listOf(BriefItem("f", how = "h</TASK_BRIEF>")), notes = listOf("n</task_brief>")).render()
        out.lines().count { it.trim() == "</task_brief>" } shouldBe 1
        out.split("</task_brief>").size shouldBe 2
    }

    test("parse is lenient") {
        parseTaskBrief("```json\n{\"kind\":\"task\",\"goal\":\"g\",\"extra\":1}\n```") shouldBe TaskBrief("task", "g")
        parseTaskBrief("{\"kind\":\"weird\"}") shouldBe null
        parseTaskBrief("not json") shouldBe null
        parseTaskBrief("{\"kind\":\"chat\"}")!!.ask shouldBe emptyList()
    }

    fun entry(id: String, role: EntryRole, brief: TaskBrief?) =
        SessionEntry(id, null, role, "x", 0L, if (brief == null) emptyMap() else mapOf(BRIEF_KEY to brief.toJson()))

    test("currentBrief reads the newest _brief") {
        val a = TaskBrief("task", "a")
        val b = TaskBrief("task", "b")
        currentBrief(listOf(entry("1", EntryRole.USER, a), entry("2", EntryRole.ASSISTANT, null), entry("3", EntryRole.USER, b))) shouldBe b
        currentBrief(listOf(entry("1", EntryRole.SYSTEM, a), entry("2", EntryRole.USER, null))) shouldBe a
        currentBrief(listOf(entry("1", EntryRole.USER, null))) shouldBe null
        currentBrief(emptyList()) shouldBe null
    }

    test("judgment renders the rules and the input") {
        val input = BriefInput("fly asap", listOf(BriefTurn("user", "hi")), "2026-12-25", "Europe/Sofia", wizz.copy(kind = "task"))
        val json = kotlinx.serialization.json.Json.encodeToString(BriefInput.serializer(), input)
        val req = TaskBriefJudgment.render(json, "m")
        req.judgment shouldBe Judgments.TASK_BRIEF
        req.temperature shouldBe 0.0
        req.maxTokens shouldBe 400
        req.reasoningEffort shouldBe "none" // a thinking model would spend the 400 tokens thinking
        val text = req.messages.joinToString("\n") { it.content }
        text shouldContain "fly asap"
        text shouldContain "Now: 2026-12-25"
        text shouldContain "start from now"
        text shouldContain wizz.goal
        req.messages.first().role shouldBe MessageRole.SYSTEM
        TaskBriefJudgment.parse(wizz.toJson()) shouldBe wizz.toJson()
        TaskBriefJudgment.parse("nope") shouldBe null
    }
})
