package dev.sophi.cli

import dev.sophi.artifacts.ArtifactMeta
import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Kind
import dev.sophi.core.tools.Desktop
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking

private class FakeDesktop(override val canOpen: Boolean, private val fail: Boolean = false) : Desktop {
    val opened = mutableListOf<String>()
    override val canNotify = false
    override val canClipboard = false
    override suspend fun notify(title: String, message: String) = Unit
    override suspend fun clipboardRead() = ""
    override suspend fun clipboardWrite(text: String) = Unit
    override suspend fun open(target: String) {
        opened += target
        if (fail) throw IllegalStateException("xdg-open exited with code 3")
    }
}

class ArtifactCardTest : FunSpec({
    val meta = ArtifactMeta("art-0000abcd", Kind.DIAGRAM, "Auth flow", "s1", 0, 0, 1)
    val url = "http://127.0.0.1:5/a/art-0000abcd?t=tok"

    test("card text") {
        artifactCard(meta, url, created = true) shouldBe "◆ Diagram “Auth flow” (v1) → $url"
        artifactCard(meta.copy(latest = 3), url, created = false) shouldBe "◆ Diagram “Auth flow” updated (v3)"
    }

    fun listener(desktop: Desktop, autoOpen: Boolean, lines: MutableList<String>) =
        CliArtifactListener(ArtifactStore(tempdir().toPath()), autoOpen, desktop, { lines += it }, serverUrl = { url })

    test("opens the browser on create") {
        val lines = mutableListOf<String>()
        val d = FakeDesktop(canOpen = true)
        runBlocking { listener(d, true, lines).shown(meta, true) }
        d.opened shouldBe listOf(url)
        lines shouldBe listOf("◆ Diagram “Auth flow” (v1) → $url")
    }

    test("prints the link when the computer can't open one") {
        val lines = mutableListOf<String>()
        runBlocking { listener(FakeDesktop(canOpen = false), true, lines).shown(meta, true) }
        lines shouldBe listOf("◆ Diagram “Auth flow” (v1) → $url", "Open it in a browser: $url")
    }

    test("prints the link when opening fails, without throwing") {
        val lines = mutableListOf<String>()
        runBlocking { listener(FakeDesktop(canOpen = true, fail = true), true, lines).shown(meta, true) }
        lines.last() shouldBe "Open it in a browser: $url"
    }

    test("never opens with auto-open off, and an update only prints the card") {
        val lines = mutableListOf<String>()
        val d = FakeDesktop(canOpen = true)
        val l = listener(d, false, lines)
        runBlocking { l.shown(meta, true); l.shown(meta.copy(latest = 2), false) }
        d.opened shouldBe emptyList()
        lines shouldBe listOf("◆ Diagram “Auth flow” (v1) → $url", "◆ Diagram “Auth flow” updated (v2)")
    }

    test("a viewer that can't start is reported, not thrown") {
        val lines = mutableListOf<String>()
        val l = CliArtifactListener(ArtifactStore(tempdir().toPath()), true, FakeDesktop(true), { lines += it },
            serverUrl = { throw java.io.IOException("no ports") })
        runBlocking { l.shown(meta, true) }
        lines shouldBe listOf("◆ Diagram “Auth flow” (v1). The viewer couldn't start: no ports")
    }
})
