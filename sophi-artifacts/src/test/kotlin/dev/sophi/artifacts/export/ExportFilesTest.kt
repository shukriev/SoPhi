package dev.sophi.artifacts.export

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

class ExportFilesTest : FunSpec({
    test("Downloads on macOS") {
        downloadsDir("Mac OS X", "/Users/me") { null } shouldBe Path.of("/Users/me", "Downloads")
    }
    test("Downloads on Linux, or XDG_DOWNLOAD_DIR when set") {
        downloadsDir("Linux", "/home/me") { null } shouldBe Path.of("/home/me", "Downloads")
        downloadsDir("Linux", "/home/me") { if (it == "XDG_DOWNLOAD_DIR") "/home/me/Fetched" else null } shouldBe Path.of("/home/me/Fetched")
    }
    test("Downloads on Windows is under USERPROFILE") {
        downloadsDir("Windows 11", "C:\\ignored") { if (it == "USERPROFILE") "C:\\Users\\me" else null } shouldBe Path.of("C:\\Users\\me", "Downloads")
        downloadsDir("Windows 11", "C:\\Users\\me") { null } shouldBe Path.of("C:\\Users\\me", "Downloads")
    }

    test("a title becomes a safe file name") {
        fileBase("Auth: flow/v2", "art-1") shouldBe "Auth flow v2"
        fileBase("  ..\\..  ", "art-1") shouldBe "art-1"
        fileBase("x".repeat(300), "art-1").length shouldBe 100
    }

    test("a free name adds (2), (3)") {
        val dir = tempdir().toPath()
        freeFile(dir, "Deck", "pptx") shouldBe dir.resolve("Deck.pptx")
        Files.writeString(dir.resolve("Deck.pptx"), "")
        freeFile(dir, "Deck", "pptx") shouldBe dir.resolve("Deck (2).pptx")
        Files.writeString(dir.resolve("Deck (2).pptx"), "")
        freeFile(dir, "Deck", "pptx") shouldBe dir.resolve("Deck (3).pptx")
    }
})
