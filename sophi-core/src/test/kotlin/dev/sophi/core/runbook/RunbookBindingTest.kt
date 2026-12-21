package dev.sophi.core.runbook

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class RunbookBindingTest : FunSpec({
    val users = """[{"name":"Quinn Tempest","email":"quinn.tempest@acme.test","id":"u-103"},
                {"name":"Quinn Temple","email":"quinn.temple@acme.test","id":"u-104"},{"name":"Sam","email":"sam@acme.com","id":"u-9","n":7}]"""
    fun args(vararg kv: Pair<String, String>): JsonObject = buildJsonObject { kv.forEach { (k, v) -> put(k, v) } }
    fun bind(a: JsonObject, params: Map<String, String> = emptyMap(), reads: Map<String, String> = mapOf("r1" to users)) =
        bindArgs(a, params, reads)

    test("one match fills the value") {
        bind(args("id" to "{{r1[name=name].id}}"), mapOf("name" to "Quinn Tempest"))["id"] shouldBe JsonPrimitive("u-103")
    }
    test("a near miss matches nothing and names the field and value") {
        shouldThrow<BindingFailure> { bind(args("id" to "{{r1[name=name].id}}"), mapOf("name" to "Quinn Tempes")) }
            .message shouldContain "name = Quinn Tempes"
    }
    test("a non-email input is case-sensitive") {
        shouldThrow<BindingFailure> { bind(args("id" to "{{r1[name=name].id}}"), mapOf("name" to "quinn tempest")) }
    }
    test("an email input ignores case") {
        bind(args("id" to "{{r1[email=user].id}}"), mapOf("user" to "Sam@Acme.com"))["id"] shouldBe JsonPrimitive("u-9")
    }
    test("two matches fail") {
        shouldThrow<BindingFailure> {
            bind(args("id" to "{{r1[name=q].id}}"), mapOf("q" to "Quinn Tempest"),
                mapOf("r1" to """[{"name":"Quinn Tempest","id":"a"},{"name":"Quinn Tempest","id":"b"}]"""))
        }.message shouldContain "2 matches"
    }
    test("a whole-value placeholder keeps its type, inside text it becomes text") {
        bind(args("n" to "{{r1[2].n}}", "msg" to "Offboarded {{user}} ({{r1[2].id}})"), mapOf("user" to "sam@acme.com")) shouldBe
            buildJsonObject { put("n", 7); put("msg", "Offboarded sam@acme.com (u-9)") }
    }
    test("missing key, index out of range and non-JSON results fail") {
        listOf("{{r1[0].nope}}", "{{r1[9].id}}").forEach { p -> shouldThrow<BindingFailure> { bind(args("x" to p)) } }
        shouldThrow<BindingFailure> { bind(args("x" to "{{r1.id}}"), reads = mapOf("r1" to "not json")) }
    }
    test("an input with quotes and braces is inserted once, escaped") {
        val v = "a\"b}"
        bind(args("name" to "{{user}}", "note" to "hi {{user}}"), mapOf("user" to v)).let {
            it.keys shouldBe setOf("name", "note")
            it["name"] shouldBe JsonPrimitive(v)
            it["note"] shouldBe JsonPrimitive("hi $v")
        }
    }
    test("a value with placeholder syntax stops the run") {
        shouldThrow<BindingFailure> { bind(args("name" to "{{user}}"), mapOf("user" to "{{r1.id}}")) }
            .message shouldContain "contains {{"
        shouldThrow<BindingFailure> { bind(args("x" to "{{r1[0].id}}"), reads = mapOf("r1" to """[{"id":"{{s1.id}}"}]""")) }
    }
    test("a filter in an sN ref is pinned to the input's value and filled at replay") {
        val bound = bind(args("id" to "{{s1.users[email=user].id}}"), mapOf("user" to "Sam@Acme.com"))
        bound["id"] shouldBe JsonPrimitive("{{s1.users[email=\"Sam@Acme.com\"].id}}")
        fillStepRefs(bound.toString(), mapOf(1 to """{"users":[{"email":"sam@acme.com","id":"u-9"},{"email":"x@y.z","id":"u-1"}]}""")) shouldBe
            """{"id":"u-9"}"""
        shouldThrow<BindingFailure> { bind(args("id" to "{{s1.users[email=nope].id}}")) }.message shouldContain "nope"
    }
    test("a pinned filter value with a quote, bracket and brace survives replay") {
        val v = "a\"]b}"
        val bound = bind(args("id" to "{{s1[name=q].id}}"), mapOf("q" to v))
        fillStepRefs(bound.toString(), mapOf(1 to """[{"name":"a\"]b}","id":"hit"}]""")) shouldBe """{"id":"hit"}"""
    }
    test("an unreadable placeholder fails") {
        shouldThrow<BindingFailure> { bind(args("x" to "{{r1.a.b c}}")) }.message shouldContain "can't read placeholder"
    }
    test("{{sN}} is left at bind time and filled at replay") {
        bind(args("user_id" to "{{s1.id}}"), reads = emptyMap())["user_id"] shouldBe JsonPrimitive("{{s1.id}}")
        fillStepRefs("""{"user_id":"{{s1.id}}","group":"eng"}""", mapOf(1 to """{"id":"u-106"}""")) shouldBe
            """{"user_id":"u-106","group":"eng"}"""
        shouldThrow<BindingFailure> { fillStepRefs("""{"user_id":"{{s1.id}}"}""", emptyMap()) }.message shouldBe "step 1 gave no id"
    }
    test("a step result that is not JSON gives the same failure as a missing one") {
        shouldThrow<BindingFailure> { fillStepRefs("""{"user_id":"{{s1.id}}"}""", mapOf(1 to "created")) }.message shouldBe "step 1 gave no id"
    }
})
