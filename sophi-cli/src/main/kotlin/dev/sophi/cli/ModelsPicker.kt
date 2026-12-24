package dev.sophi.cli

import dev.sophi.sdk.ModelSetup

/** The group `/models` shows when no setup is saved: the session's own server. */
const val THIS_SESSION = "(this session)"

/** One setup and the models its server lists now; [error] when it couldn't be asked (then [models] is empty). */
data class SetupModels(val setup: ModelSetup, val models: List<String>, val error: String?)

/** What `/models` lists and switches; the CLI implements it in [SophiCli]. */
interface ModelsHost {
    suspend fun list(): List<SetupModels>
    /** The setup the session is on (null: none) and the model turns run with. */
    fun current(): Pair<String?, String>
    /** Switches the session to [model] of [setup]; the reason when it can't, and then nothing changed. */
    suspend fun switch(setup: String, model: String): String?
}

/** A heading, an error or a model ([pick]: setup to model). */
private class Row(val text: String, val pick: Pair<String, String>? = null, val heading: Boolean = false, val here: Boolean = false)

private fun rows(groups: List<SetupModels>, current: Pair<String?, String>): List<Row> = groups.flatMap { g ->
    val name = g.setup.name
    val on = name == (current.first ?: THIS_SESSION)
    listOf(Row("$name  ${g.setup.baseUrl ?: g.setup.provider}", heading = true)) + when {
        g.error != null -> listOf(Row("(couldn't reach: ${g.error})"))
        g.models.isEmpty() -> listOf(Row("(no models)"))
        else -> g.models.map { m -> Row(m, name to m, here = on && m == current.second) }
    }
}

private fun onlySession(groups: List<SetupModels>) = groups.singleOrNull()?.setup?.name == THIS_SESSION
private const val HINT = "sophi setup add saves more"

/** `/models` without a terminal menu: headings, and the models numbered for `/models <n>`. */
internal fun modelsListText(groups: List<SetupModels>, current: Pair<String?, String>): String {
    var n = 0
    val lines = rows(groups, current).map { r ->
        when {
            r.heading -> r.text
            r.pick == null -> "    ${r.text}"
            else -> "  ${++n} ${if (r.here) "●" else " "} ${r.text}"
        }
    }
    return (lines + listOfNotNull(HINT.takeIf { onlySession(groups) }, "/models <n> or /models <setup>/<model> switches")).joinToString("\n")
}

/** `3` (the third model of [modelsListText]) or `work/gpt` (a model id may hold more `/`); null when it names nothing listed. */
internal fun parseModelsArg(arg: String, groups: List<SetupModels>): Pair<String, String>? {
    arg.toIntOrNull()?.let { n -> return rows(groups, null to "").mapNotNull { it.pick }.getOrNull(n - 1) }
    val setup = arg.substringBefore('/', "")
    val model = arg.substringAfter('/', "")
    return if (model.isNotEmpty() && groups.any { it.setup.name == setup }) setup to model else null
}

/** The `/models` menu: Up and Down move between models (skipping headings and errors), Enter picks one. */
class ModelsPicker(
    private val groups: List<SetupModels>,
    current: Pair<String?, String>,
    private val width: () -> Int,
    private val height: () -> Int,
) : MenuScreen {
    private val rows = rows(groups, current)
    private val pickable = rows.indices.filter { rows[it].pick != null }
    private var cursor = rows.indexOfFirst { it.here }.takeIf { it >= 0 } ?: pickable.firstOrNull() ?: 0

    var chosen: Pair<String, String>? = null
        private set

    override suspend fun onKey(k: TurnKey) {
        when (k) {
            TurnKey.Up -> pickable.lastOrNull { it < cursor }?.let { cursor = it }
            TurnKey.Down -> pickable.firstOrNull { it > cursor }?.let { cursor = it }
            TurnKey.Enter -> chosen = rows.getOrNull(cursor)?.pick
            else -> {}
        }
    }

    override fun onEsc(): Boolean = true
    override fun finished(): Boolean = chosen != null

    override fun render(): String = buildString {
        val w = minOf(width(), 112).coerceAtLeast(0)
        val footer = listOfNotNull(HINT.takeIf { onlySession(groups) }, "↑↓ move · Enter switch · Esc close")
        val room = height() - 1 - footer.size
        if (room < 1) return paint(Role.P, cut("Models", w)) + if (height() >= 2) "\n" + paint(Role.F, cut("(terminal too short — make it taller, or Esc)", w)) else ""
        appendLine(paint(Role.P, cut("Models", w)))
        val count = room.coerceAtMost(rows.size)
        val first = windowStart(cursor, count, rows.size)
        rows.subList(first, first + count).forEachIndexed { i, r ->
            val line = when {
                r.heading -> paint(Role.F, cut("  ${r.text}", w))
                r.pick == null -> paint(Role.F, cut("      ${r.text}", w))
                first + i == cursor -> "  " + paint(Role.P, "›") + " " + paint(Role.CODE, cut((if (r.here) "● " else "  ") + r.text, (w - 4).coerceAtLeast(0)))
                else -> cut("    " + (if (r.here) "● " else "  ") + r.text, w)
            }
            appendLine(line)
        }
        append(footer.joinToString("\n") { paint(Role.F, cut(it, w)) })
    }
}
