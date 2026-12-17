package dev.sophi.cli

class LiveRegion(
    private val out: Appendable,
    private val width: () -> Int
) {
    private var lastLineCount = 0

    fun columns(): Int = width()

    fun update(text: String) {
        val lines = wrap(text, width())
        repositionForRewrite()
        out.append(lines.joinToString("\n"))
        flushIfPossible()
        lastLineCount = lines.size
    }

    fun clear() {
        repositionForRewrite()
        flushIfPossible()
        lastLineCount = 0
    }

    private fun repositionForRewrite() {
        if (lastLineCount == 0) return
        out.append("\r")
        if (lastLineCount > 1) out.append("[${lastLineCount - 1}A")
        out.append("[0J")
    }

    private fun flushIfPossible() {
        if (out is java.io.Flushable) out.flush()
    }

    private fun wrap(text: String, width: Int): List<String> {
        val safeWidth = width.coerceAtLeast(1)
        return text.split("\n")
            .flatMap { line -> if (plainWidth(line) <= safeWidth) listOf(line) else chunkVisible(line, safeWidth) }
            .ifEmpty { listOf("") }
    }

    /** Splits [line] every [width] visible characters; an escape sequence is never cut and counts as zero width. */
    private fun chunkVisible(line: String, width: Int): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var visible = 0
        var i = 0
        while (i < line.length) {
            val esc = if (line[i] == '\u001b') ESCAPE.matchAt(line, i) else null
            if (esc != null) { cur.append(esc.value); i += esc.value.length; continue }
            if (visible == width) { out.add(cur.toString()); cur.clear(); visible = 0 }
            cur.append(line[i]); visible++; i++
        }
        out.add(cur.toString())
        return out
    }

    private companion object {
        val ESCAPE = Regex("\u001b\\[[0-9;?]*[ -/]*[@-~]")
    }
}
