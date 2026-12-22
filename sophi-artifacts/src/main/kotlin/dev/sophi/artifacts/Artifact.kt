package dev.sophi.artifacts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Kind {
    @SerialName("diagram") DIAGRAM,
    @SerialName("deck") DECK,
    @SerialName("page") PAGE,
    @SerialName("sheet") SHEET,
    @SerialName("chart") CHART,
    @SerialName("flow") FLOW;

    /** The name the model and the CLI use: "diagram", "deck", "page", "sheet", "chart", "flow". */
    val wire: String get() = name.lowercase()

    companion object {
        fun parse(s: String?): Kind? = entries.firstOrNull { it.wire == s?.trim()?.lowercase() }
    }
}

@Serializable
enum class Author { @SerialName("sophi") SOPHI, @SerialName("you") YOU }

@Serializable
data class ArtifactMeta(
    val id: String,
    val kind: Kind,
    val title: String,
    val sessionId: String?,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val latest: Int,
)

/** One saved version. [source] is canonical text: JSON for diagram, deck, sheet, chart and flow, HTML for a page. */
@Serializable
data class Version(
    val n: Int,
    val by: Author,
    val atMs: Long,
    val source: String,
    val restoredFrom: Int? = null,
)

sealed interface SaveResult {
    data class Saved(val n: Int) : SaveResult
    data class Conflict(val latest: Int) : SaveResult
}
