package dev.sophi.artifacts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.nio.file.Files

class ArtifactStoreTest : FunSpec({
    fun store() = ArtifactStore(tempdir().toPath())

    test("create writes artifact.json and v0001.json") {
        val s = store()
        val meta = s.create(Kind.DIAGRAM, "Auth", "s1", "{\"a\":1}", Author.SOPHI)
        meta.latest shouldBe 1
        meta.id.matches(Regex("^art-[0-9a-f]{8}$")) shouldBe true
        s.latest(meta.id)!!.source shouldBe "{\"a\":1}"
        s.latest(meta.id)!!.by shouldBe Author.SOPHI
        Files.exists(s.root.resolve(meta.id).resolve("artifact.json")) shouldBe true
        Files.exists(s.root.resolve(meta.id).resolve("v0001.json")) shouldBe true
    }

    test("save on the newest base adds a version") {
        val s = store()
        val id = s.create(Kind.DECK, "D", null, "1", Author.SOPHI).id
        s.save(id, 1, "2", Author.SOPHI) shouldBe SaveResult.Saved(2)
        s.get(id)!!.latest shouldBe 2
    }

    test("save on an old base is refused") {
        val s = store()
        val id = s.create(Kind.DECK, "D", null, "1", Author.SOPHI).id
        s.save(id, 1, "2", Author.SOPHI)
        s.save(id, 1, "3", Author.SOPHI) shouldBe SaveResult.Conflict(2)
        s.latest(id)!!.n shouldBe 2
    }

    test("undo walks back through versions") {
        val s = store()
        val id = s.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        s.save(id, 1, "two", Author.SOPHI)
        s.save(id, 2, "three", Author.SOPHI)
        val v4 = s.undo(id)
        v4.n shouldBe 4
        v4.source shouldBe "two"
        v4.restoredFrom shouldBe 2
        v4.by shouldBe Author.YOU
        val v5 = s.undo(id)
        v5.n shouldBe 5
        v5.source shouldBe "one"
        v5.restoredFrom shouldBe 1
        shouldThrow<IllegalStateException> { s.undo(id) }.message shouldBe "nothing to undo"
    }

    test("undo of a single version throws") {
        val s = store()
        val id = s.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        shouldThrow<IllegalStateException> { s.undo(id) }.message shouldBe "nothing to undo"
    }

    test("list filters by session, newest first") {
        val s = store()
        val a = s.create(Kind.PAGE, "A", "s1", "a", Author.SOPHI).id
        Thread.sleep(5)
        val b = s.create(Kind.PAGE, "B", "s2", "b", Author.SOPHI).id
        Thread.sleep(5)
        val c = s.create(Kind.PAGE, "C", "s1", "c", Author.SOPHI).id
        s.list().map { it.id } shouldBe listOf(c, b, a)
        s.list("s1").map { it.id } shouldBe listOf(c, a)
        Thread.sleep(5)
        s.save(a, 1, "a2", Author.SOPHI)
        s.list("s1").map { it.id } shouldBe listOf(a, c)
    }

    test("remove deletes the folder") {
        val s = store()
        val id = s.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        s.save(id, 1, "two", Author.SOPHI)
        s.remove(id) shouldBe true
        Files.exists(s.root.resolve(id)) shouldBe false
        s.get(id) shouldBe null
        s.remove(id) shouldBe false
    }

    test("get of an unknown or malformed id is null") {
        val s = store()
        s.get("../x") shouldBe null
        s.get("art-00000000") shouldBe null
        s.latest("../x") shouldBe null
        s.remove("../x") shouldBe false
    }

    test("seen starts at 0 and never goes down") {
        val s = store()
        val id = s.create(Kind.PAGE, "P", null, "one", Author.SOPHI).id
        s.seen(id) shouldBe 0
        s.markSeen(id, 5)
        s.markSeen(id, 3)
        s.seen(id) shouldBe 5
        Files.readString(s.root.resolve(id).resolve("seen.json")) shouldBe "{\"n\":5}"
        s.seen("../x") shouldBe 0
    }
})
