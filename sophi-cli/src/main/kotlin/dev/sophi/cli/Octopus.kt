package dev.sophi.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.rendering.TextColors
import com.github.ajalt.mordant.rendering.TextStyle
import dev.sophi.cli.streaming.StreamingPhase

/** What the small octopus acts out while a turn runs. */
enum class Mood { THINK, READ, RUN, EDIT }

/**
 * SoPhi's octopus, drawn with half blocks: one text cell holds two pixels (top, bottom).
 * A big one (16 cols x 9 rows) beside the banner, a small one (10 x 5) beside the status line.
 * Nothing at all without colour (pipes, NO_COLOR).
 */
object Octopus {
    const val BIG_WIDTH = 16
    const val SMALL_WIDTH = 10

    // frames: 0 paddle A, 1 paddle B, 2 look left, 3 look right, 4 blink, 5 happy
    private val big = listOf(BIG_HEAD + BIG_LEGS_A, BIG_HEAD + BIG_LEGS_B, BIG_LEFT + BIG_LEGS_A,
        BIG_RIGHT + BIG_LEGS_B, BIG_BLINK + BIG_LEGS_A, BIG_HAPPY + BIG_LEGS_B)
    private val small = listOf(SMALL_HEAD + SMALL_LEGS_A, SMALL_HEAD + SMALL_LEGS_B, SMALL_LEFT + SMALL_LEGS_A,
        SMALL_RIGHT + SMALL_LEGS_B, SMALL_BLINK + SMALL_LEGS_A, SMALL_HAPPY + SMALL_LEGS_B)

    private val colours = mapOf(
        'o' to "#4a2c82", 's' to "#8c62c8", 'b' to "#b48ce4", 'l' to "#d0b0f4", 'w' to "#f0e2ff",
        'e' to "#1d1638", 'W' to "#ffffff", 'c' to "#f4a0c8", 'm' to "#46286e",
    )

    /** The happy big octopus for the banner; empty without colour. */
    fun big(): List<String> = render(big[5])

    /** The small octopus acting out [mood] at redraw [tick] (one tick per 100 ms); empty without colour. */
    fun small(mood: Mood, tick: Int): List<String> = render(small[frame(mood, tick)])

    fun moodFor(phase: StreamingPhase): Mood = when (phase) {
        is StreamingPhase.Generating -> Mood.THINK
        is StreamingPhase.ExecutingTool -> when (phase.toolName) {
            "bash" -> Mood.RUN
            "apply_patch", "write_file", "edit_file" -> Mood.EDIT
            else -> Mood.READ
        }
    }

    private fun frame(mood: Mood, tick: Int): Int = when (mood) {
        Mood.THINK -> if (tick % 20 < 2) 4 else (tick / 6) % 2
        Mood.READ -> if ((tick / 5) % 2 == 1) 2 else 3
        Mood.RUN -> tick % 2
        Mood.EDIT -> if ((tick / 3) % 2 == 1) 3 else 1
    }

    private fun render(px: List<String>): List<String> {
        val level = palette.level
        if (level == Palette.Level.NONE) return emptyList()
        // ANSI16 draws one magenta shape: the dark eye/mouth pixels become holes
        fun colour(c: Char): String? = if (level == Palette.Level.ANSI16 && c in "eWm") null else colours[c]
        return px.chunked(2).map { (top, bottom) ->
            val glyphs = StringBuilder()
            val out = StringBuilder()
            for (x in top.indices) {
                val t = colour(top[x]); val b = colour(bottom[x])
                val (g, fg, bg) = when {
                    t == null && b == null -> Triple(' ', null, null)
                    t == b -> Triple('█', t, null)
                    t == null -> Triple('▄', b, null)
                    b == null -> Triple('▀', t, null)
                    else -> Triple('▀', t, b)
                }
                glyphs.append(g)
                out.append(if (fg == null) g.toString() else style(level, fg, bg)(g.toString()))
            }
            if (level == Palette.Level.DSL) "oct$glyphs" else out.toString()
        }
    }

    private val styles = HashMap<Triple<Palette.Level, String, String?>, TextStyle>()

    private fun style(level: Palette.Level, fg: String, bg: String?): TextStyle = styles.getOrPut(Triple(level, fg, bg)) {
        if (level == Palette.Level.ANSI16) TextColors.magenta
        else {
            val ansi = if (level == Palette.Level.TRUECOLOR) AnsiLevel.TRUECOLOR else AnsiLevel.ANSI256
            // `fg on bg.bg` drops the background in this Mordant version; a TextStyle with both colours keeps it
            TextStyle(color = TextColors.rgb(fg, ansi).color, bgColor = bg?.let { TextColors.rgb(it, ansi).color })
        }
    }
}

/** [art] on the left, two spaces, then [text] bottom-aligned with the art's last row. No art: [text] as it is. */
fun beside(art: List<String>, artWidth: Int, text: List<String>): List<String> {
    if (art.isEmpty()) return text
    val pad = " ".repeat(artWidth)
    val rows = maxOf(art.size, text.size)
    val a = List(rows - art.size) { pad } + art
    val t = List(rows - text.size) { "" } + text
    return a.indices.map { if (t[it].isEmpty()) a[it] else a[it] + "  " + t[it] }
}

// big (16 x 18 px), from docs/superpowers/specs/octopus-sprites/v3.py
private val BIG_HEAD = listOf(
    ".....oooooo.....",
    "...oowwllbboo...",
    "..owwlllbbbbbo..",
    ".owllbbbbbbbbbo.",
    ".olbbbbbbbbbbso.",
    "oblbeebbbbeebbso",
    "obbeWebbbbeWebso",
    "obbeeebbbbeeebso",
    "obcbbbmbbmbbbcso",
    "obcbbbbmmbbbbcso",
    ".osbbbbbbbbbbso.",
    "..obbbbbbbbbbo..",
)
private val BIG_LEFT = listOf(
    ".....oooooo.....",
    "...oowwllbboo...",
    "..owwlllbbbbbo..",
    ".owllbbbbbbbbbo.",
    ".olbbbbbbbbbbso.",
    "obeebbbbbeebbbso",
    "obWeebbbbWeebbso",
    "obeeebbbbeeebbso",
    "obcbbbmbbmbbbcso",
    "obcbbbbmmbbbbcso",
    ".osbbbbbbbbbbso.",
    "..obbbbbbbbbbo..",
)
private val BIG_RIGHT = listOf(
    ".....oooooo.....",
    "...oowwllbboo...",
    "..owwlllbbbbbo..",
    ".owllbbbbbbbbbo.",
    ".olbbbbbbbbbbso.",
    "oblbeebbbbbeebso",
    "obbbeWebbbbeWeso",
    "obbbeeebbbbeeeso",
    "obcbbbmbbmbbbcso",
    "obcbbbbmmbbbbcso",
    ".osbbbbbbbbbbso.",
    "..obbbbbbbbbbo..",
)
private val BIG_BLINK = listOf(
    ".....oooooo.....",
    "...oowwllbboo...",
    "..owwlllbbbbbo..",
    ".owllbbbbbbbbbo.",
    ".olbbbbbbbbbbso.",
    "oblbbbbbbbbbbbso",
    "obbbbbbbbbbbbbso",
    "obbeeebbbbeeebso",
    "obcbbbmbbmbbbcso",
    "obcbbbbmmbbbbcso",
    ".osbbbbbbbbbbso.",
    "..obbbbbbbbbbo..",
)
private val BIG_HAPPY = listOf(
    ".....oooooo.....",
    "...oowwllbboo...",
    "..owwlllbbbbbo..",
    ".owllbbbbbbbbbo.",
    ".olbbbbbbbbbbso.",
    "oblbebbbbbbebbso",
    "obbebebbbbebebso",
    "obbbbbbbbbbbbbso",
    "obcbbbmbbmbbbcso",
    "obcbbbbmmbbbbcso",
    ".osbbbbbbbbbbso.",
    "..obbbbbbbbbbo..",
)
private val BIG_LEGS_A = listOf(
    ".obbsbbbbbbsbbo.",
    "obbo.obbbbo.obbo",
    "obo..obo.obo..bo",
    "obo..obo.obo.obo",
    "oobo.obo..obooo.",
    ".oo...oo...oo...",
)
private val BIG_LEGS_B = listOf(
    ".obbsbbbbbbsbbo.",
    ".obbo.obbo.obbo.",
    "..obo.obo.obo.o.",
    "..obo.obo..obo..",
    ".obo..oboo..obo.",
    "..oo...oo...oo..",
)
// small (10 x 10 px), from small2.py
private val SMALL_HEAD = listOf(
    "...oooo...",
    ".oowwlbbo.",
    "owwlbbbbso",
    "olbebbebso",
    "obbebbebso",
    "ocbbmmbcso",
    ".obbbbbbo.",
)
private val SMALL_LEFT = listOf(
    "...oooo...",
    ".oowwlbbo.",
    "owwlbbbbso",
    "olebbebbso",
    "obebbebbso",
    "ocbbmmbcso",
    ".obbbbbbo.",
)
private val SMALL_RIGHT = listOf(
    "...oooo...",
    ".oowwlbbo.",
    "owwlbbbbso",
    "olbbebbeso",
    "obbbebbeso",
    "ocbbmmbcso",
    ".obbbbbbo.",
)
private val SMALL_BLINK = listOf(
    "...oooo...",
    ".oowwlbbo.",
    "owwlbbbbso",
    "olbbbbbbso",
    "obeebbeeso",
    "ocbbmmbcso",
    ".obbbbbbo.",
)
private val SMALL_HAPPY = listOf(
    "...oooo...",
    ".oowwlbbo.",
    "owwlbbbbso",
    "olbebbebso",
    "obebeebeso",
    "ocbbmmbcso",
    ".obbbbbbo.",
)
private val SMALL_LEGS_A = listOf(
    "obbsbbsbbo",
    "obo.oo.obo",
    "o.o.oo.o.o",
)
private val SMALL_LEGS_B = listOf(
    "obbsbbsbbo",
    ".obo..obo.",
    "..o.oo.o..",
)
