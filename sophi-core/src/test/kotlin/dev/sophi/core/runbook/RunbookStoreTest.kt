package dev.sophi.core.runbook

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class RunbookStoreTest : FunSpec({
    test("a runbook round-trips through YAML with types kept") {
        val s = RunbookStore(tempdir().toPath())
        val rb = Runbook("offboard", version = 3, params = mapOf("user" to RunbookParam("Work email", pattern = ".+@.+")),
            reads = listOf(RunbookRead("r1", "okta__find_user", buildJsonObject { put("email", "{{user}}") })),
            steps = listOf(RunbookStep("github__remove_org_member",
                buildJsonObject { put("org", "1234"); put("limit", 3); put("user", "{{r1[email=user].login}}") }, optional = true)))
        val text = s.save(rb)
        text shouldContain "name: offboard"
        text shouldNotContain "{\""
        s.get("offboard") shouldBe rb
        s.text("offboard") shouldBe text
        s.get("offboard")!!.steps[0].args["org"] shouldBe JsonPrimitive("1234")
        s.get("offboard")!!.steps[0].args["limit"] shouldBe JsonPrimitive(3)
        rb.ref() shouldBe "offboard@3"
        text.indexOf("name:") shouldBe 0
        (text.indexOf("params:") < text.indexOf("reads:") && text.indexOf("reads:") < text.indexOf("steps:")) shouldBe true
    }
    test("hand-written flow-style YAML from the spec loads") {
        val dir = tempdir().toPath()
        dir.resolve("onboard.yaml").writeText(
            """
            name: onboard
            params: { name: {}, email: {}, group: { default: eng } }
            steps:
              - tool: idp__create_user
                args: { name: "{{name}}", email: "{{email}}" }
              - tool: idp__add_to_group
                args: { user_id: "{{s1.id}}", group: "{{group}}" }
            """.trimIndent())
        val rb = RunbookStore(dir).get("onboard")!!
        rb.steps[1].args["user_id"] shouldBe JsonPrimitive("{{s1.id}}")
        rb.params["group"]!!.default shouldBe "eng"
        RunbookStore(dir).list().map { it.name } shouldBe listOf("onboard")
    }
    test("a broken file names itself; list skips it") {
        val dir = tempdir().toPath(); dir.resolve("bad.yaml").writeText("name: bad\nsteps: [\n")
        shouldThrow<IllegalArgumentException> { RunbookStore(dir).get("bad") }.message shouldContain "bad.yaml"
        RunbookStore(dir).list() shouldBe emptyList()
    }
    test("a typo'd key is an error, not ignored") {
        val dir = tempdir().toPath(); dir.resolve("t.yaml").writeText("name: t\nstpes: []\nsteps: []\n")
        shouldThrow<IllegalArgumentException> { RunbookStore(dir).get("t") }.message shouldContain "t.yaml"
    }
    test("names that are paths or not [a-z0-9-]+ are refused") {
        val outer = tempdir().toPath(); val dir = outer.resolve("rb")
        val victim = outer.resolve("x.yaml"); victim.writeText("name: x\nsteps: []\n")
        listOf("../x", "../plans/x", "Offboard", "a/b", "").forEach { n ->
            shouldThrow<IllegalArgumentException> { RunbookStore(dir).get(n) }
            shouldThrow<IllegalArgumentException> { RunbookStore(dir).remove(n) }
            shouldThrow<IllegalArgumentException> { RunbookStore(dir).writeText(n, "name: x\nsteps: []\n") }
        }
        victim.readText() shouldBe "name: x\nsteps: []\n"
    }
    test("remove deletes the file only") {
        val dir = tempdir().toPath(); val s = RunbookStore(dir)
        s.save(Runbook("x", steps = emptyList())); s.save(Runbook("other", steps = emptyList()))
        s.remove("x") shouldBe true
        s.get("other")!!.name shouldBe "other"
        s.get("x") shouldBe null
        s.remove("x") shouldBe false
        dir.exists() shouldBe true
    }
    test("writeText stores raw text; missing name gives null") {
        val s = RunbookStore(tempdir().toPath())
        s.text("nope") shouldBe null
        s.writeText("y", "name: y\nsteps: []\n")
        s.get("y")!!.name shouldBe "y"
    }
    test("a file whose name differs from its file name is refused and skipped by list") {
        val dir = tempdir().toPath(); dir.resolve("a.yaml").writeText("name: b\nsteps: []\n")
        shouldThrow<IllegalArgumentException> { RunbookStore(dir).get("a") }.message shouldContain "a.yaml"
        RunbookStore(dir).list() shouldBe emptyList()
    }
    test("a non-UTF-8 file names itself") {
        val dir = tempdir().toPath()
        dir.resolve("u.yaml").writeBytes("name: u\nsteps: []\ndescription: ".toByteArray() + byteArrayOf(0xff.toByte(), 0xfe.toByte()))
        shouldThrow<IllegalArgumentException> { RunbookStore(dir).get("u") }.message shouldContain "u.yaml"
    }
    test("writeText refuses text that get would reject, and leaves the old file and no temp") {
        val dir = tempdir().toPath(); val s = RunbookStore(dir)
        s.writeText("y", "name: y\nsteps: []\n")
        shouldThrow<IllegalArgumentException> { s.writeText("y", "name: y\nsteps: [\n") }.message shouldContain "y.yaml"
        shouldThrow<IllegalArgumentException> { s.writeText("y", "name: z\nsteps: []\n") }
        s.text("y") shouldBe "name: y\nsteps: []\n"
        dir.listDirectoryEntries().map { it.fileName.toString() } shouldBe listOf("y.yaml")
    }
})
