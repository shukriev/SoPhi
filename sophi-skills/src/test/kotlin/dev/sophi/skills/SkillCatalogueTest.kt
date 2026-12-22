package dev.sophi.skills

import dev.sophi.skills.CatalogueResult.*
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class SkillCatalogueTest : FunSpec({
    var content = "---\ntitle: Alpha\ndescription: d\n---\n\nv1"
    val catalogue = SkillCatalogue(listOf("alpha")) { id -> if (id == "alpha") content else null }
    beforeEach { content = "---\ntitle: Alpha\ndescription: d\n---\n\nv1" }

    test("install writes the skill and a second install is a no-op") {
        val dir = tempdir().toPath()
        catalogue.install(dir, "alpha") shouldBe INSTALLED
        dir.resolve("alpha.md").readText() shouldBe content
        catalogue.status(dir, "alpha") shouldBe INSTALLED
        catalogue.install(dir, "alpha") shouldBe ALREADY_INSTALLED
    }

    test("an unedited install is updated when the catalogue changes") {
        val dir = tempdir().toPath()
        catalogue.install(dir, "alpha")
        content += "\nv2"
        catalogue.install(dir, "alpha") shouldBe UPDATED
        dir.resolve("alpha.md").readText() shouldBe content
    }

    test("an edited skill is never overwritten without force") {
        val dir = tempdir().toPath()
        catalogue.install(dir, "alpha")
        dir.resolve("alpha.md").writeText("my own edit")
        catalogue.status(dir, "alpha") shouldBe EDITED
        catalogue.install(dir, "alpha") shouldBe EDITED
        dir.resolve("alpha.md").readText() shouldBe "my own edit"
        catalogue.install(dir, "alpha", force = true) shouldBe INSTALLED
        dir.resolve("alpha.md").readText() shouldBe content
    }

    test("a skill the catalogue did not install is not ours; force replaces it and drops its pin") {
        val dir = tempdir().toPath()
        dir.resolve("alpha.md").writeText("hand written")
        SkillLock.write(dir, mapOf("alpha" to SkillPin("https://x", null, "abc")))
        catalogue.status(dir, "alpha") shouldBe NOT_OURS
        catalogue.install(dir, "alpha") shouldBe NOT_OURS
        dir.resolve("alpha.md").readText() shouldBe "hand written"
        catalogue.install(dir, "alpha", force = true) shouldBe INSTALLED
        SkillLock.read(dir).containsKey("alpha") shouldBe false
        SkillRegistry.load(dir, tempdir().toPath()).get("alpha")!!.body shouldBe "v1"
    }

    test("an edited catalogue skill still loads in the registry") {
        val dir = tempdir().toPath()
        catalogue.install(dir, "alpha")
        dir.resolve("alpha.md").writeText("---\ntitle: Alpha\n---\n\nmine")
        SkillRegistry.load(dir, tempdir().toPath()).get("alpha")!!.body shouldBe "mine"
    }

    test("remove deletes ours, needs force when edited, never touches a foreign skill") {
        val dir = tempdir().toPath()
        catalogue.remove(dir, "alpha") shouldBe NOT_INSTALLED
        catalogue.install(dir, "alpha")
        catalogue.remove(dir, "alpha") shouldBe REMOVED
        dir.resolve("alpha.md").exists() shouldBe false
        catalogue.status(dir, "alpha") shouldBe NOT_INSTALLED

        catalogue.install(dir, "alpha")
        dir.resolve("alpha.md").writeText("edit")
        catalogue.remove(dir, "alpha") shouldBe EDITED
        catalogue.remove(dir, "alpha", force = true) shouldBe REMOVED

        dir.resolve("alpha.md").writeText("hand written")
        catalogue.remove(dir, "alpha", force = true) shouldBe NOT_OURS
        dir.resolve("alpha.md").exists() shouldBe true
    }

    test("unknown ids are not found") {
        val dir = tempdir().toPath()
        catalogue.text("ghost") shouldBe null
        catalogue.install(dir, "ghost") shouldBe NOT_FOUND
        catalogue.remove(dir, "ghost") shouldBe NOT_FOUND
    }
})
