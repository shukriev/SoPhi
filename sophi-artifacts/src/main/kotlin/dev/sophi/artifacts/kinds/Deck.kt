package dev.sophi.artifacts.kinds

import kotlinx.serialization.Serializable

@Serializable
data class Deck(val theme: String? = null, val slides: List<Slide>)

@Serializable
data class Slide(
    val id: String,
    val layout: String,
    val title: String? = null,
    val subtitle: String? = null,
    val bullets: List<String>? = null,
    val left: List<String>? = null,
    val right: List<String>? = null,
    val diagram: String? = null,
    val chart: String? = null,
    val quote: String? = null,
    val notes: String? = null,
)

val SLIDE_LAYOUTS = listOf("title", "bullets", "two-column", "diagram", "chart", "quote")
val DECK_THEMES = listOf("light", "dark")

internal fun Deck.problems(isDiagram: (String) -> Boolean, isChart: (String) -> Boolean = { false }): List<String> = buildList {
    if (theme != null && theme !in DECK_THEMES) add("theme \"$theme\" must be light or dark")
    if (slides.size !in 1..60) add("a deck needs 1 to 60 slides (got ${slides.size})")
    val seen = HashSet<String>()
    for (s in slides) {
        val at = "slide \"${s.id}\""
        if (!seen.add(s.id)) add("$at: id is used twice")
        fun need(field: String, value: Any?) {
            if (value == null || value == "" || value == emptyList<String>()) add("$at: layout ${s.layout} needs \"$field\"")
        }
        when (s.layout) {
            "title" -> need("title", s.title)
            "bullets" -> {
                need("title", s.title)
                if ((s.bullets?.size ?: 0) !in 1..12) add("$at: needs 1 to 12 bullets")
            }
            "two-column" -> { need("title", s.title); need("left", s.left); need("right", s.right) }
            "diagram" -> {
                need("diagram", s.diagram)
                if (!s.diagram.isNullOrEmpty() && !isDiagram(s.diagram)) add("$at: diagram \"${s.diagram}\" not found; create the diagram first with artifact_create and use the id it returns")
            }
            "chart" -> {
                need("chart", s.chart)
                if (!s.chart.isNullOrEmpty() && !isChart(s.chart)) add("$at: chart \"${s.chart}\" not found; create the chart first with artifact_create and use the id it returns")
            }
            "quote" -> need("quote", s.quote)
            else -> add("$at: layout \"${s.layout}\" must be one of ${SLIDE_LAYOUTS.joinToString()}")
        }
    }
}

internal fun Deck.withDefaults(): Deck = copy(theme = theme ?: "light")
