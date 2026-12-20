package dev.sophi.artifacts.server

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class OwnerOnlyTest : FunSpec({
    val posixFs = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

    // macOS and Linux: the token file is 0600 even when a looser file was there before.
    test("on POSIX the file is owner-only and replaces a loose one").config(enabled = posixFs) {
        val file = tempdir().toPath().resolve("server.json")
        Files.writeString(file, "old")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        writeOwnerOnly(file, "new", posix = true)
        Files.readString(file) shouldBe "new"
        PosixFilePermissions.toString(Files.getPosixFilePermissions(file)) shouldBe "rw-------"
    }

    // Windows: no POSIX bits; the file sits under the user profile, whose ACL already keeps other users out.
    test("without POSIX the file is written plainly") {
        val file = tempdir().toPath().resolve("server.json")
        Files.writeString(file, "old")
        writeOwnerOnly(file, "new", posix = false)
        Files.readString(file) shouldBe "new"
    }
})
