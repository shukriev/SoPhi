package dev.sophi.cli

import io.kotest.matchers.shouldBe
import java.io.File

private val MARK = Regex("\uE000([a-z]+)\uE001|\uE002")

/** Normal form per spec 5.7.2: `role:text` segments joined by `|`, `''` for a blank line. */
fun dslLines(raw: String): List<String> = raw.split("\n").map { line ->
    val segs = mutableListOf<Pair<String, String>>()
    fun add(role: String, text: String) {
        if (text.isEmpty()) return
        if (segs.isNotEmpty() && segs.last().first == role) segs[segs.size - 1] = role to segs.last().second + text
        else segs += role to text
    }
    var role = "t"
    var last = 0
    for (m in MARK.findAll(line)) {
        add(role, line.substring(last, m.range.first))
        role = m.groupValues[1].ifEmpty { "t" }
        last = m.range.last + 1
    }
    add(role, line.substring(last))
    while (segs.isNotEmpty()) {
        val (r, t) = segs.last()
        val trimmed = t.trimEnd(' ')
        if (trimmed.isEmpty()) segs.removeLast() else { segs[segs.size - 1] = r to trimmed; break }
    }
    segs.joinToString("|") { "${it.first}:${it.second}" }
}

fun assertGolden(name: String, raw: String) {
    val actual = dslLines(raw)
    val file = File("src/test/resources/console/$name.dsl")
    if (System.getProperty("console.golden.update") == "true") {
        file.parentFile.mkdirs()
        file.writeText(actual.joinToString("\n") + "\n")
    } else {
        actual shouldBe file.readText().removeSuffix("\n").split("\n")
    }
}

fun <T> withDslPalette(block: () -> T): T {
    val prev = palette
    palette = Palette(Palette.Level.DSL)
    try { return block() } finally { palette = prev }
}
