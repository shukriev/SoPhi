package dev.sophi.core.runbook

import dev.sophi.core.dryrun.ChangePlan
import dev.sophi.core.dryrun.PLAN_READ_CAP
import dev.sophi.core.dryrun.PlanRead
import dev.sophi.core.dryrun.PlanStatus
import dev.sophi.core.dryrun.PlanStep
import dev.sophi.core.dryrun.StepResult
import dev.sophi.core.tools.RiskLevel
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class RunbookDraftTest : FunSpec({
    val users = """[{"id":"u-101","name":"Dana Okafor","email":"dana@acme.test"},{"id":"u-102","name":"Lee Park","email":"lee.park@acme.test"},
        {"id":"u-103","name":"Quinn Tempest","email":"quinn.tempest@acme.test"},{"id":"u-105","name":"Ari Novak","email":"ari@acme.test"}]"""

    fun read(tool: String, args: String, result: String) = PlanRead(tool, args, result, viaHint = false)
    fun step(n: Int, tool: String, args: String) = PlanStep(n, tool, args, RiskLevel.CAUTION, allowedByRule = false)
    fun plan(reads: List<PlanRead>, steps: List<PlanStep>, dropped: Set<Int> = emptySet(), results: List<StepResult> = emptyList(),
             status: PlanStatus = PlanStatus.PENDING) =
        ChangePlan("plan_x", 1L, "t", "s", reads = reads, steps = steps, dropped = dropped, results = results, status = status)
    fun saved(p: ChangePlan, params: Map<String, String>, name: String = "rb") = draftRunbook(p, name, params) as SaveResult.Saved
    fun refused(p: ChangePlan, params: Map<String, String>) = (draftRunbook(p, "rb", params) as SaveResult.Refused).why

    val listUsers = read("idp__list_users", "{}", users)
    val offboard = plan(
        listOf(listUsers),
        listOf(step(1, "idp__disable_user", """{"user_id":"u-103"}"""), step(2, "idp__revoke_tokens", """{"user_id":"u-103"}""")),
    )

    test("a list read gets a filter on the input, never an index") {
        val s = saved(offboard, mapOf("name" to "Quinn Tempest"), "offboard")
        s.runbook.reads.single() shouldBe RunbookRead("r1", "idp__list_users", JsonObject(emptyMap()))
        s.runbook.steps.map { it.args["user_id"] } shouldBe List(2) { JsonPrimitive("{{r1[name=name].id}}") }
        s.runbook.from shouldBe "plan_x"
        s.runbook.params.keys shouldBe setOf("name")
        s.bindings shouldBe listOf(Binding(1, "user_id", "r1 [name=name].id"), Binding(2, "user_id", "r1 [name=name].id"))
    }
    test("an input swapped exactly and inside text") {
        val s = saved(plan(emptyList(), listOf(step(1, "m__t", """{"email":"jane@acme.com","note":"Offboarded jane@acme.com"}"""))), mapOf("user" to "jane@acme.com"))
        s.runbook.steps[0].args["email"] shouldBe JsonPrimitive("{{user}}")
        s.runbook.steps[0].args["note"] shouldBe JsonPrimitive("Offboarded {{user}}")
    }
    test("an email input matches ignoring case") {
        val s = saved(plan(emptyList(), listOf(step(1, "m__t", """{"email":"Jane@ACME.com","note":"bye JANE@acme.com"}"""))), mapOf("user" to "jane@acme.com"))
        s.runbook.steps[0].args["email"] shouldBe JsonPrimitive("{{user}}")
        s.runbook.steps[0].args["note"] shouldBe JsonPrimitive("bye {{user}}")
    }
    test("r1.id bound from an object read") {
        val p = plan(listOf(read("okta__get_user", """{"login":"jane@acme.com"}""", """{"id":"00u9","email":"jane@acme.com"}""")),
            listOf(step(1, "okta__deactivate", """{"id":"00u9"}""")))
        val s = saved(p, mapOf("user" to "jane@acme.com"))
        s.runbook.steps[0].args["id"] shouldBe JsonPrimitive("{{r1.id}}")
        s.runbook.reads[0].args["login"] shouldBe JsonPrimitive("{{user}}")
    }
    test("a value found nowhere stays fixed and is reported") {
        val s = saved(plan(listOf(listUsers), listOf(step(1, "m__t", """{"org":"acme","who":"u-103"}"""))), mapOf("name" to "Quinn Tempest"))
        s.runbook.steps[0].args["org"] shouldBe JsonPrimitive("acme")
        s.bindings shouldContain Binding(1, "org", "= acme (fixed)")
    }
    test("a number is searched too, and a string is not a number") {
        val p = plan(listOf(read("a__get", "{}", """{"n":7,"s":"8"}""")), listOf(step(1, "a__t", """{"x":7,"y":8,"z":"8"}""")))
        val s = saved(p, emptyMap())
        s.runbook.steps[0].args["x"] shouldBe JsonPrimitive("{{r1.n}}")
        s.runbook.steps[0].args["y"] shouldBe JsonPrimitive(8)
        s.runbook.steps[0].args["z"] shouldBe JsonPrimitive("{{r1.s}}")
    }
    test("a value at two equally short paths is refused, naming it") {
        val p = plan(listOf(read("a__get", "{}", """{"id":"u-103"}"""), read("b__get", "{}", """{"id":"u-103"}""")), listOf(step(1, "a__t", """{"x":"u-103"}""")))
        refused(p, emptyMap()) shouldContain "u-103"
        val q = plan(listOf(read("a__get", "{}", """{"id":"u-103","alt":"u-103"}""")), listOf(step(1, "a__t", """{"x":"u-103"}""")))
        refused(q, emptyMap()) shouldContain "u-103"
    }
    test("the shortest of several paths wins") {
        val p = plan(listOf(read("a__get", "{}", """{"id":"u-103","manager":{"id":"u-103"}}""")), listOf(step(1, "a__t", """{"x":"u-103"}""")))
        saved(p, emptyMap()).runbook.steps[0].args["x"] shouldBe JsonPrimitive("{{r1.id}}")
    }
    test("an index with no element field matching an input is refused") {
        refused(offboard, mapOf("name" to "Nobody Here")) shouldContain "u-103"
    }
    test("a filter that matches two elements is refused") {
        val p = plan(listOf(read("a__list", "{}", """[{"id":"a","name":"Sam"},{"id":"b","name":"Sam"}]""")), listOf(step(1, "a__t", """{"x":"a"}""")))
        refused(p, mapOf("name" to "Sam")) shouldContain "Sam"
    }
    test("a read cut at PLAN_READ_CAP that might hold a value is refused") {
        val p = plan(listOf(read("a__list", "{}", "x".repeat(PLAN_READ_CAP))), listOf(step(1, "a__t", """{"org":"acme"}""")))
        refused(p, emptyMap()) shouldContain "acme"
    }
    test("a text read holding the value is refused, one that doesn't leaves it fixed") {
        val holds = plan(listOf(read("a__search", "{}", "found acme in group 3")), listOf(step(1, "a__t", """{"org":"acme"}""")))
        refused(holds, emptyMap()) shouldContain "acme"
        val no = plan(listOf(read("a__search", "{}", "no results")), listOf(step(1, "a__t", """{"org":"acme"}""")))
        saved(no, emptyMap()).runbook.steps[0].args["org"] shouldBe JsonPrimitive("acme")
    }
    test("dropped steps are left out") {
        val s = saved(plan(listOf(listUsers), offboard.steps, dropped = setOf(2)), mapOf("name" to "Quinn Tempest"))
        s.runbook.steps.map { it.tool } shouldBe listOf("idp__disable_user")
    }
    test("a done plan's step-2 id found in step 1's result is {{s1.id}}, not fixed") {
        val done = plan(emptyList(),
            listOf(step(1, "idp__create_user", """{"name":"Lee Park","email":"lee.park@acme.test"}"""), step(2, "idp__add_to_group", """{"id":"u-106","group":"eng"}""")),
            results = listOf(StepResult(1, "ok", """{"id":"u-106"}"""), StepResult(2, "ok", "added")), status = PlanStatus.DONE)
        val s = saved(done, mapOf("name" to "Lee Park", "email" to "lee.park@acme.test"))
        s.runbook.steps[1].args["id"] shouldBe JsonPrimitive("{{s1.id}}")
        s.runbook.steps[1].args["group"] shouldBe JsonPrimitive("eng")
        s.bindings shouldContain Binding(2, "id", "s1 .id")
    }
    test("a text step result is no source and refuses nothing") {
        val done = plan(emptyList(), listOf(step(1, "a__x", """{"v":"u-103"}"""), step(2, "a__y", """{"v":"u-103"}""")),
            results = listOf(StepResult(1, "ok", "x done for u-103")), status = PlanStatus.DONE)
        saved(done, emptyMap()).runbook.steps[1].args["v"] shouldBe JsonPrimitive("u-103")
    }
    test("a value in a read and in a change result is refused") {
        val done = plan(listOf(read("a__get", "{}", """{"id":"u-9"}""")), listOf(step(1, "a__x", "{}"), step(2, "a__y", """{"v":"u-9"}""")),
            results = listOf(StepResult(1, "ok", """{"id":"u-9"}""")), status = PlanStatus.DONE)
        refused(done, emptyMap()) shouldContain "u-9"
    }
    test("a read nothing binds from is dropped and reported") {
        val p = plan(listOf(listUsers, read("idp__search", """{"q":"zed"}""", "[]")), offboard.steps)
        val s = saved(p, mapOf("name" to "Quinn Tempest"))
        s.runbook.reads.size shouldBe 1
        s.notes.single() shouldContain "dropped lookup idp search"
    }
    test("a read bound from an earlier read keeps its order, renumbered") {
        val p = plan(
            listOf(read("a__noise", "{}", "[]"), read("a__list", "{}", users), read("a__get_user", """{"id":"u-103"}""", """{"id":"u-103","org":"o-7"}""")),
            listOf(step(1, "a__x", """{"org":"o-7"}""")),
        )
        val s = saved(p, mapOf("name" to "Quinn Tempest"))
        s.runbook.reads.map { it.id to it.tool } shouldBe listOf("r1" to "a__list", "r2" to "a__get_user")
        s.runbook.reads[1].args["id"] shouldBe JsonPrimitive("{{r1[name=name].id}}")
        s.runbook.steps[0].args["org"] shouldBe JsonPrimitive("{{r2.org}}")
    }
    test("the same tool and arguments read twice is kept once") {
        val p = plan(listOf(listUsers, read("idp__list_users", "{ }", users)), offboard.steps)
        saved(p, mapOf("name" to "Quinn Tempest")).runbook.reads.size shouldBe 1
    }
    test("an input used nowhere is refused") {
        refused(offboard, mapOf("name" to "Quinn Tempest", "extra" to "Nobody")) shouldContain "extra"
    }
    test("a bad name and an input named like a lookup are refused") {
        (draftRunbook(offboard, "Off Board", mapOf("name" to "Quinn Tempest")) as SaveResult.Refused).why shouldContain "Off Board"
        refused(offboard, mapOf("r1" to "Quinn Tempest")) shouldContain "r1"
    }
    test("a fixed value or text holding {{ is refused, naming it") {
        refused(plan(emptyList(), listOf(step(1, "a__x", """{"t":"{{r1.id}}"}"""))), emptyMap()) shouldContain "{{r1.id}} contains {{ … }}, which a runbook would read as a placeholder"
        refused(plan(emptyList(), listOf(step(1, "a__x", """{"t":"hi {{x}} jane@acme.com"}"""))), mapOf("u" to "jane@acme.com")) shouldContain "{{x}}"
    }
    test("bindingsOf reads a hand-made runbook") {
        val rb = Runbook("rb", steps = listOf(RunbookStep("a__t", kotlinx.serialization.json.buildJsonObject {
            put("a", JsonPrimitive("{{u}}")); put("b", JsonPrimitive("hi {{u}}")); put("c", JsonPrimitive("{{r1[name=u].id}}"))
            put("d", JsonPrimitive("{{s1.id}}")); put("e", JsonPrimitive(7)); put("f", JsonPrimitive(true))
        })))
        bindingsOf(rb) shouldBe listOf(Binding(1, "a", "input u"), Binding(1, "b", "input u"), Binding(1, "c", "r1 [name=u].id"),
            Binding(1, "d", "s1 .id"), Binding(1, "e", "= 7 (fixed)"))
    }
    test("a dropped lookup neither uses an input nor stops the save") {
        val noise = read("idp__search", """{"q":"Nobody"}""", "[]")
        refused(plan(listOf(listUsers, noise), offboard.steps), mapOf("name" to "Quinn Tempest", "q" to "Nobody")) shouldContain "input q isn't used"
        val bad = read("idp__search", """{"q":"{{x}}"}""", "[]")
        saved(plan(listOf(listUsers, bad), offboard.steps), mapOf("name" to "Quinn Tempest")).notes.single() shouldContain "dropped lookup"
        val odd = read("idp__search", "[1]", "[]")
        saved(plan(listOf(listUsers, odd), offboard.steps), mapOf("name" to "Quinn Tempest")).runbook.reads.size shouldBe 1
    }
    test("a kept lookup that can't be bound stops the save") {
        val p = plan(listOf(read("a__get", """{"id":"{{x}}"}""", """{"v":"k"}""")), listOf(step(1, "a__t", """{"v":"k"}""")))
        refused(p, emptyMap()) shouldContain "{{x}}"
    }
    test("an input named like a lookup id with more text is renumbered safely") {
        val p = plan(listOf(read("a__noise", "{}", "[]"), listUsers), offboard.steps)
        val s = saved(p, mapOf("r1x" to "Quinn Tempest"))
        s.runbook.steps[0].args["user_id"] shouldBe JsonPrimitive("{{r1[name=r1x].id}}")
        val t = saved(plan(emptyList(), listOf(step(1, "a__t", """{"v":"jane"}"""))), mapOf("r1x" to "jane"))
        t.runbook.steps[0].args["v"] shouldBe JsonPrimitive("{{r1x}}")
    }
    test("list then get then change binds from the shortest path") {
        val p = plan(listOf(listUsers, read("idp__get_user", """{"id":"u-103"}""", """{"id":"u-103","name":"Quinn Tempest"}""")),
            listOf(step(1, "idp__disable_user", """{"user_id":"u-103"}""")))
        val s = saved(p, mapOf("name" to "Quinn Tempest"))
        s.runbook.reads.map { it.id } shouldBe listOf("r1", "r2")
        s.runbook.reads[1].args["id"] shouldBe JsonPrimitive("{{r1[name=name].id}}")
        s.runbook.steps[0].args["user_id"] shouldBe JsonPrimitive("{{r2.id}}")
    }
    test("a cut or non-JSON read that might hold the value stops a bind from another source") {
        val cut = read("a__big", "{}", "x".repeat(PLAN_READ_CAP))
        refused(plan(listOf(cut, read("a__get", "{}", """{"id":"u-9"}""")), listOf(step(1, "a__t", """{"v":"u-9"}"""))), emptyMap()) shouldContain "cut"
        val text = read("a__search", "{}", "found u-9 here")
        refused(plan(listOf(text, read("a__get", "{}", """{"id":"u-9"}""")), listOf(step(1, "a__t", """{"v":"u-9"}"""))), emptyMap()) shouldContain "u-9"
    }
    test("a number is looked for as a whole token in a text read") {
        val p = plan(listOf(read("a__search", "{}", "found 17 results")), listOf(step(1, "a__t", """{"n":7}""")))
        saved(p, emptyMap()).runbook.steps[0].args["n"] shouldBe JsonPrimitive(7)
    }
    test("a bare JSON number read is no source, for reads or steps") {
        val p = plan(listOf(read("a__count", "{}", "7")), listOf(step(1, "a__t", """{"n":8}"""), step(2, "a__t", """{"n":9}""")),
            results = listOf(StepResult(1, "ok", "9")), status = PlanStatus.DONE)
        saved(p, emptyMap()).runbook.steps[1].args["n"] shouldBe JsonPrimitive(9)
        // a number that is a whole token of a non-JSON read (a bare number is text) is refused, like a string
        refused(plan(listOf(read("a__count", "{}", "7")), listOf(step(1, "a__t", """{"n":7}"""))), emptyMap()) shouldContain "isn't JSON"
    }
    test("a filter is written inside a step-result path") {
        val done = plan(emptyList(), listOf(step(1, "a__make", """{"name":"Lee"}"""), step(2, "a__t", """{"v":"g-2"}""")),
            results = listOf(StepResult(1, "ok", """{"groups":[{"id":"g-1","name":"ops"},{"id":"g-2","name":"Lee"}]}""")), status = PlanStatus.DONE)
        saved(done, mapOf("who" to "Lee")).runbook.steps[1].args["v"] shouldBe JsonPrimitive("{{s1.groups[name=who].id}}")
    }
    test("a blank input and a repeated value are explained") {
        refused(offboard, mapOf("name" to "Quinn Tempest", "x" to "  ")) shouldContain "input x is blank"
        refused(offboard, mapOf("name" to "Quinn Tempest", "again" to "Quinn Tempest")) shouldContain "same value as name"
    }
    test("a long dropped lookup is cut with an ellipsis") {
        val long = read("idp__search", """{"q":"${"z".repeat(300)}"}""", "[]")
        saved(plan(listOf(listUsers, long), offboard.steps), mapOf("name" to "Quinn Tempest")).notes.single().endsWith("…") shouldBe true
    }
    test("a cut read refuses any number, even one past the kept text; a text read refuses a whole-token match") {
        val cut = read("a__big", "{}", "x".repeat(PLAN_READ_CAP))
        val c = refused(plan(listOf(cut), listOf(step(1, "a__t", """{"limit":10}"""))), emptyMap())
        c shouldContain "cut"; c shouldContain "write the runbook by hand"
        val text = read("a__search", "{}", "found member 12345 here")
        val t = refused(plan(listOf(text), listOf(step(1, "a__t", """{"id":12345}"""))), emptyMap())
        t shouldContain "isn't JSON"; t shouldContain "write the runbook by hand"
    }
    test("a number is not blocked by a text read that lacks it as a whole token; . and - next to a digit belong to the token") {
        saved(plan(listOf(read("a__s", "{}", "no ids here")), listOf(step(1, "a__t", """{"limit":10}"""))), emptyMap())
            .bindings shouldBe listOf(Binding(1, "limit", "= 10 (fixed)"))
        for (text in listOf("ratio 1.5 now", "range 12-1 and 3-1", "v 0.1 and -2.1")) {
            saved(plan(listOf(read("a__s", "{}", text)), listOf(step(1, "a__t", """{"n":1}"""))), emptyMap()).runbook.steps[0].args["n"] shouldBe JsonPrimitive(1)
        }
        refused(plan(listOf(read("a__s", "{}", "one: 1, two")), listOf(step(1, "a__t", """{"n":1}"""))), emptyMap()) shouldContain "isn't JSON"
        refused(plan(listOf(read("a__s", "{}", "done 1.")), listOf(step(1, "a__t", """{"n":1}"""))), emptyMap()) shouldContain "isn't JSON"
    }
    test("a refusal says how to go on, and naming the value as an input does") {
        val p = plan(listOf(read("a__search", "{}", "found u-9 here")), listOf(step(1, "a__t", """{"v":"u-9"}""")))
        refused(p, emptyMap()) shouldContain "to keep it, name it as an input: <name>=u-9"
        saved(p, mapOf("who" to "u-9")).runbook.steps[0].args["v"] shouldBe JsonPrimitive("{{who}}")
        val cut = plan(listOf(read("a__big", "{}", "x".repeat(PLAN_READ_CAP))), listOf(step(1, "a__t", """{"org":"acme"}""")))
        refused(cut, emptyMap()) shouldContain "to keep it, name it as an input: <name>=acme"
        saved(cut, mapOf("org" to "acme")).runbook.steps[0].args["org"] shouldBe JsonPrimitive("{{org}}")
        val two = plan(listOf(read("a__get", "{}", """{"id":"u-103"}"""), read("b__get", "{}", """{"id":"u-103"}""")), listOf(step(1, "a__t", """{"x":"u-103"}""")))
        refused(two, emptyMap()) shouldContain "to keep it, name it as an input: <name>=u-103"
    }
    test("a number refusal says a number can't be an input") {
        val two = plan(listOf(read("a__get", "{}", """{"n":7}"""), read("b__get", "{}", """{"n":7}""")), listOf(step(1, "a__t", """{"x":7}""")))
        val why = refused(two, emptyMap())
        why shouldContain "a number can't be an input; edit the plan's step to a value no lookup returns, or write the runbook by hand"
        why shouldNotContain "name it as an input"
        val mixed = plan(listOf(read("a__get", "{}", """{"n":7}""")), listOf(step(1, "a__x", "{}"), step(2, "a__t", """{"x":7}""")),
            results = listOf(StepResult(1, "ok", """{"n":7}""")), status = PlanStatus.DONE)
        refused(mixed, emptyMap()) shouldContain "a number can't be an input"
    }
    test("a {{ value gets the input hint, and naming the input saves it") {
        val p = plan(emptyList(), listOf(step(1, "a__t", """{"t":"{{r1.id}}"}""")))
        refused(p, emptyMap()) shouldContain "to keep it, name it as an input: <name>={{r1.id}}"
        saved(p, mapOf("t" to "{{r1.id}}")).runbook.steps[0].args["t"] shouldBe JsonPrimitive("{{t}}")
    }
})
