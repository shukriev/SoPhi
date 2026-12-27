package dev.sophi.core.undo

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Config that runs a program: a repo SoPhi doesn't own (or the user's global config) would otherwise run it on every
 * git call SoPhi makes, unconfirmed: core.fsmonitor on any index read, hooks on any hook-running command, and a
 * committed nested repo's own clean filters when status looks inside it (ignoreSubmodules=dirty: it doesn't).
 */
internal val GIT_NO_EXEC = listOf("-c", "core.fsmonitor=false", "-c", "core.hooksPath=/dev/null", "-c", "diff.ignoreSubmodules=dirty")

/** A gitignore line matching exactly [path] (relative to the work tree); a trailing `/` stays a directory match. */
private fun anchored(path: String) = "/" + path.replace(Regex("""([\\*?\[!#\s])"""), "\\\\$1") + "\n"

private fun nulSplit(out: String) = out.split('\u0000').filter { it.isNotEmpty() }

/** Whether a file was added or removed between two snapshots; shown as its lowercase name. */
enum class FileKind { NEW, DELETED }

/** One file's change between two snapshots. [kind] is null for edits and type changes. Binary files count 0/0. */
data class FileStat(val path: String, val added: Int, val removed: Int, val kind: FileKind?)

/**
 * Snapshots the workspace into a shadow git repo (outside the project) so file changes can be undone.
 * Every git call that writes pins `--git-dir`/`--work-tree`, so the user's own `.git` is never touched.
 */
class CheckpointStore(
    root: Path,
    checkpointsHome: Path = Path.of(System.getProperty("user.home"), ".sophi", "checkpoints"),
    private val maxFileBytes: Long = 10_000_000,
    private val git: String = "git",
    private val timeoutSeconds: Long = 60,
    home: Path = Path.of(System.getProperty("user.home")),
    sophiHome: Path = home.resolve(".sophi"),
    private val onWarning: (String) -> Unit = { System.err.println(it) },
) {
    val root: Path = root.toAbsolutePath().normalize()
    private val shadow: Path = checkpointsHome.toAbsolutePath().normalize().resolve(
        MessageDigest.getInstance("SHA-256").digest(this.root.toString().toByteArray())
            .take(8).joinToString("") { "%02x".format(it) },
    )
    /** The ignored files of a git repo enclosing [root], which the shadow repo can't see itself. */
    private val repoIgnores: Path = shadow.resolve("sophi-repo-ignores")
    // A shadow repo inside its own work tree would snapshot itself, and a restore would delete whatever it never saw.
    /** Why this store takes no snapshots (a root too broad, or one holding SoPhi's own data); null = it does. */
    val refusal: String? = when {
        this.root.parent == null || this.root == home.toAbsolutePath().normalize() ->
            "checkpoint: off for ${this.root}, too broad to snapshot; start SoPhi in a project folder"
        shadow.startsWith(this.root) || sophiHome.toAbsolutePath().normalize().startsWith(this.root) ->
            "checkpoint: off for ${this.root}, it contains SoPhi's own data; start SoPhi in a project folder"
        else -> null
    }
    private val warned = mutableSetOf<String>()
    /** Nested repos with no commit yet, as of the latest snapshot: `add -A` fails on them, so they are left out. */
    @Volatile private var unbornRepos = emptyList<String>()

    private class Result(val code: Int, val out: String) {
        val ok get() = code == 0
    }

    private fun warn(msg: String) {
        if (warned.add(msg)) onWarning(msg)
    }

    private fun run(vararg args: String): Result = exec(true, *args)

    private fun exec(warnOnFail: Boolean, vararg args: String, input: String? = null, userRepo: Boolean = false): Result = try {
        val log = Files.createTempFile("sophi-git", ".out")
        val stdin = input?.let { Files.createTempFile("sophi-git", ".in").apply { writeText(it) } }
        try {
            val noExec = GIT_NO_EXEC.toTypedArray()
            // user's global config must not leak in: signing would prompt
            val cmd = if (userRepo) listOf(git, "--no-optional-locks", *noExec, *args) else listOf(
                git, "--git-dir=$shadow", "--work-tree=$root", "-c", "user.name=sophi", "-c", "user.email=sophi@localhost",
                "-c", "commit.gpgsign=false", *noExec,
                *(if (repoIgnores.exists()) arrayOf("-c", "core.excludesFile=$repoIgnores") else emptyArray()), *args,
            )
            val pb = ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
            stdin?.let { pb.redirectInput(it.toFile()) }
            val p = pb.start()
            val done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (!done) {
                p.descendants().forEach { it.destroyForcibly() }
                p.destroyForcibly()
            }
            val out = log.readText()
            val code = if (done) p.exitValue() else -1
            if (code != 0 && warnOnFail) warn("checkpoint: git ${args.first()} ${if (done) "failed: ${out.trim()}" else "timed out after ${timeoutSeconds}s"}")
            Result(code, out)
        } finally {
            log.deleteIfExists()
            stdin?.deleteIfExists()
        }
    } catch (e: IOException) {
        warn("checkpoint: cannot run git: ${e.message}")
        Result(-1, "")
    }

    /**
     * Inside a git repo, its .gitignore files above [root], `.git/info/exclude` and the global excludes would be missed:
     * a read-only `ls-files` in the user's repo lists what they ignore, for the shadow's `core.excludesFile`.
     */
    private fun syncRepoIgnores() {
        val r = exec(false, "ls-files", "-z", "--others", "--ignored", "--exclude-standard", "--directory", userRepo = true)
        if (r.ok) repoIgnores.writeText(nulSplit(r.out).joinToString("") { anchored(it) }) else repoIgnores.deleteIfExists()
    }

    /** Commit sha of the workspace as it is now, or null (with a warning) when anything fails. Reuses HEAD when nothing changed. */
    @Synchronized
    fun snapshot(): String? = try {
        takeSnapshot()
    } catch (e: Exception) {
        // a checkpoint never fails the round it guards
        if (e is InterruptedException) Thread.currentThread().interrupt()
        warn("checkpoint: cannot snapshot: ${e::class.simpleName}: ${e.message}")
        null
    }

    private fun takeSnapshot(): String? {
        refusal?.let { warn(it); return null }
        if (!shadow.resolve("HEAD").exists()) {
            shadow.createDirectories()
            if (!run("init", "-q").ok) return null
        }
        syncRepoIgnores()
        val status = run("status", "--porcelain", "-z", "--untracked-files=all")
        if (!status.ok) return null
        // entries are "XY path"; a rename entry is followed by its source path, which fails the size check harmlessly
        val changed = status.out.split('\u0000').filter { it.length > 3 }.map { it.substring(3) }
        var left = changed.size
        for (path in changed) {
            val f = root.resolve(path)
            if (f.isRegularFile() && f.fileSize() > maxFileBytes) {
                warn("checkpoint: skipping $path (over $maxFileBytes bytes)")
                shadow.resolve("info").createDirectories()
                shadow.resolve("info/exclude").appendText(anchored(path))
                left--
            }
        }
        val hasHead = exec(false, "rev-parse", "-q", "--verify", "HEAD").ok
        unbornRepos = emptyList()
        if (left > 0 || !hasHead) {
            // Nested repos: a new one is one untracked "dir/" entry, a recorded one a gitlink in the shadow index. `add`
            // would look inside them and run their own clean filters, so it leaves out the ones still repos, and their
            // HEAD (a read-only rev-parse inside) is recorded by hand. One with no commit yet can't be recorded at all.
            val gitlinks = nulSplit(exec(false, "ls-files", "-s", "-z").out).filter { it.startsWith("160000 ") }.map { it.substringAfter('\t') }
            val repos = (changed.filter { it.endsWith("/") }.map { it.removeSuffix("/") } + gitlinks).distinct()
                .filter { root.resolve(it).resolve(".git").exists() }
            for (path in gitlinks - repos.toSet()) if (!run("update-index", "--force-remove", "--", path).ok) return null
            val unborn = mutableListOf<String>()
            for (path in repos) {
                val head = exec(false, "-C", path, "rev-parse", "-q", "--verify", "HEAD", userRepo = true)
                when {
                    head.ok -> if (!run("update-index", "--add", "--cacheinfo", "160000,${head.out.trim()},$path").ok) return null
                    // exit 1 with -q is "no such ref"; anything else (a broken .git, a timeout) leaves the recorded gitlink as is
                    head.code == 1 -> unborn += path
                    else -> warn("checkpoint: cannot read the HEAD of nested repo $path, keeping its last recorded commit: ${head.out.trim()}")
                }
            }
            for (path in unborn) {
                warn("checkpoint: leaving out $path/, a nested git repo with no commit yet; changes inside it can't be undone")
                if (path in gitlinks && !run("update-index", "--force-remove", "--", path).ok) return null
            }
            unbornRepos = unborn.map { "$it/" }
            if (!run("add", "-A", "--", ".", *repos.map { ":(exclude,literal)$it" }.toTypedArray()).ok) return null
            // status can list a change the index doesn't keep (an unborn repo, a nested repo's dirty content): same tree, same checkpoint
            val sameTree = hasHead && exec(false, "diff", "--cached", "--quiet", "HEAD").ok
            if (!sameTree && !run("commit", "-q", "--allow-empty", "-m", "checkpoint").ok) return null
        }
        return run("rev-parse", "HEAD").takeIf { it.ok }?.out?.trim()
    }

    /** What [restore] to [to] would change, as `git diff --stat --summary <now> <to>`; "" when nothing differs. */
    fun diffStat(to: String): String {
        val now = snapshot() ?: return ""
        return run("diff", "--stat", "--summary", now, to).takeIf { it.ok }?.out?.trim().orEmpty()
    }

    /** Per-file changes from snapshot [from] to the workspace now (a rename is a delete plus a new file); empty when nothing changed or git fails. */
    fun numstat(from: String): List<FileStat> {
        val now = snapshot() ?: return emptyList()
        if (now == from) return emptyList()
        val stat = run("diff", "--numstat", "-z", "--no-renames", from, now).takeIf { it.ok } ?: return emptyList()
        val status = run("diff", "--name-status", "-z", "--no-renames", from, now).takeIf { it.ok } ?: return emptyList()
        val kinds = nulSplit(status.out)
            .chunked(2).filter { it.size == 2 }.associate { (s, p) -> p to if (s == "A") FileKind.NEW else if (s == "D") FileKind.DELETED else null }
        return nulSplit(stat.out).mapNotNull {
            val (a, r, path) = it.split('\t', limit = 3).takeIf { p -> p.size == 3 } ?: return@mapNotNull null
            FileStat(path, a.toIntOrNull() ?: 0, r.toIntOrNull() ?: 0, kinds[path])
        }
    }

    /**
     * Nested repos in [checkpoint] or the latest snapshot: `add -A` keeps only their commit, or nothing when they have none,
     * so edits inside them can't be undone.
     */
    fun nestedRepos(checkpoint: String): List<String> = (listOf(checkpoint, "HEAD")
        .flatMap { sha -> exec(false, "ls-tree", "-r", "-z", sha).takeIf { it.ok }?.out?.let(::nulSplit).orEmpty() }
        .filter { it.startsWith("160000 ") }.map { it.substringAfter('\t') } + unbornRepos.map { it.removeSuffix("/") }).distinct()

    private fun checked(vararg args: String, input: String? = null, okCodes: Set<Int> = setOf(0)): String {
        val r = exec(false, *args, input = input)
        check(r.code in okCodes) { "checkpoint restore failed: ${r.out.trim()}" }
        return r.out
    }

    private fun restorePaths(to: String, pathspecs: List<String>) {
        val file = Files.createTempFile("sophi-git", ".pathspec")
        try {
            file.writeText(pathspecs.joinToString("\u0000"))
            checked("restore", "--source=$to", "--staged", "--worktree", "--pathspec-from-file=$file", "--pathspec-file-nul")
        } finally {
            file.deleteIfExists()
        }
    }

    /** Of [paths], those ignored by the ignore files now in the work tree, tracked or not. */
    private fun ignored(paths: List<String>): List<String> =
        if (paths.isEmpty()) emptyList()
        else nulSplit(checked("check-ignore", "--no-index", "-z", "--stdin", input = paths.joinToString("\u0000"), okCodes = setOf(0, 1)))

    /**
     * Snapshots the current state first, then makes the workspace match [to], and returns that pre-restore snapshot so the
     * restore can itself be undone. Leaves [keep] alone, and never deletes a file ignored by the current rules or by [to]'s:
     * `add -A` followed whichever rules held when it ran. Throws when git fails.
     */
    @Synchronized
    fun restore(to: String, keep: Collection<Path> = emptyList()): String {
        val before = checkNotNull(snapshot()) { "checkpoint: cannot snapshot before restore" }
        val created = nulSplit(checked("diff", "--name-only", "-z", "--no-renames", "--diff-filter=A", to, before))
        val ignoredNow = ignored(created)
        val gitignores = nulSplit(checked("ls-tree", "-r", "--name-only", "-z", to)).filter { it == ".gitignore" || it.endsWith("/.gitignore") }
        if (gitignores.isNotEmpty()) restorePaths(to, gitignores.map { ":(literal)$it" })
        val spared = ignoredNow + ignored(created) + keep.map { it.toAbsolutePath().normalize() }
            .filter { it.startsWith(root) && it != root }.map { root.relativize(it).toString() }
        restorePaths(to, listOf(".") + spared.distinct().map { ":(exclude,literal)$it" })
        return before
    }
}
