package dev.sophi.flows

import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Runs as `<root>/<id>.json`, written atomically (temp file, then move), so a crash never leaves half a run. */
class RunStore(val root: Path = DEFAULT_ROOT) {
    companion object {
        val DEFAULT_ROOT: Path = Path.of(System.getProperty("user.home"), ".sophi", "flows", "runs")
        private val ID = Regex("^run-[0-9a-f]{8}$")
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun validId(id: String) = ID.matches(id)
    }

    fun save(run: FlowRun) {
        require(validId(run.id)) { "bad run id ${run.id}" }
        Files.createDirectories(root)
        val tmp = Files.createTempFile(root, run.id, ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(FlowRun.serializer(), run))
            Files.move(tmp, root.resolve("${run.id}.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    fun load(id: String): FlowRun? {
        if (!validId(id)) return null
        return runCatching { json.decodeFromString(FlowRun.serializer(), Files.readString(root.resolve("$id.json"))) }.getOrNull()
    }

    /** Newest first; [flowId] keeps one flow's runs. */
    fun list(flowId: String? = null): List<FlowRun> {
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { s -> s.map { it.fileName.toString() }.toList() }
            .filter { it.endsWith(".json") }
            .mapNotNull { load(it.removeSuffix(".json")) }
            .filter { flowId == null || it.flowId == flowId }
            .sortedByDescending { it.startedAtMs }
    }

    fun unfinished(): List<FlowRun> = list().filter { !it.status.finished }
}
