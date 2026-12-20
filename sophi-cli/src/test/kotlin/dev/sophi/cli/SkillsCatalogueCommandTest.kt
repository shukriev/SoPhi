package dev.sophi.cli

import dev.sophi.skills.SkillCatalogue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.io.path.writeText

class SkillsCatalogueCommandTest : FunSpec({
    val catalogue = SkillCatalogue(listOf("alpha", "beta")) { "---\ntitle: ${it.uppercase()}\ndescription: about $it\n---\n\nbody of $it" }


    test("list shows every entry with its install state") {
        val dir = tempdir().toPath()
        val out = mutableListOf<String>()
        val cmd = SkillsCatalogue(catalogue, dir) { out += it }
        cmd.install(listOf("alpha"), force = false)
        out.clear()
        cmd.list() shouldBe true
        out[0] shouldContain "alpha"
        out[0] shouldContain "ALPHA"
        out[0] shouldContain "about alpha"
        out[0] shouldContain "[installed]"
        out[1] shouldContain "beta"
        (out[1].contains("[installed]")) shouldBe false
    }

    test("show prints the skill text; an unknown id fails") {
        val out = mutableListOf<String>()
        val cmd = SkillsCatalogue(catalogue, tempdir().toPath()) { out += it }
        cmd.show("beta") shouldBe true
        out.joinToString("\n") shouldContain "body of beta"
        cmd.show("ghost") shouldBe false
        out.last() shouldBe "No skill 'ghost' in the catalogue. See: sophi skills list"
    }

    test("install refuses to overwrite an edit without --force and says how") {
        val dir = tempdir().toPath()
        val out = mutableListOf<String>()
        val cmd = SkillsCatalogue(catalogue, dir) { out += it }
        cmd.install(listOf("alpha"), force = false) shouldBe true
        out.last() shouldContain "Installed alpha"
        dir.resolve("alpha.md").writeText("mine")
        cmd.install(listOf("alpha"), force = false) shouldBe false
        out.last() shouldContain "--force"
        cmd.list()
        out.last { "alpha" in it } shouldContain "[edited]"
        cmd.install(listOf("alpha"), force = true) shouldBe true
    }

    test("remove only removes catalogue skills") {
        val dir = tempdir().toPath()
        val out = mutableListOf<String>()
        val cmd = SkillsCatalogue(catalogue, dir) { out += it }
        dir.resolve("beta.md").writeText("hand written")
        cmd.remove(listOf("beta"), force = true) shouldBe false
        out.last() shouldContain "leaves it alone"
        cmd.install(listOf("alpha"), force = false)
        out.clear()
        cmd.remove(listOf("alpha"), force = false) shouldBe true
        out shouldContainExactly listOf("Removed alpha.")
    }
})
