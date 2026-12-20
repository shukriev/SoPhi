package dev.sophi.artifacts.kinds

import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json

/** The morning check: timer → agent → exclusive → user | end. */
const val MORNING_CHECK = """{"name":"Morning check","start":{"type":"timer","cron":"0 8 * * 1-5"},
  "steps":[
    {"id":"look","type":"agent","label":"Check calendar","goal":"Read today's calendar and list clashes"},
    {"id":"any","type":"exclusive","label":"Any clashes?"},
    {"id":"tell","type":"user","label":"Tell me","question":"Clashes today. Move one?","choices":["Yes","No"]},
    {"id":"done","type":"end","label":"Done"}],
  "links":[{"from":"look","to":"any"},
    {"from":"any","to":"tell","condition":"${'$'}{look.result} contains \"clash\""},
    {"from":"any","to":"done","default":true},
    {"from":"tell","to":"done"}]}"""

class FlowKindTest : FunSpec({
    fun check(s: String) = Kinds.check(Kind.FLOW, Json.parseToJsonElement(s), { false })
    fun invalid(s: String, part: String) {
        val c = check(s)
        c.shouldBeInstanceOf<Checked.Invalid>()
        c.problems.joinToString("\n") shouldContain part
    }
    /** A flow of [steps] (JSON objects) and [links] with a manual start. */
    fun flow(steps: String, links: String, start: String = """{"type":"manual"}""") =
        """{"name":"F","start":$start,"steps":[$steps],"links":[$links]}"""
    val agent = """{"id":"a","type":"agent","label":"A","goal":"do it"}"""
    val end = """{"id":"e","type":"end","label":"End"}"""
    val ae = """{"from":"a","to":"e"}"""

    test("the morning check is valid and round-trips through its canonical form") {
        val c = check(MORNING_CHECK)
        c.shouldBeInstanceOf<Checked.Ok>()
        check(c.canonical) shouldBe c
        Kinds.flow(c.canonical).steps.size shouldBe 4
    }

    test("Kind parses flow") { Kind.parse("flow") shouldBe Kind.FLOW }

    test("a bad step id names the step") { invalid(flow("""{"id":"a b","type":"end","label":"E"}""", ""), "step \"a b\": id") }
    test("a duplicate step id") { invalid(flow("$agent,$agent,$end", ae), "step \"a\": id is used twice") }
    test("no steps") { invalid(flow("", ""), "1 to 100 steps") }
    test("too many steps") {
        val steps = (1..101).joinToString(",") { """{"id":"s$it","type":"end","label":"S"}""" }
        invalid(flow(steps, ""), "1 to 100 steps")
    }
    test("an unknown step type") { invalid(flow("""{"id":"a","type":"magic","label":"A"},$end""", ae), "step \"a\": type \"magic\"") }
    test("an empty label") { invalid(flow("""{"id":"a","type":"agent","label":"","goal":"g"},$end""", ae), "step \"a\": label") }
    test("two steps with nothing pointing at them: no single start") {
        invalid(flow("$agent,$end,{\"id\":\"b\",\"type\":\"end\",\"label\":\"B\"}", ae), "exactly one first step")
    }
    test("no end step") {
        invalid(flow("$agent,{\"id\":\"b\",\"type\":\"agent\",\"label\":\"B\",\"goal\":\"g\"}", """{"from":"a","to":"b"}"""), "at least one end")
    }
    test("a link to an unknown step") { invalid(flow("$agent,$end", """$ae,{"from":"a","to":"zz"}"""), "link a -> zz: step \"zz\" does not exist") }
    test("a non-end step with no way on") {
        invalid(flow("$agent,$end,{\"id\":\"b\",\"type\":\"agent\",\"label\":\"B\",\"goal\":\"g\"}", """$ae,{"from":"a","to":"b"}"""),
            "step \"b\": no link leads on from it")
    }
    test("an end with a link out") {
        invalid(flow("$agent,$end,{\"id\":\"e2\",\"type\":\"end\",\"label\":\"E2\"}", """$ae,{"from":"e","to":"e2"}"""), "step \"e\": an end step")
    }
    test("an unreachable step") {
        // b and c point at each other: neither is the first step, neither is reached.
        invalid(flow("""$agent,$end,{"id":"b","type":"exclusive","label":"B"},{"id":"c","type":"agent","label":"C","goal":"g"}""",
            """$ae,{"from":"b","to":"c","default":true},{"from":"b","to":"e","condition":"\"x\" == \"x\""},{"from":"c","to":"b"}"""),
            "step \"b\": not reachable")
    }
    test("an exclusive gateway needs two ways out") {
        invalid(flow("""{"id":"x","type":"exclusive","label":"X"},$end""", """{"from":"x","to":"e","default":true}"""), "step \"x\": an exclusive gateway needs 2 or more")
    }
    test("an exclusive gateway needs exactly one default") {
        invalid(flow("""{"id":"x","type":"exclusive","label":"X"},$end,{"id":"e2","type":"end","label":"E2"}""",
            """{"from":"x","to":"e","condition":"\"a\" == \"a\""},{"from":"x","to":"e2","condition":"\"a\" == \"b\""}"""), "step \"x\": an exclusive gateway needs exactly one default")
    }
    test("an exclusive gateway's other links need a condition or ask") {
        invalid(flow("""{"id":"x","type":"exclusive","label":"X"},$end,{"id":"e2","type":"end","label":"E2"}""",
            """{"from":"x","to":"e","default":true},{"from":"x","to":"e2"}"""), "link x -> e2: needs a condition or ask")
    }
    test("a condition on a link not from an exclusive gateway") {
        invalid(flow("$agent,$end", """{"from":"a","to":"e","condition":"\"a\" == \"a\""}"""), "link a -> e: only links from an exclusive gateway")
    }
    test("a parallel gateway with one in and one out") {
        invalid(flow("""$agent,{"id":"p","type":"parallel","label":"P"},$end""", """{"from":"a","to":"p"},{"from":"p","to":"e"}"""),
            "step \"p\": a parallel gateway splits")
    }
    test("an agent step needs a goal") { invalid(flow("""{"id":"a","type":"agent","label":"A"},$end""", ae), "step \"a\": an agent step needs a goal") }
    test("a tool step needs a tool") { invalid(flow("""{"id":"a","type":"tool","label":"A"},$end""", ae), "step \"a\": a tool step needs a tool") }
    test("a user step needs a question") { invalid(flow("""{"id":"a","type":"user","label":"A"},$end""", ae), "step \"a\": a user step needs a question") }
    test("a wait needs minutes or a time") { invalid(flow("""{"id":"a","type":"wait","label":"A"},$end""", ae), "step \"a\": a wait needs waitMinutes or until") }
    test("a wait with both") {
        invalid(flow("""{"id":"a","type":"wait","label":"A","waitMinutes":5,"until":"09:00"},$end""", ae), "step \"a\": a wait needs waitMinutes or until")
    }
    test("a wait until a bad time") { invalid(flow("""{"id":"a","type":"wait","label":"A","until":"25:00"},$end""", ae), "step \"a\": until") }
    test("retries over 3") { invalid(flow("""{"id":"a","type":"agent","label":"A","goal":"g","retries":4},$end""", ae), "step \"a\": retries") }
    test("onError to an unknown step") {
        invalid(flow("""{"id":"a","type":"agent","label":"A","goal":"g","onError":"zz"},$end""", ae), "step \"a\": onError \"zz\" does not exist")
    }
    test("a timer start needs a valid cron") { invalid(flow("$agent,$end", ae, """{"type":"timer","cron":"every day"}"""), "start: cron") }
    test("a watch start needs an http url") { invalid(flow("$agent,$end", ae, """{"type":"watch","url":"file:///etc/passwd"}"""), "start: url") }
    test("an unknown start type") { invalid(flow("$agent,$end", ae, """{"type":"email"}"""), "start: type \"email\"") }
    test("a loop with no gateway on it") {
        invalid(flow("""$agent,{"id":"b","type":"agent","label":"B","goal":"g"},{"id":"x","type":"exclusive","label":"X"},$end""",
            """{"from":"a","to":"b"},{"from":"b","to":"a"},{"from":"b","to":"x"},{"from":"x","to":"e","default":true},{"from":"x","to":"a","condition":"\"a\" == \"b\""}"""),
            "loop with no exclusive gateway")
    }
    test("a loop through an exclusive gateway is fine") {
        check(flow("""{"id":"s","type":"agent","label":"S","goal":"g"},$agent,{"id":"x","type":"exclusive","label":"X"},$end""",
            """{"from":"s","to":"a"},{"from":"a","to":"x"},{"from":"x","to":"a","condition":"${'$'}{a.result} == \"again\""},{"from":"x","to":"e","default":true}"""))
            .shouldBeInstanceOf<Checked.Ok>()
    }
    test("a loop back to the very first step leaves no first step, and says so") {
        invalid(flow("""$agent,{"id":"x","type":"exclusive","label":"X"},$end""",
            """{"from":"a","to":"x"},{"from":"x","to":"a","condition":"${'$'}{a.result} == \"again\""},{"from":"x","to":"e","default":true}"""),
            "exactly one first step")
    }
    test("a condition that reads a step that doesn't exist") {
        invalid(flow("""{"id":"x","type":"exclusive","label":"X"},$end,{"id":"e2","type":"end","label":"E2"}""",
            """{"from":"x","to":"e","default":true},{"from":"x","to":"e2","condition":"${'$'}{nope.result} == \"1\""}"""), "link x -> e2: condition reads step \"nope\"")
    }
    test("a condition that doesn't parse") {
        invalid(flow("""{"id":"x","type":"exclusive","label":"X"},$end,{"id":"e2","type":"end","label":"E2"}""",
            """{"from":"x","to":"e","default":true},{"from":"x","to":"e2","condition":"${'$'}{x.result} =="}"""), "link x -> e2: condition")
    }
    test("the canonical form leaves out empty fields") {
        (check(MORNING_CHECK) as Checked.Ok).canonical shouldNotContain "null"
    }
})
