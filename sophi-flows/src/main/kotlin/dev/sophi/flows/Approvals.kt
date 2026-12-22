package dev.sophi.flows

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** The sha256 (hex) of a flow version's canonical source: what an approval covers. */
fun flowHash(canonical: String): String =
    MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).joinToString("") { "%02x".format(it) }

@Serializable
private data class Approved(val version: Int, val hash: String, val atMs: Long)

/**
 * Which version of each flow you approved, in `<root>/approvals.json`. Only that version runs; an edit makes a new
 * version that needs approving again.
 */
class Approvals(private val root: Path = DEFAULT_ROOT) {
    companion object {
        val DEFAULT_ROOT: Path = Path.of(System.getProperty("user.home"), ".sophi", "flows")
        private val json = Json { ignoreUnknownKeys = true }
    }
    private val file get() = root.resolve("approvals.json")

    private fun read(): Map<String, Approved> =
        runCatching { json.decodeFromString<Map<String, Approved>>(Files.readString(file)) }.getOrDefault(emptyMap())

    @Synchronized
    fun approve(flowId: String, version: Int, hash: String) {
        Files.createDirectories(root)
        val all = read() + (flowId to Approved(version, hash, System.currentTimeMillis()))
        val tmp = Files.createTempFile(root, "approvals", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(all))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** (version, hash) of the approved version, or null when none is. */
    fun approvedHash(flowId: String): Pair<Int, String>? = read()[flowId]?.let { it.version to it.hash }
}
