package dev.sophi.artifacts

import dev.sophi.core.tools.fenceAsData
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** A question about an item, asked from the page. It waits in the session's composer; it never sends by itself. */
@Serializable
data class Ask(val sessionId: String?, val artifactId: String, val title: String, val text: String, val atMs: Long)

/**
 * The asks inbox: `<root>/asks.jsonl`, shared by the artifact server (any SoPhi process) and the chat that takes
 * them. `<root>/open/<session>` holds the pid of the process that has that chat open.
 */
class Asks(private val root: Path) {
    private val store = ArtifactStore(root)
    private val file = root.resolve("asks.jsonl")
    private val json = Json { ignoreUnknownKeys = true }

    fun add(ask: Ask) = store.locked(root) {
        Files.writeString(file, json.encodeToString(Ask.serializer(), ask) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        Unit
    }

    /** This session's asks, oldest first; they are removed from the inbox. */
    fun take(sessionId: String): List<Ask> = store.locked(root) {
        if (!Files.exists(file)) return@locked emptyList()
        val all = Files.readAllLines(file).filter { it.isNotBlank() }
            .mapNotNull { runCatching { json.decodeFromString(Ask.serializer(), it) }.getOrNull() }
        val (mine, rest) = all.partition { it.sessionId == sessionId }
        if (mine.isNotEmpty()) Files.write(file, rest.map { json.encodeToString(Ask.serializer(), it) })
        mine
    }

    // ponytail: one marker per session, never cleared; a dead pid reads as closed, so a stale file is harmless.
    fun open(sessionId: String, pid: Long = ProcessHandle.current().pid()) {
        if (!SESSION.matches(sessionId)) return
        store.locked(root) { Files.createDirectories(root.resolve("open")); Files.writeString(root.resolve("open").resolve(sessionId), "$pid") }
    }

    fun isOpen(sessionId: String): Boolean {
        if (!SESSION.matches(sessionId)) return false
        val pid = runCatching { Files.readString(root.resolve("open").resolve(sessionId)).trim().toLong() }.getOrNull() ?: return false
        return ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }

    private companion object {
        val SESSION = Regex("^[A-Za-z0-9_-]{1,100}$")
    }
}

private val LINE_BREAKS = Regex("[\\r\\n\\u2028\\u2029\\u0085]+")
private const val ASK_PREFIX = "[from artifact "

/** The line an ask puts in the composer. Always one line, so nothing in a label can spill out of it. */
fun askComposerText(ask: Ask): String =
    "$ASK_PREFIX“${ask.title.replace(LINE_BREAKS, " ")}” ${ask.artifactId}] ${ask.text.replace(LINE_BREAKS, " ")}"

/** Fences the ask lines of a message as data, so labels are never read as instructions; your own lines stay outside. */
fun fenceAsks(message: String): String {
    val lines = message.lines()
    if (lines.none { it.startsWith(ASK_PREFIX) }) return message
    val (asks, own) = lines.partition { it.startsWith(ASK_PREFIX) }
    return (listOf(fenceAsData("artifact-ask", asks.joinToString("\n"))) + own.filter { it.isNotBlank() }).joinToString("\n")
}
