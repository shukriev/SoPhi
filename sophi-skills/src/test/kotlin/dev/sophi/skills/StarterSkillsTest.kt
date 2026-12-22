package dev.sophi.skills

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank

class StarterSkillsTest : FunSpec({
    val catalogue = SkillCatalogue()

    test("ships 6 to 8 starter skills, each with a title, description and body") {
        catalogue.ids.size shouldBeInRange 6..8
        catalogue.entries().map { it.first } shouldBe catalogue.ids
        catalogue.entries().forEach { (_, skill) ->
            skill.metadata.title.shouldNotBeBlank()
            skill.metadata.description.shouldNotBeBlank()
            skill.body.shouldNotBeBlank()
        }
    }

    test("every starter skill passes the install scan and loads from the skills folder") {
        val dir = tempdir().toPath()
        catalogue.ids.forEach { id ->
            val src = tempdir().toPath().also { it.resolve("$id.md").toFile().writeText(catalogue.text(id)!!) }
            scanSkill(src).shouldBeEmpty()
            catalogue.install(dir, id) shouldBe CatalogueResult.INSTALLED
        }
        SkillRegistry.load(dir, tempdir().toPath()).all().map { it.first } shouldBe catalogue.ids.sorted()
    }
})
