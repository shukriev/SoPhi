package dev.sophi.cli

import dev.sophi.versioning.ArtifactType
import dev.sophi.versioning.ProducedBy
import dev.sophi.versioning.VersionStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlin.io.path.createTempDirectory

class VersionsCommandTest : FunSpec({
    test("list reports 'no versions' for an artifact with no recorded history") {
        val home = createTempDirectory("versions-cli-test")
        val lines = mutableListOf<String>()

        VersionsList(VersionStore(home), ArtifactType.SKILL, "greet") { lines.add(it) }.run()

        lines shouldHaveSize 1
        lines.first() shouldContain "No versions"
    }

    test("list prints every version newest first, with its producedBy") {
        val home = createTempDirectory("versions-cli-test")
        val store = VersionStore(home)
        val v1 = store.record(ArtifactType.SKILL, "greet", "v1", ProducedBy.HUMAN)
        val v2 = store.record(ArtifactType.SKILL, "greet", "v2", ProducedBy.WRITE_SKILL_TOOL)
        val lines = mutableListOf<String>()

        VersionsList(store, ArtifactType.SKILL, "greet") { lines.add(it) }.run()

        lines shouldHaveSize 2
        lines[0] shouldContain v2.id
        lines[0] shouldContain "WRITE_SKILL_TOOL"
        lines[1] shouldContain v1.id
    }

    test("revert restores the target version's content as a new version and reports success") {
        val home = createTempDirectory("versions-cli-test")
        val store = VersionStore(home)
        val original = store.record(ArtifactType.SKILL, "greet", "original content", ProducedBy.HUMAN)
        store.record(ArtifactType.SKILL, "greet", "broken content", ProducedBy.WRITE_SKILL_TOOL)
        val lines = mutableListOf<String>()

        VersionsRevert(store, ArtifactType.SKILL, "greet", original.id) { lines.add(it) }.run()

        store.history(ArtifactType.SKILL, "greet") shouldHaveSize 3
        lines.first() shouldContain "reverted"
    }

    test("show prints a specific version's content and metadata") {
        val home = createTempDirectory("versions-cli-test")
        val store = VersionStore(home)
        val v1 = store.record(ArtifactType.SKILL, "greet", "the actual content", ProducedBy.HUMAN)
        val lines = mutableListOf<String>()

        VersionsShow(store, v1.id) { lines.add(it) }.run()

        lines.joinToString("\n") shouldContain "the actual content"
        lines.joinToString("\n") shouldContain "HUMAN"
    }

    test("show reports failure for an unknown version id") {
        val home = createTempDirectory("versions-cli-test")
        val lines = mutableListOf<String>()

        VersionsShow(VersionStore(home), "does-not-exist") { lines.add(it) }.run()

        lines.first() shouldContain "No version found"
    }

    test("revert reports failure for an unknown version id") {
        val home = createTempDirectory("versions-cli-test")
        val lines = mutableListOf<String>()

        VersionsRevert(VersionStore(home), ArtifactType.SKILL, "greet", "does-not-exist") { lines.add(it) }.run()

        lines.first() shouldContain "No version found"
    }

    test("revert runbook writes that version's YAML back through the store; one that no longer parses is refused and not recorded") {
        val home = createTempDirectory("versions-cli-test")
        val dir = home.resolve(".sophi/runbooks")
        val store = VersionStore(dir.resolve(".versions"))
        val good = "name: offboard\nsteps:\n  - tool: idp__disable_user\n    args: {}\n"
        val v1 = store.record(ArtifactType.RUNBOOK, "offboard", good, ProducedBy.HUMAN)
        val bad = store.record(ArtifactType.RUNBOOK, "offboard", "name: offboard\nstpes: []\n", ProducedBy.HUMAN)
        store.record(ArtifactType.RUNBOOK, "offboard", good.replace("idp__disable_user", "idp__other"), ProducedBy.HUMAN)
        val hook = runbookRevertHook(home, store)
        val lines = mutableListOf<String>()
        VersionsRevert(store, ArtifactType.RUNBOOK, "offboard", v1.id, onReverted = hook) { lines.add(it) }.run()
        java.nio.file.Files.readString(dir.resolve("offboard.yaml")) shouldBe good
        store.history(ArtifactType.RUNBOOK, "offboard") shouldHaveSize 4
        VersionsRevert(store, ArtifactType.RUNBOOK, "offboard", bad.id, onReverted = hook) { lines.add(it) }.run()
        lines.last() shouldContain "offboard.yaml"
        store.history(ArtifactType.RUNBOOK, "offboard") shouldHaveSize 4
        java.nio.file.Files.readString(dir.resolve("offboard.yaml")) shouldBe good
    }

    test("a hand edit that was never recorded survives a revert, as an edited-by-hand version") {
        val home = createTempDirectory("versions-cli-test")
        val dir = home.resolve(".sophi/runbooks")
        val store = VersionStore(dir.resolve(".versions"))
        val v1 = store.record(ArtifactType.RUNBOOK, "offboard", "name: offboard\nsteps:\n  - tool: a__b\n    args: {}\n", ProducedBy.HUMAN)
        store.record(ArtifactType.RUNBOOK, "offboard", "name: offboard\nsteps:\n  - tool: a__c\n    args: {}\n", ProducedBy.HUMAN)
        val edited = "name: offboard\n# mine\nsteps:\n  - tool: a__d\n    args: {}\n"
        java.nio.file.Files.createDirectories(dir); java.nio.file.Files.writeString(dir.resolve("offboard.yaml"), edited)
        VersionsRevert(store, ArtifactType.RUNBOOK, "offboard", v1.id, onReverted = revertHookFor(ArtifactType.RUNBOOK, home, store)) {}.run()
        val history = store.history(ArtifactType.RUNBOOK, "offboard")
        history.map { it.content } shouldContain edited
        history.single { it.content == edited }.note shouldBe "edited by hand"
        java.nio.file.Files.readString(dir.resolve("offboard.yaml")) shouldBe v1.content
    }

    test("an IO failure while writing back is a one-line refusal, nothing recorded") {
        val store = VersionStore(createTempDirectory("versions-cli-test"))
        val v = store.record(ArtifactType.RUNBOOK, "offboard", "x", ProducedBy.HUMAN)
        val lines = mutableListOf<String>()
        VersionsRevert(store, ArtifactType.RUNBOOK, "offboard", v.id, onReverted = { throw java.io.IOException("disk full") }) { lines.add(it) }.run()
        lines.single() shouldContain "disk full"
        store.history(ArtifactType.RUNBOOK, "offboard") shouldHaveSize 1
    }

    test("the revert command picks the runbook write-back for RUNBOOK and none for the others") {
        val home = createTempDirectory("versions-cli-test")
        val old = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        try {
            val good = "name: offboard\nsteps:\n  - tool: a__b\n    args: {}\n"
            val v = VersionStore(home.resolve(".sophi/runbooks/.versions")).use { it.record(ArtifactType.RUNBOOK, "offboard", good, ProducedBy.HUMAN) }
            VersionsRevertCommand().parse(listOf("RUNBOOK", "offboard", v.id))
            java.nio.file.Files.readString(home.resolve(".sophi/runbooks/offboard.yaml")) shouldBe good
            val s = VersionStore(home.resolve(".sophi/skills/.versions")).use { it.record(ArtifactType.SKILL, "greet", "hi", ProducedBy.HUMAN) }
            VersionsRevertCommand().parse(listOf("SKILL", "greet", s.id))
            java.nio.file.Files.exists(home.resolve(".sophi/runbooks/greet.yaml")) shouldBe false
        } finally { System.setProperty("user.home", old) }
    }

    test("when recording fails after the write-back, one line says the file was put back") {
        val real = VersionStore(createTempDirectory("versions-cli-test"))
        val v = real.record(ArtifactType.RUNBOOK, "offboard", "x", ProducedBy.HUMAN)
        val store = io.mockk.mockk<VersionStore>()
        io.mockk.every { store.get(v.id) } returns v
        io.mockk.every { store.revert(any(), any(), any()) } throws IllegalStateException("db locked")
        var hookRan = false
        val lines = mutableListOf<String>()
        VersionsRevert(store, ArtifactType.RUNBOOK, "offboard", v.id, onReverted = { hookRan = true }) { lines.add(it) }.run()
        hookRan shouldBe true
        lines.single() shouldContain "was put back, but recording the new version failed: db locked"
    }

    test("a cancellation in the write-back is not swallowed") {
        val real = VersionStore(createTempDirectory("versions-cli-test"))
        val v = real.record(ArtifactType.RUNBOOK, "offboard", "x", ProducedBy.HUMAN)
        io.kotest.assertions.throwables.shouldThrow<kotlinx.coroutines.CancellationException> {
            VersionsRevert(real, ArtifactType.RUNBOOK, "offboard", v.id, onReverted = { throw kotlinx.coroutines.CancellationException("stop") }) {}.run()
        }
    }
})
