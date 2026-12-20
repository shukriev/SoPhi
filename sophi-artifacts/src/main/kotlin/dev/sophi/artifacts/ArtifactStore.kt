package dev.sophi.artifacts

import kotlinx.serialization.json.Json
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom

/**
 * Artifacts as plain files: `<root>/<id>/artifact.json` plus one `vNNNN.json` per version. Writes are atomic
 * (temp file, then move) and changes hold a file lock, because the CLI and the Companion can share the folder.
 */
class ArtifactStore(val root: Path = DEFAULT_ROOT) {
    companion object {
        val DEFAULT_ROOT: Path = Path.of(System.getProperty("user.home"), ".sophi", "artifacts")
        private val ID = Regex("^art-[0-9a-f]{8}$")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val random = SecureRandom()
        // ponytail: one JVM-wide lock (FileChannel.lock throws on overlap within a JVM); per-id locks if it ever matters.
        private val jvmLock = Any()

        fun validId(id: String): Boolean = ID.matches(id)
    }

    fun create(kind: Kind, title: String, sessionId: String?, source: String, by: Author): ArtifactMeta =
        locked(root) {
            var id: String
            do {
                id = "art-" + "%08x".format(random.nextInt())
            } while (Files.exists(root.resolve(id)))
            val now = System.currentTimeMillis()
            val meta = ArtifactMeta(id, kind, title, sessionId, now, now, 1)
            Files.createDirectories(root.resolve(id))
            writeVersion(id, Version(1, by, now, source))
            writeMeta(meta)
            meta
        }

    fun get(id: String): ArtifactMeta? {
        if (!validId(id)) return null
        val f = root.resolve(id).resolve("artifact.json")
        return runCatching { json.decodeFromString(ArtifactMeta.serializer(), Files.readString(f)) }.getOrNull()
    }

    fun version(id: String, n: Int): Version? {
        if (!validId(id)) return null
        val f = root.resolve(id).resolve(versionFile(n))
        return runCatching { json.decodeFromString(Version.serializer(), Files.readString(f)) }.getOrNull()
    }

    fun latest(id: String): Version? = get(id)?.let { version(id, it.latest) }

    /** The newest version SoPhi has seen (made, saved or read); 0 when never. */
    fun seen(id: String): Int {
        if (!validId(id)) return 0
        val text = runCatching { Files.readString(root.resolve(id).resolve("seen.json")) }.getOrNull() ?: return 0
        return Regex("\"n\"\\s*:\\s*(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    /** Records that SoPhi has seen version [n]; never lowers the mark. */
    fun markSeen(id: String, n: Int) {
        if (get(id) == null) return
        locked(dir(id)) { if (n > seen(id)) writeAtomic(root.resolve(id).resolve("seen.json"), "{\"n\":$n}") }
    }

    /** Newest updated first. */
    fun list(sessionId: String? = null): List<ArtifactMeta> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { s -> s.map { it.fileName.toString() }.toList() }
            .mapNotNull { get(it) }
            .filter { sessionId == null || it.sessionId == sessionId }
            .sortedByDescending { it.updatedAtMs }
    }

    fun save(id: String, base: Int, source: String, by: Author, title: String? = null): SaveResult =
        locked(dir(id)) {
            val meta = get(id) ?: error("no artifact $id")
            if (meta.latest != base) return@locked SaveResult.Conflict(meta.latest)
            val v = Version(meta.latest + 1, by, System.currentTimeMillis(), source)
            writeVersion(id, v)
            writeMeta(meta.copy(latest = v.n, updatedAtMs = v.atMs, title = title ?: meta.title))
            SaveResult.Saved(v.n)
        }

    /** Restores the version before the one now shown, by writing it as a new version. */
    fun undo(id: String): Version = locked(dir(id)) {
        val meta = get(id) ?: error("no artifact $id")
        val latest = version(id, meta.latest) ?: error("no artifact $id")
        val target = (latest.restoredFrom ?: latest.n) - 1
        if (target < 1) throw IllegalStateException("nothing to undo")
        val from = version(id, target) ?: throw IllegalStateException("nothing to undo")
        val v = Version(meta.latest + 1, Author.YOU, System.currentTimeMillis(), from.source, restoredFrom = target)
        writeVersion(id, v)
        writeMeta(meta.copy(latest = v.n, updatedAtMs = v.atMs))
        v
    }

    fun remove(id: String): Boolean {
        if (get(id) == null) return false
        synchronized(jvmLock) {
            Files.walk(root.resolve(id)).use { s -> s.sorted(Comparator.reverseOrder()).toList() }
                .forEach { Files.deleteIfExists(it) }
        }
        return true
    }

    private fun dir(id: String): Path {
        require(validId(id)) { "bad artifact id" }
        return root.resolve(id)
    }

    private fun versionFile(n: Int) = "v%04d.json".format(n)

    private fun writeVersion(id: String, v: Version) =
        writeAtomic(root.resolve(id).resolve(versionFile(v.n)), json.encodeToString(Version.serializer(), v))

    private fun writeMeta(meta: ArtifactMeta) =
        writeAtomic(root.resolve(meta.id).resolve("artifact.json"), json.encodeToString(ArtifactMeta.serializer(), meta))

    private fun writeAtomic(target: Path, text: String) {
        val tmp = Files.createTempFile(target.parent, ".tmp-", ".json")
        try {
            Files.writeString(tmp, text)
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    internal fun <T> locked(dir: Path, block: () -> T): T = synchronized(jvmLock) {
        Files.createDirectories(dir)
        FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
            ch.lock().use { block() }
        }
    }

    /** [id]'s kind and latest source, for artifacts that point at others (a chart's sheet, a deck's chart). */
    fun find(id: String): Pair<Kind, String>? = get(id)?.let { m -> latest(id)?.let { m.kind to it.source } }
}
