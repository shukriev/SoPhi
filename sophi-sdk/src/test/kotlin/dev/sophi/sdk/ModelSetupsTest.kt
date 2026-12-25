package dev.sophi.sdk

import dev.sophi.core.credentials.CredentialStore
import dev.sophi.core.credentials.LOCAL_ACTOR
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.TestScope
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.engine.spec.tempdir
import java.nio.file.Files
import java.nio.file.Path

private class MemoryCredentials : CredentialStore {
    val map = mutableMapOf<String, String>()
    override fun get(name: String, actor: String) = map[if (actor == LOCAL_ACTOR) name else "$actor/$name"]
    override fun set(name: String, value: String, actor: String) { map[name] = value }
    override fun remove(name: String, actor: String) { map.remove(name) }
    override fun names(actor: String) = map.keys.sorted()
}

@OptIn(ExperimentalSophiApi::class)
class ModelSetupsTest : FunSpec({
    fun store(dir: Path, creds: CredentialStore?, warnings: MutableList<String> = mutableListOf()) =
        ModelSetups(dir.resolve("setups.json"), creds) { warnings += it }
    val work = ModelSetup("work", "openai-compat", "https://x.example/v1", "m1")

    test("round trip keeps the token out of the file") {
        val dir = tempdir().toPath(); val creds = MemoryCredentials(); val s = store(dir, creds)
        s.save(work, "tok-123456")
        s.list() shouldBe listOf(work.copy(hasToken = true))
        s.get("work")!!.model shouldBe "m1"
        s.token("work") shouldBe "tok-123456"
        s.file.toFile().readText() shouldNotContain "tok-123456"
    }

    test("a token read or saved joins the mask, so it can't show in output") {
        val dir = tempdir().toPath(); val creds = MemoryCredentials().apply { map["home"] = "tok-home-7890" }
        val mask = dev.sophi.core.credentials.SecretMask()
        val s = ModelSetups(dir.resolve("setups.json"), creds, mask) {}
        s.save(work, "tok-123456")
        s.token("home")
        mask.mask("keys tok-123456 and tok-home-7890") shouldBe "keys [REDACTED:secret] and [REDACTED:secret]"
    }

    test("saving again under a name replaces it and a null token clears the stored one") {
        val dir = tempdir().toPath(); val creds = MemoryCredentials(); val s = store(dir, creds)
        s.save(work, "tok-123456"); s.save(work.copy(model = "m2"), null)
        s.list() shouldHaveSize 1
        s.get("work")!!.hasToken shouldBe false
        s.token("work") shouldBe null
    }

    test("remove deletes the entry and the credential") {
        val dir = tempdir().toPath(); val creds = MemoryCredentials(); val s = store(dir, creds)
        s.save(work, "tok-123456"); s.remove("work")
        s.list() shouldBe emptyList()
        creds.map shouldBe emptyMap()
    }

    test("setModel changes only the model") {
        val dir = tempdir().toPath(); val s = store(dir, MemoryCredentials())
        s.save(work, "tok-123456"); s.setModel("work", "m9")
        s.get("work") shouldBe work.copy(model = "m9", hasToken = true)
    }

    test("names") {
        setupNameProblem("Work") shouldNotBe null
        setupNameProblem("") shouldNotBe null
        setupNameProblem("a".repeat(33)) shouldNotBe null
        setupNameProblem("work-2") shouldBe null
        shouldThrow<IllegalArgumentException> { store(tempdir().toPath(), null).save(work.copy(name = "Bad"), null) }
    }

    test("a token with no secret store throws") {
        shouldThrow<IllegalStateException> { store(tempdir().toPath(), null).save(work, "t") }
    }

    test("broken JSON: empty list, one warning, no save, file untouched") {
        val dir = tempdir().toPath(); val warnings = mutableListOf<String>(); val s = store(dir, MemoryCredentials(), warnings)
        Files.writeString(s.file, "{ nope")
        s.list() shouldBe emptyList()
        s.list()
        warnings shouldHaveSize 1
        warnings[0] shouldContain s.file.toString()
        s.cannotSave() shouldNotBe null
        shouldThrow<IllegalStateException> { s.save(work, null) }.message shouldBe s.cannotSave()
        Files.readString(s.file) shouldBe "{ nope"
    }

    test("a failed file write removes the token again") {
        if (System.getProperty("os.name").startsWith("Windows")) return@test
        val dir = tempdir().toPath(); val creds = MemoryCredentials(); val s = store(dir, creds)
        dir.toFile().setWritable(false)
        try {
            if (dir.toFile().canWrite()) return@test // running as root
            shouldThrow<Exception> { s.save(work, "tok-123456") }
            creds.map shouldBe emptyMap()
        } finally { dir.toFile().setWritable(true) }
    }

    test("a failed write keeps the existing token") {
        if (System.getProperty("os.name").startsWith("Windows")) return@test
        val dir = tempdir().toPath(); val creds = MemoryCredentials(); val s = store(dir, creds)
        s.save(work, "old")
        dir.toFile().setWritable(false)
        try {
            if (dir.toFile().canWrite()) return@test // running as root
            shouldThrow<Exception> { s.save(work, "new") }
            s.token("work") shouldBe "old"
            shouldThrow<Exception> { s.save(work, null) }
            s.token("work") shouldBe "old"
        } finally { dir.toFile().setWritable(true) }
    }
})
