package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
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
        out.last() shouldBe "No skill 'ghost' installed or in the catalogue. See: sophi skills list"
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

class SkillsMergedCommandTest : FunSpec({
    val catalogue = SkillCatalogue(listOf("alpha")) { "---\ntitle: ${it.uppercase()}\ndescription: about $it\n---\n\nbody of $it" }

    fun source(): java.nio.file.Path = tempdir().toPath().also {
        val d = it.resolve("gamma").also { p -> p.toFile().mkdirs() }
        d.resolve("SKILL.md").writeText("---\nname: gamma\ndescription: from outside\n---\n\nbody of gamma")
    }

    test("install tells a catalogue name from a path or a git URL") {
        isOutsideSource("meeting-notes") shouldBe false
        isOutsideSource("https://github.com/x/y#v1") shouldBe true
        isOutsideSource("git@github.com:x/y.git") shouldBe true
        isOutsideSource("file:///tmp/x") shouldBe true
        isOutsideSource("./skills") shouldBe true
        isOutsideSource("C:\\skills") shouldBe true
        isOutsideSource("~/skills") shouldBe true
    }

    test("install takes a path, a catalogue name, or both in one call") {
        val dir = tempdir().toPath()
        val out = mutableListOf<String>()
        val cmd = SkillsCatalogue(catalogue, dir) { out += it }
        cmd.install(listOf(source().toString(), "alpha"), force = false) shouldBe true
        (out.contains("Installed: gamma")) shouldBe true
        out.last() shouldContain "Installed alpha"
        dir.resolve("gamma.md").toFile().exists() shouldBe true
    }

    test("list, show and remove cover skills from outside the catalogue too") {
        val dir = tempdir().toPath()
        val src = source()
        val out = mutableListOf<String>()
        val cmd = SkillsCatalogue(catalogue, dir) { out += it }
        cmd.install(listOf(src.toString()), force = false)
        dir.resolve("mine.md").writeText("---\ntitle: Mine\ndescription: hand written\n---\n\nmy body")
        out.clear()
        cmd.list() shouldBe true
        out.single { it.startsWith("gamma") } shouldContain "[installed from $src]"
        out.single { it.startsWith("mine") } shouldContain "[your own]"
        out.clear()
        cmd.show("mine") shouldBe true
        out.joinToString("\n") shouldContain "my body"
        out.clear()
        cmd.remove(listOf("gamma"), force = false) shouldBe true
        out shouldContainExactly listOf("Removed gamma.")
        dir.resolve("gamma.md").toFile().exists() shouldBe false
        cmd.remove(listOf("mine"), force = true) shouldBe false
        out.last() shouldContain "leaves it alone"
        dir.resolve("mine.md").toFile().exists() shouldBe true
    }

    test("the old `sophi skill` still runs its subcommands and says it moved") {
        val noop = object : CliktCommand(name = "noop") { override fun run() = Unit }
        val result = SkillCommand().subcommands(noop).test("noop")
        result.statusCode shouldBe 0
        result.stderr shouldContain "sophi skills"
    }

    test("sophi skills has install, list, show, remove, review and verify; the old name is hidden") {
        val help = skillsCommand().test("--help").output
        listOf("install", "list", "show", "remove", "review", "verify").forEach { help shouldContain it }
        val root = SophiCli().subcommands(skillsCommand(), legacySkillCommand()).test("--help").output
        root.lines().any { it.trim().startsWith("skills ") } shouldBe true
        root.lines().any { it.trim().startsWith("skill ") } shouldBe false
    }
})
