package dev.sophi.cli

import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.testing.test
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Author
import dev.sophi.artifacts.Kind
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldMatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

class ArtifactsCommandTest : FunSpec({
    fun cmd() = ArtifactsCommand().subcommands(
        ArtifactsListCommand(), ArtifactsOpenCommand(), ArtifactsUndoCommand(), ArtifactsRemoveCommand(),
    )

    test("list with nothing stored") {
        val root = tempdir()
        cmd().test("list --root \"$root\"").output shouldBe "No artifacts yet.\n"
    }

    test("list prints one line per artifact, filtered by session and kind") {
        val store = ArtifactStore(tempdir().toPath())
        val a = store.create(Kind.DIAGRAM, "Auth flow", "s1", "{}", Author.SOPHI)
        Thread.sleep(5)
        store.create(Kind.DECK, "Pitch", "s2", "{}", Author.SOPHI)
        val all = cmd().test("list --root \"${store.root}\"").output.trim().lines()
        all.size shouldBe 2
        all[1] shouldMatch Regex("""${a.id}  diagram  v1  \d{4}-\d\d-\d\d \d\d:\d\d  Auth flow""")
        cmd().test("list --root \"${store.root}\" --session s1").output.trim().lines().single() shouldMatch Regex(".*Auth flow")
        cmd().test("list --root \"${store.root}\" --kind deck").output.trim().lines().single() shouldMatch Regex(".*Pitch")
        Json.parseToJsonElement(cmd().test("list --root \"${store.root}\" --json --kind diagram").output).jsonArray.size shouldBe 1
    }

    test("list --json with nothing stored is an empty array") {
        cmd().test("list --root \"${tempdir()}\" --json").output.trim() shouldBe "[]"
    }

    test("undo restores the previous version") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        store.save(id, 1, "two", Author.SOPHI)
        val r = cmd().test("undo --root \"${store.root}\" $id")
        r.output shouldBe "$id restored to version 1 (now v3)\n"
        r.statusCode shouldBe 0
        store.latest(id)!!.source shouldBe "one"
    }

    test("undo with nothing to undo exits 1") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        val r = cmd().test("undo --root \"${store.root}\" $id")
        r.output shouldBe "Nothing to undo for $id.\n"
        r.statusCode shouldBe 1
        cmd().test("undo --root \"${store.root}\" art-00000000").statusCode shouldBe 1
    }

    test("rm removes, and an unknown id exits 1") {
        val store = ArtifactStore(tempdir().toPath())
        val id = store.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        cmd().test("rm --root \"${store.root}\" $id").let { it.output shouldBe "Removed $id.\n"; it.statusCode shouldBe 0 }
        cmd().test("rm --root \"${store.root}\" $id").let { it.output shouldBe "No artifact $id.\n"; it.statusCode shouldBe 1 }
    }

    test("open of an unknown id exits 1") {
        val r = cmd().test("open --root \"${tempdir()}\" art-00000000")
        r.output shouldBe "No artifact art-00000000.\n"
        r.statusCode shouldBe 1
    }
})
