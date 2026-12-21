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
    fun check(s: String) = Kinds.check(Kind.FLOW, Json.parseToJsonElement(s), isDiagram = { false })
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
    test("a condition on a link not from an exclusive gateway says to add one after it") {
        invalid(flow("$agent,$end", """{"from":"a","to":"e","condition":"\"a\" == \"a\""}"""),
            "link a -> e: only an exclusive step branches, and \"a\" is an agent step. Add an exclusive step after \"a\"")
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
    test("a deny list: only on agent steps, each with a tool") {
        check(flow("""{"id":"a","type":"agent","label":"A","goal":"g","deny":[{"tool":"bash","pattern":"git push*"}]},$end""", ae))
            .shouldBeInstanceOf<Checked.Ok>()
        invalid(flow("""{"id":"a","type":"tool","label":"A","tool":"bash","deny":[{"tool":"bash"}]},$end""", ae), "step \"a\": only agent steps take a deny list")
        invalid(flow("""{"id":"a","type":"agent","label":"A","goal":"g","deny":[{"tool":" "}]},$end""", ae), "step \"a\": a deny entry needs a tool")
    }
    test("retries over 3") { invalid(flow("""{"id":"a","type":"agent","label":"A","goal":"g","retries":4},$end""", ae), "step \"a\": retries") }
    test("onError to an unknown step") {
        invalid(flow("""{"id":"a","type":"agent","label":"A","goal":"g","onError":"zz"},$end""", ae), "step \"a\": onError \"zz\" names no step")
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

    // A gateway x -> e (default) | e2 (the condition under test).
    fun gate(condition: String) = flow("""$agent,{"id":"x","type":"exclusive","label":"X"},$end,{"id":"e2","type":"end","label":"E2"}""",
        """{"from":"a","to":"x"},{"from":"x","to":"e","default":true},{"from":"x","to":"e2","condition":${Json.encodeToString(kotlinx.serialization.json.JsonPrimitive(condition))}}""")
    fun problems(s: String) = (check(s) as Checked.Invalid).problems.joinToString("\n")

    test("a condition that doesn't parse lists the operators, quoting and a right example") {
        for (bad in listOf("${'$'}{a.result} is not null", "${'$'}{a.result} contains item", "${'$'}{a.result} == 'pass'",
            "${'$'}{a.result} = \"x\"", "${'$'}{a.result} does not contain \"x\"")) {
            val p = problems(gate(bad))
            p shouldContain "link x -> e2: condition"
            p shouldContain "== != < <= > >= contains matches and or not"
            p shouldContain "double quotes"
            p shouldContain "${'$'}{<step id>.result} or ${'$'}{<step id>.answer}"
            p shouldContain "e.g. ${'$'}{check.result} contains \"late\""
        }
    }
    test("the help after a bad condition comes once, however many are bad") {
        val p = problems(flow("""$agent,{"id":"x","type":"exclusive","label":"X"},$end,{"id":"e2","type":"end","label":"E2"},{"id":"e3","type":"end","label":"E3"}""",
            """{"from":"a","to":"x"},{"from":"x","to":"e","default":true},{"from":"x","to":"e2","condition":"is null"},{"from":"x","to":"e3","condition":"= 1"}"""))
        Regex("double quotes").findAll(p).count() shouldBe 1
    }
    test("single quotes, is null and does not get a pointed hint") {
        problems(gate("${'$'}{a.result} == 'pass'")) shouldContain "text goes in double quotes"
        problems(gate("${'$'}{a.result} is not null")) shouldContain "${'$'}{a.result} != \"\""
        problems(gate("${'$'}{a.result} does not contain \"x\"")) shouldContain "not (${'$'}{a.result} contains \"x\")"
    }
    test("a flow with no end step says to add one") {
        problems(flow(agent, "")) shouldContain "a flow needs at least one end step: add {\"id\":\"done\",\"type\":\"end\""
    }

    fun toolFlow(args: String) = flow("""$agent,{"id":"w","type":"tool","label":"Write","tool":"write_file","args":$args},$end""",
        """{"from":"a","to":"w"},{"from":"w","to":"e"}""")
    test("tool args may use an earlier step's result or answer") {
        check(toolFlow("""{"path":"out.txt","content":"${'$'}{a.result}","n":[{"x":"${'$'}{a.answer}"}]}""")).shouldBeInstanceOf<Checked.Ok>()
    }
    test("tool args reading a step that doesn't exist are refused, naming the steps") {
        problems(toolFlow("""{"content":"${'$'}{nope.result}"}""")) shouldContain
            "step \"w\": args use ${'$'}{nope.result}, but there is no step \"nope\" (steps: a, w, e)"
    }
    test("tool args naming a step without .result are refused, saying what to write") {
        problems(toolFlow("""{"content":["${'$'}{a}"]}""")) shouldContain "step \"w\": write ${'$'}{a.result} (or ${'$'}{a.answer}), not ${'$'}{a}"
    }
    test("other dollar braces in tool args (a shell variable) are left alone") {
        check(toolFlow("""{"command":"echo ${'$'}{HOME}"}""")).shouldBeInstanceOf<Checked.Ok>()
    }

    test("a condition written as step.<id> is told to use the step's own id") {
        problems(gate("${'$'}{step.a.answer} == \"yes\"")) shouldContain "(write ${'$'}{a.answer}: the step's own id, without \"step.\")"
    }
    test("a condition reading the exclusive step itself is refused, naming the step before it") {
        problems(gate("${'$'}{x.result} == \"yes\"")) shouldContain
            "link x -> e2: an exclusive step has no result of its own; read the step before it, e.g. ${'$'}{a.result}"
    }
    test("two first steps get the parallel hint; a link from a start that isn't a step says so") {
        val two = flow("""$agent,{"id":"b","type":"agent","label":"B","goal":"g"},$end""", """$ae,{"from":"b","to":"e"}""")
        problems(two) shouldContain "To start steps at the same time, make the first step {\"id\":\"both\",\"type\":\"parallel\"} with a link to each"
        problems(flow("$agent,$end", """{"from":"start","to":"a"},$ae""")) shouldContain
            "\"start\" is the flow's start, not a step: the first step is the one no link leads to"
    }
    test("tool args with a name no step fills are refused; upper-case shell variables are left alone") {
        problems(toolFlow("""{"path":"${'$'}{folder_path}"}""")) shouldContain
            "step \"w\": args use ${'$'}{folder_path}, which nothing fills in; use an earlier step's ${'$'}{<step id>.result} or ${'$'}{<step id>.answer} (steps: a, w, e)"
        check(toolFlow("""{"command":"echo ${'$'}{HOME} ${'$'}{MY_VAR}"}""")).shouldBeInstanceOf<Checked.Ok>()
    }

    test("a bare text in or/and is always true: refused, saying how to write the second test") {
        problems(gate("${'$'}{a.result} contains \"issue\" or \"vulnerability\"")) shouldContain
            "link x -> e2: \"vulnerability\" on its own is always true; write ${'$'}{a.result} contains \"vulnerability\""
        check(gate("${'$'}{a.result} contains \"issue\" or ${'$'}{a.result} contains \"bug\"")).shouldBeInstanceOf<Checked.Ok>()
    }
    test("the example flow in flow_create's help is valid") {
        check(FLOW_EXAMPLE).shouldBeInstanceOf<Checked.Ok>()
    }

    test("onError naming no step says exactly what step to add") {
        problems(flow("""{"id":"a","type":"agent","label":"A","goal":"g","onError":"tell"},$end""", ae)) shouldContain
            "step \"a\": onError \"tell\" names no step: add {\"id\":\"tell\",\"type\":\"user\",\"label\":\"Failed\",\"question\":\"A failed. Look at it?\",\"choices\":[\"ok\"]} with a link from it to an end step, or drop onError"
    }
    test("parser messages name a step id, not the word step") {
        problems(gate("${'$'}{run.exitCode} == 0")) shouldContain "must be ${'$'}{<step id>.result} or ${'$'}{<step id>.answer}"
        problems(gate("${'$'}{a.result} contains security")) shouldContain "use ${'$'}{<step id>.result} for a value"
    }
    test("flow_create says a loop is a link back to the earlier step") {
        FLOW_LOOP_RULE shouldContain "link back to that earlier step"
    }

    test("from the model, conditions on an agent step's links get an exclusive step put in; from a person, refused") {
        val e2 = """{"id":"e2","type":"end","label":"E2"}"""
        val src = flow("$agent,$end,$e2", """{"from":"a","to":"e2","condition":"${'$'}{a.result} contains \"x\""},$ae""")
        val fixed = Kinds.check(Kind.FLOW, Json.parseToJsonElement(src), isDiagram = { false }, toolNames = { emptyList() })
        fixed.shouldBeInstanceOf<Checked.Ok>()
        val f = Kinds.flow(fixed.canonical)
        f.steps.single { it.id == "a_if" }.type shouldBe "exclusive"
        f.links.filter { it.from == "a" }.map { it.to } shouldBe listOf("a_if")
        f.links.single { it.from == "a_if" && it.to == "e" }.default shouldBe true
        problems(src) shouldContain "only an exclusive step branches"
    }
    test("a plain step with two links out is refused, saying onError handles failure") {
        val e2 = """{"id":"e2","type":"end","label":"E2"}"""
        problems(flow("$agent,$end,$e2", """$ae,{"from":"a","to":"e2"}""")) shouldContain
            "step \"a\": an agent step goes on by one link (it has 2); to run steps at the same time use a parallel step, to branch an exclusive step; a failure goes to onError by itself"
    }
    test("an exclusive step with one link out says to add a default link") {
        problems(flow("$agent,{\"id\":\"x\",\"type\":\"exclusive\",\"label\":\"X\"},$end",
            """{"from":"a","to":"x"},{"from":"x","to":"e","condition":"${'$'}{a.result} contains \"y\""}""")) shouldContain
            "add a default link to where it goes otherwise, e.g. {\"from\":\"x\",\"to\":\"e\",\"default\":true}"
    }

    fun withTools(s: String, names: List<String>) = Kinds.check(Kind.FLOW, Json.parseToJsonElement(s), isDiagram = { false }, toolNames = { names })
    test("a tool the model names that doesn't exist is refused, with close matches") {
        val c = withTools(toolFlow("{}").replace("write_file", "write_files"), listOf("write_file", "read_file", "bash"))
        (c as Checked.Invalid).problems.joinToString() shouldContain "step \"w\": there is no tool \"write_files\" (close: write_file"
    }
    test("a tool with no close match says to use an agent step") {
        val c = withTools(toolFlow("{}").replace("write_file", "weather_forecast"), listOf("write_file", "bash"))
        (c as Checked.Invalid).problems.joinToString() shouldContain "there is no tool \"weather_forecast\"; use an agent step (goal) for it"
    }
    test("a tool that exists passes; without a tool list nothing is checked (a person editing)") {
        withTools(toolFlow("{}"), listOf("write_file")).shouldBeInstanceOf<Checked.Ok>()
        check(toolFlow("{}").replace("write_file", "weather_forecast")).shouldBeInstanceOf<Checked.Ok>()
    }
})
