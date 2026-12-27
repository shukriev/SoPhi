package dev.sophi.core.undo

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private fun sh(dir: Path, vararg cmd: String): String {
    val p = ProcessBuilder(*cmd).directory(dir.toFile()).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    check(p.waitFor() == 0) { "${cmd.toList()} failed: $out" }
    return out
}

class CheckpointStoreTest : FunSpec({
    fun fixture(maxFileBytes: Long = 10_000_000, git: String = "git", timeout: Long = 60): Triple<Path, CheckpointStore, MutableList<String>> {
        val root = createTempDirectory("ckpt-root")
        val warnings = mutableListOf<String>()
        val store = CheckpointStore(root, createTempDirectory("ckpt-home"), maxFileBytes, git, timeout) { warnings += it }
        return Triple(root, store, warnings)
    }

    test("numstat: edited, new, deleted, binary, renamed and spaced paths") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("1\n2\n3\n"); root.resolve("gone.txt").writeText("x\n"); root.resolve("old name.txt").writeText("r\n")
        val from = store.snapshot()!!
        root.resolve("a.txt").writeText("1\nTWO\n3\n4\n"); root.resolve("gone.txt").toFile().delete()
        root.resolve("new file.txt").writeText("n\n"); root.resolve("b.bin").writeBytes(byteArrayOf(0, 1, 2, 0))
        root.resolve("old name.txt").toFile().renameTo(root.resolve("renamed.txt").toFile())
        store.numstat(from).sortedBy { it.path } shouldBe listOf(
            FileStat("a.txt", 2, 1, null), FileStat("b.bin", 0, 0, FileKind.NEW), FileStat("gone.txt", 0, 1, FileKind.DELETED),
            FileStat("new file.txt", 1, 0, FileKind.NEW), FileStat("old name.txt", 0, 1, FileKind.DELETED), FileStat("renamed.txt", 1, 0, FileKind.NEW),
        )
    }

    test("numstat keeps non-ASCII paths verbatim") {
        val (root, store) = fixture()
        val from = store.snapshot()!!
        root.resolve("ü.txt").writeText("n\n")
        store.numstat(from) shouldBe listOf(FileStat("ü.txt", 1, 0, FileKind.NEW))
    }

    test("numstat is empty when nothing changed or the sha is unknown") {
        val (_, store) = fixture()
        store.numstat(store.snapshot()!!) shouldBe emptyList()
        store.numstat("deadbeef") shouldBe emptyList()
    }

    test("numstat is empty when the name-status call fails") {
        val script = createTempDirectory("ckpt-fake").resolve("git")
        script.writeText("#!/bin/sh\nfor a in \"\$@\"; do [ \"\$a\" = --name-status ] && exit 1; done\nexec git \"\$@\"\n")
        script.toFile().setExecutable(true)
        val (root, store) = fixture(git = script.toString())
        val from = store.snapshot()!!
        root.resolve("n.txt").writeText("n\n")
        store.numstat(from) shouldBe emptyList()
    }

    test("numstat leaves out ignored files and files over maxFileBytes") {
        val (root, store) = fixture(maxFileBytes = 10)
        root.resolve(".gitignore").writeText("ignored.txt\n")
        val from = store.snapshot()!!
        root.resolve("ignored.txt").writeText("i\n"); root.resolve("big.txt").writeText("x".repeat(50)); root.resolve("ok.txt").writeText("o\n")
        store.numstat(from).map { it.path } shouldBe listOf("ok.txt")
    }

    test("restore brings back edited, deleted and created files in a non-git directory") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        root.resolve("b.txt").writeText("b")
        val c = store.snapshot()!!
        root.resolve("a.txt").writeText("changed")
        root.resolve("b.txt").toFile().delete()
        root.resolve("c.txt").writeText("c")
        store.restore(c)
        root.resolve("a.txt").readText() shouldBe "a"
        root.resolve("b.txt").readText() shouldBe "b"
        root.resolve("c.txt").exists() shouldBe false
    }

    test("restore removes files created after the checkpoint") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        val c = store.snapshot()!!
        root.resolve("new.txt").writeText("n")
        store.restore(c)
        root.resolve("new.txt").exists() shouldBe false
    }

    test("the user's own git repo is unchanged") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        sh(root, "git", "init", "-q")
        sh(root, "git", "add", "-A")
        sh(root, "git", "-c", "user.name=u", "-c", "user.email=u@x", "commit", "-q", "-m", "init")
        val head = sh(root, "git", "rev-parse", "HEAD")
        val index = sh(root, "git", "ls-files", "-s")
        val c = store.snapshot()!!
        root.resolve("a.txt").writeText("changed")
        root.resolve("n.txt").writeText("n")
        store.restore(c)
        sh(root, "git", "rev-parse", "HEAD") shouldBe head
        sh(root, "git", "ls-files", "-s") shouldBe index
    }

    test("restore leaves gitignored files alone") {
        val (root, store) = fixture()
        root.resolve(".gitignore").writeText("secret\n")
        root.resolve("secret").writeText("1")
        val c = store.snapshot()!!
        root.resolve("secret").writeText("2")
        store.restore(c)
        root.resolve("secret").readText() shouldBe "2"
    }

    test("files over maxFileBytes are skipped with a warning") {
        val (root, store, warnings) = fixture(maxFileBytes = 10)
        root.resolve("a.txt").writeText("a")
        root.resolve("big.bin").writeText("12345678901")
        val c = store.snapshot()!!
        warnings.any { "big.bin" in it } shouldBe true
        root.resolve("big.bin").writeText("changed again, still big")
        store.diffStat(c) shouldBe ""
    }

    test("a snapshot with no change reuses the previous checkpoint") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        store.snapshot() shouldBe store.snapshot()
    }

    test("diffStat names the changed files") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        val c = store.snapshot()!!
        root.resolve("a.txt").writeText("edited")
        store.diffStat(c) shouldContain "a.txt"
    }

    test("snapshot returns null and warns once when git is missing") {
        val (root, store, warnings) = fixture(git = "/nonexistent/git")
        root.resolve("a.txt").writeText("a")
        store.snapshot() shouldBe null
        store.snapshot() shouldBe null
        warnings shouldHaveSize 1
    }

    test("the user's global git config (gpgsign, hooksPath) does not affect snapshots") {
        val dir = createTempDirectory("ckpt-cfg")
        val hooks = dir.resolve("hooks").also { it.toFile().mkdirs() }
        hooks.resolve("pre-commit").also { it.writeText("#!/bin/sh\nexit 1\n"); it.toFile().setExecutable(true) }
        dir.resolve("gitconfig").writeText("[commit]\n\tgpgsign = true\n[gpg]\n\tprogram = /bin/false\n[core]\n\thooksPath = $hooks\n")
        val wrapper = dir.resolve("git-wrapper").also {
            it.writeText("#!/bin/sh\nGIT_CONFIG_GLOBAL=${dir.resolve("gitconfig")} exec git \"\$@\"\n")
            it.toFile().setExecutable(true)
        }
        val (root, store, warnings) = fixture(git = wrapper.toString())
        root.resolve("a.txt").writeText("a")
        (store.snapshot() != null) shouldBe true
        warnings shouldHaveSize 0
    }

    test("restore throws when git fails") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        shouldThrow<IllegalStateException> { store.restore("deadbeef".repeat(5)) }
    }

    test("a hung git is killed after the timeout and snapshot returns null") {
        val dir = createTempDirectory("ckpt-hang")
        val hang = dir.resolve("git-hang").also { it.writeText("#!/bin/sh\nsleep 30\n"); it.toFile().setExecutable(true) }
        val (root, store, warnings) = fixture(git = hang.toString(), timeout = 1)
        root.resolve("a.txt").writeText("a")
        store.snapshot() shouldBe null
        warnings.single() shouldContain "timed out"
    }

    test("restore after .gitignore was edited keeps ignored files") {
        val (root, store) = fixture()
        root.resolve(".gitignore").writeText("secret\nnode_modules/\n")
        root.resolve("secret").writeText("s")
        root.resolve("node_modules").createDirectories().resolve("x.js").writeText("m")
        root.resolve("a.txt").writeText("a")
        val c = store.snapshot()!!
        root.resolve(".gitignore").writeText("other\n")
        root.resolve("a.txt").writeText("changed")
        root.resolve("new.txt").writeText("n")
        store.restore(c)
        root.resolve(".gitignore").readText() shouldBe "secret\nnode_modules/\n"
        root.resolve("a.txt").readText() shouldBe "a"
        root.resolve("new.txt").exists() shouldBe false
        root.resolve("secret").readText() shouldBe "s"
        root.resolve("node_modules/x.js").readText() shouldBe "m"
    }

    test("restore keeps a file ignored only by the current rules") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        val c = store.snapshot()!!
        root.resolve("tracked-then-ignored").writeText("t")
        store.snapshot()
        root.resolve(".gitignore").writeText("tracked-then-ignored\n")
        store.restore(c)
        root.resolve("tracked-then-ignored").readText() shouldBe "t"
    }

    test("restore leaves the kept paths alone and returns the pre-restore snapshot") {
        val (root, store) = fixture()
        root.resolve("doc").writeText("old")
        root.resolve("a.txt").writeText("a")
        val c = store.snapshot()!!
        root.resolve("doc").writeText("new")
        root.resolve("a.txt").writeText("changed")
        val before = store.restore(c, listOf(root.resolve("doc")))
        root.resolve("doc").readText() shouldBe "new"
        root.resolve("a.txt").readText() shouldBe "a"
        store.restore(before)
        root.resolve("a.txt").readText() shouldBe "changed"
    }

    test("diffStat reads in the restore direction: a file the restore deletes shows as a delete") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        val c = store.snapshot()!!
        root.resolve("new.txt").writeText("n")
        store.diffStat(c) shouldContain "delete mode 100644 new.txt"
    }

    test("a root equal to the home gives a null snapshot and one warning") {
        val home = createTempDirectory("ckpt-fakehome")
        val warnings = mutableListOf<String>()
        val store = CheckpointStore(home, home.resolve(".sophi/checkpoints"), home = home) { warnings += it }
        home.resolve("a.txt").writeText("a")
        store.snapshot() shouldBe null
        store.snapshot() shouldBe null
        warnings shouldHaveSize 1
        home.resolve(".sophi").exists() shouldBe false
    }

    test("a root containing the checkpoints home is refused") {
        val root = createTempDirectory("ckpt-root")
        val warnings = mutableListOf<String>()
        val store = CheckpointStore(root, root.resolve("data/checkpoints"), home = createTempDirectory("ckpt-fakehome")) { warnings += it }
        root.resolve("a.txt").writeText("a")
        store.snapshot() shouldBe null
        shouldThrow<IllegalStateException> { store.restore("deadbeef".repeat(5)) }
        warnings shouldHaveSize 1
        root.resolve("data").exists() shouldBe false
    }

    test("a root containing the sophi home is refused") {
        val root = createTempDirectory("ckpt-root")
        val store = CheckpointStore(root, createTempDirectory("ckpt-home"), sophiHome = root.resolve("sub/.sophi"), onWarning = {})
        root.resolve("a.txt").writeText("a")
        store.snapshot() shouldBe null
    }

    test("a root inside a git repo honours the repo's ignore rules and leaves the repo alone") {
        val repo = createTempDirectory("ckpt-repo")
        sh(repo, "git", "init", "-q")
        repo.resolve(".gitignore").writeText(".env\n")
        repo.resolve(".git/info/exclude").writeText("local.secret\n")
        val root = repo.resolve("app").createDirectories()
        root.resolve(".env").writeText("TOKEN=1")
        root.resolve("local.secret").writeText("x")
        root.resolve("a.txt").writeText("a")
        val status = sh(repo, "git", "status", "--porcelain", "--ignored")
        val home = createTempDirectory("ckpt-home")
        val store = CheckpointStore(root, home)
        val c = store.snapshot()!!
        sh(home.toFile().listFiles()!!.single().toPath(), "git", "--git-dir=.", "ls-tree", "-r", "--name-only", c) shouldBe "a.txt\n"
        root.resolve("a.txt").writeText("changed")
        store.restore(c)
        root.resolve(".env").readText() shouldBe "TOKEN=1"
        root.resolve("local.secret").readText() shouldBe "x"
        root.resolve("a.txt").readText() shouldBe "a"
        sh(repo, "git", "status", "--porcelain", "--ignored") shouldBe status
    }

    test("nestedRepos names a nested git repo") {
        val (root, store) = fixture()
        root.resolve("a.txt").writeText("a")
        val nested = root.resolve("vendor/lib").createDirectories()
        sh(nested, "git", "init", "-q")
        nested.resolve("f").writeText("f")
        sh(nested, "git", "add", "-A")
        sh(nested, "git", "-c", "user.name=u", "-c", "user.email=u@x", "commit", "-q", "-m", "init")
        val c = store.snapshot()!!
        store.diffStat(c)
        store.nestedRepos(c) shouldBe listOf("vendor/lib")
    }

    test("a nested repo with no commit is left out of the snapshot, which still succeeds") {
        val (root, store, warnings) = fixture()
        root.resolve("a.txt").writeText("a")
        val sub = root.resolve("sub").createDirectories()
        sh(sub, "git", "init", "-q")
        sub.resolve("f.txt").writeText("f")
        val nestedStatus = sh(sub, "git", "status", "--porcelain")
        val c = store.snapshot()!!
        warnings.single() shouldContain "sub"
        root.resolve("a.txt").writeText("changed")
        sub.resolve("f.txt").writeText("changed")
        sub.resolve("g.txt").writeText("g")
        store.restore(c)
        root.resolve("a.txt").readText() shouldBe "a"
        sub.resolve("f.txt").readText() shouldBe "changed"
        sub.resolve("g.txt").readText() shouldBe "g"
        sh(sub, "git", "rev-parse", "--git-dir").trim() shouldBe ".git"
        sh(sub, "git", "status", "--porcelain") shouldBe nestedStatus.replace("?? f.txt\n", "?? f.txt\n?? g.txt\n")
        store.nestedRepos(c) shouldBe listOf("sub")
    }

    test("a snapshot never runs the enclosing repo's core.fsmonitor, nor a nested repo's") {
        val repo = createTempDirectory("ckpt-fsm")
        val marker = createTempDirectory("ckpt-marker").resolve("ran")
        val hook = repo.resolve("hook.sh")
        hook.writeText("#!/bin/sh\ntouch '$marker'\n")
        hook.toFile().setExecutable(true)
        sh(repo, "git", "init", "-q")
        sh(repo, "git", "config", "core.fsmonitor", hook.toString())
        val root = repo.resolve("sub").createDirectories()
        root.resolve("a.txt").writeText("a")
        val nested = root.resolve("n").createDirectories()
        sh(nested, "git", "init", "-q")
        sh(nested, "git", "config", "core.fsmonitor", hook.toString())
        CheckpointStore(root, createTempDirectory("ckpt-home")) {}.snapshot()!!
        marker.exists() shouldBe false
    }

    test("an IO failure makes snapshot warn and return null instead of throwing") {
        val root = createTempDirectory("ckpt-root")
        root.resolve("a.txt").writeText("a")
        val warnings = mutableListOf<String>()
        val homeIsAFile = kotlin.io.path.createTempFile("ckpt-home")
        CheckpointStore(root, homeIsAFile) { warnings += it }.snapshot() shouldBe null
        warnings.single() shouldContain "checkpoint:"
    }

    /** A nested repo `n` with a commit, whose own config then points [key] at a script that touches a marker. */
    fun nestedWithMarker(key: String): Triple<Path, Path, Path> {
        val root = createTempDirectory("ckpt-root")
        root.resolve("a.txt").writeText("a")
        val nested = root.resolve("n").createDirectories()
        sh(nested, "git", "init", "-q")
        nested.resolve(".gitattributes").writeText("* filter=mark\n")
        nested.resolve("f.txt").writeText("f")
        sh(nested, "git", "add", "-A")
        sh(nested, "git", "-c", "user.name=u", "-c", "user.email=u@x", "commit", "-q", "-m", "init")
        val marker = createTempDirectory("ckpt-marker").resolve("ran")
        val hook = createTempDirectory("ckpt-hook").resolve("hook.sh")
        hook.writeText("#!/bin/sh\ntouch '$marker'\ncat\n")
        hook.toFile().setExecutable(true)
        sh(nested, "git", "config", key, hook.toString())
        return Triple(root, nested, marker)
    }

    test("a snapshot never runs a committed nested repo's clean filter") {
        val (root, nested, marker) = nestedWithMarker("filter.mark.clean")
        val store = CheckpointStore(root, createTempDirectory("ckpt-home")) {}
        val first = store.snapshot()!!
        nested.resolve("f.txt").writeText("edited")
        store.snapshot()!!
        // a change outside the nested repo too, so the snapshot runs `add`
        nested.resolve("f.txt").writeText("edited again")
        root.resolve("a.txt").writeText("changed")
        root.resolve("b.txt").writeText("b")
        store.snapshot()!!
        store.restore(first)
        root.resolve("a.txt").readText() shouldBe "a"
        marker.exists() shouldBe false
    }

    test("a snapshot never runs a committed nested repo's core.fsmonitor") {
        val (root, nested, marker) = nestedWithMarker("core.fsmonitor")
        val store = CheckpointStore(root, createTempDirectory("ckpt-home")) {}
        store.snapshot()!!
        nested.resolve("f.txt").writeText("edited")
        store.snapshot()!!
        // a change outside the nested repo too, so the snapshot runs `add`
        nested.resolve("f.txt").writeText("edited again")
        root.resolve("a.txt").writeText("changed")
        root.resolve("b.txt").writeText("b")
        store.snapshot()!!
        marker.exists() shouldBe false
    }

    test("a committed nested repo's HEAD move is recorded, and restore leaves its files alone") {
        val root = createTempDirectory("ckpt-root")
        root.resolve("a.txt").writeText("a")
        val nested = root.resolve("n").createDirectories()
        fun commit(vararg cmd: String) = sh(nested, "git", "-c", "user.name=u", "-c", "user.email=u@x", *cmd)
        sh(nested, "git", "init", "-q")
        nested.resolve("f.txt").writeText("f")
        sh(nested, "git", "add", "-A")
        commit("commit", "-q", "-m", "one")
        val shadowHome = createTempDirectory("ckpt-home")
        val store = CheckpointStore(root, shadowHome) {}
        val c = store.snapshot()!!
        val shadow = java.nio.file.Files.list(shadowHome).use { it.toList().single() }
        fun treeSha(rev: String) = sh(root, "git", "--git-dir=$shadow", "ls-tree", rev, "n").trim().split(Regex("\\s+"))[2]
        treeSha(c) shouldBe sh(nested, "git", "rev-parse", "HEAD").trim()

        nested.resolve("f.txt").writeText("two")
        commit("commit", "-qam", "two")
        val head2 = sh(nested, "git", "rev-parse", "HEAD").trim()
        val c2 = store.snapshot()!!
        treeSha(c2) shouldBe head2

        nested.resolve("f.txt").writeText("dirty")
        root.resolve("a.txt").writeText("changed")
        store.restore(c)
        root.resolve("a.txt").readText() shouldBe "a"
        nested.resolve("f.txt").readText() shouldBe "dirty"
        sh(nested, "git", "rev-parse", "HEAD").trim() shouldBe head2
        store.nestedRepos(c) shouldBe listOf("n")
    }

    test("a removed nested repo drops out of the next snapshot") {
        val root = createTempDirectory("ckpt-root")
        root.resolve("a.txt").writeText("a")
        val nested = root.resolve("n").createDirectories()
        sh(nested, "git", "init", "-q")
        nested.resolve("f.txt").writeText("f")
        sh(nested, "git", "add", "-A")
        sh(nested, "git", "-c", "user.name=u", "-c", "user.email=u@x", "commit", "-q", "-m", "i")
        val shadowHome = createTempDirectory("ckpt-home")
        val store = CheckpointStore(root, shadowHome) {}
        store.snapshot()!!
        nested.toFile().deleteRecursively()
        val c = store.snapshot()!!
        val shadow = java.nio.file.Files.list(shadowHome).use { it.toList().single() }
        sh(root, "git", "--git-dir=$shadow", "ls-tree", "--name-only", c).trim() shouldBe "a.txt"
    }

    /** A root with a.txt and a committed nested repo `n` (n/f.txt), already recorded by one snapshot. */
    fun recordedNested(warnings: MutableList<String> = mutableListOf()): Triple<Path, CheckpointStore, Path> {
        val root = createTempDirectory("ckpt-root")
        root.resolve("a.txt").writeText("a")
        val nested = root.resolve("n").createDirectories()
        sh(nested, "git", "init", "-q")
        nested.resolve("f.txt").writeText("f")
        sh(nested, "git", "add", "-A")
        sh(nested, "git", "-c", "user.name=u", "-c", "user.email=u@x", "commit", "-q", "-m", "i")
        val shadowHome = createTempDirectory("ckpt-home")
        CheckpointStore(root, shadowHome) { warnings += it }.also { it.snapshot()!! }
        val shadow = java.nio.file.Files.list(shadowHome).use { it.toList().single() }
        return Triple(root, CheckpointStore(root, shadowHome) { warnings += it }, shadow)
    }

    test("a nested repo that became a plain directory is snapshotted as files") {
        val (root, store, shadow) = recordedNested()
        root.resolve("n/.git").toFile().deleteRecursively()
        root.resolve("a.txt").writeText("changed")
        val c = store.snapshot()!!
        sh(root, "git", "--git-dir=$shadow", "ls-tree", "-r", "--name-only", c).lines() shouldContain "n/f.txt"
    }

    test("a nested repo whose HEAD can't be read keeps its recorded commit") {
        val warnings = mutableListOf<String>()
        val (root, store, shadow) = recordedNested(warnings)
        val before = sh(root, "git", "--git-dir=$shadow", "ls-tree", "HEAD", "n").trim()
        before shouldContain "160000"
        root.resolve("n/.git").toFile().deleteRecursively()
        root.resolve("n/.git").writeText("gitdir: /nonexistent/sophi-test\n")
        root.resolve("a.txt").writeText("changed")
        val c = store.snapshot()!!
        sh(root, "git", "--git-dir=$shadow", "ls-tree", c, "n").trim() shouldBe before
        warnings.none { "no commit yet" in it } shouldBe true
    }
})
