package dev.sophi.artifacts.kinds

import kotlinx.serialization.Serializable

/** A chart drawn from a sheet's columns ([sheet], [x], [series] names) or from [data] given inline. */
@Serializable
data class Chart(
    val type: String,
    val title: String? = null,
    val sheet: String? = null,
    val x: String? = null,
    val series: List<String> = emptyList(),
    val data: InlineData? = null,
    val stacked: Boolean = false,
)

@Serializable
data class InlineData(val labels: List<String>, val series: List<Series>)

@Serializable
data class Series(val name: String, val values: List<Double?>)

val CHART_TYPES = listOf("bar", "line", "area", "pie", "scatter")

/**
 * The categorical palette has 8 validated colours (dataviz method), so a chart has at most 8 series; a scatter shows
 * every pair at once, and only the first 3 colours stay apart in every pair.
 */
const val MAX_SERIES = 8
const val MAX_SCATTER_SERIES = 3
const val MAX_POINTS = 2000

/** What a chart draws: labels (x) and one value list per series (null is a gap), or why it can't. */
sealed interface ChartData {
    data class Line(val name: String, val values: List<Double?>)
    data class Ok(val labels: List<String>, val series: List<Line>) : ChartData
    data class Moved(val message: String) : ChartData
}

private fun CellValue.label(): String = when (this) {
    is CellValue.Num -> numText(v)
    is CellValue.Text -> v
    is CellValue.Bool -> if (v) "TRUE" else "FALSE"
    is CellValue.Err -> code
    CellValue.Empty -> ""
}

object Charts {
    /** The chart's data now: inline, or from its sheet's computed values; a sheet or column gone gives [ChartData.Moved]. */
    fun data(chart: Chart, sheetOf: (String) -> Sheet?): ChartData {
        chart.data?.let { d -> return ChartData.Ok(d.labels, d.series.map { ChartData.Line(it.name, it.values) }) }
        val id = chart.sheet ?: return ChartData.Moved("This chart has no data")
        val sheet = sheetOf(id) ?: return ChartData.Moved("This chart's data moved: sheet $id no longer exists")
        val names = sheet.columns.map { it.name }
        (listOfNotNull(chart.x) + chart.series).firstOrNull { it !in names }?.let {
            return ChartData.Moved("This chart's data moved: column \"$it\" no longer exists")
        }
        val values = Formula.evaluate(sheet)
        fun col(name: String) = values.map { it[names.indexOf(name)] }
        return ChartData.Ok(
            chart.x?.let { x -> col(x).map { it.label() } } ?: values.indices.map { "${it + 2}" },
            chart.series.map { s -> ChartData.Line(s, col(s).map { (it as? CellValue.Num)?.v }) },
        )
    }
}

private val NUMBER = Regex("^[+-]?(\\d+(\\.\\d*)?|\\.\\d+)([eE][+-]?\\d+)?$")

internal fun Chart.problems(sheetOf: (String) -> Sheet?): List<String> = buildList {
    if (type !in CHART_TYPES) add("type \"$type\" must be one of ${CHART_TYPES.joinToString()}")
    if ((sheet == null) == (data == null)) add("give exactly one of \"sheet\" or \"data\": a sheet id with x and series column names, or labels and series")
    if (stacked && type != "bar" && type != "area") add("stacked is for bar and area charts")
    val count: Int
    val labels: List<String>
    if (data != null) {
        count = data.series.size
        labels = data.labels
        data.series.forEach { s -> if (s.values.size != data.labels.size) add("series \"${s.name}\" has ${s.values.size} values for ${data.labels.size} labels") }
        data.series.groupingBy { it.name }.eachCount().filter { it.value > 1 }.keys.forEach { add("series \"$it\" is named twice") }
    } else if (sheet != null) {
        count = series.size
        val s = sheetOf(sheet)
        if (s == null) {
            add("sheet \"$sheet\" not found; create the sheet first with artifact_create and use the id it returns")
            return@buildList
        }
        if (x == null) add("a chart from a sheet needs \"x\": the column for the labels")
        if (series.isEmpty()) add("a chart from a sheet needs at least one series: column names in \"series\"")
        val names = s.columns.map { it.name }
        (listOfNotNull(x) + series).filter { it !in names }.forEach {
            add("column \"$it\" is not in the sheet; its columns are ${names.joinToString()}")
        }
        val got = Charts.data(this@problems, sheetOf)
        labels = (got as? ChartData.Ok)?.labels ?: emptyList()
    } else return@buildList
    if (count > MAX_SERIES) add("a chart takes at most $MAX_SERIES series (got $count); fold the rest into \"Other\" or make a second chart")
    if (type == "scatter" && count > MAX_SCATTER_SERIES) add("a scatter takes at most $MAX_SCATTER_SERIES series (got $count)")
    if (type == "pie" && count != 1) add("a pie takes one series (got $count)")
    if (labels.size > MAX_POINTS) add("a chart takes at most $MAX_POINTS points (got ${labels.size})")
    if (type == "scatter" && labels.any { !NUMBER.matches(it) }) add("a scatter needs numbers for x; \"${labels.first { !NUMBER.matches(it) }}\" is not one")
}
