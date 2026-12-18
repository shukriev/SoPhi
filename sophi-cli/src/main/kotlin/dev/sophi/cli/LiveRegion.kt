package dev.sophi.cli

class LiveRegion(
    private val out: Appendable,
    private val height: () -> Int = { 40 },
    private val width: () -> Int
) {
    private var lastLineCount = 0

    /** Runs before this region writes: the status bar uses it to redraw after a resize on the writer's thread. */
    var beforeWrite: () -> Unit = {}

    fun columns(): Int = width()

    fun rows(): Int = height()

    fun update(text: String) {
        val lines = wrap(text, width())
        beforeWrite()
        repositionForRewrite()
        out.append(lines.joinToString("\n"))
        flushIfPossible()
        lastLineCount = lines.size
    }

    fun clear() {
        beforeWrite()
        repositionForRewrite()
        flushIfPossible()
        lastLineCount = 0
    }

    // Erase-below (ESC[0J) would also wipe a pinned status row; clear only this region's own lines, from the last up.
    private fun repositionForRewrite() {
        if (lastLineCount == 0) return
        out.append("\r")
        repeat(lastLineCount - 1) { out.append("\u001b[2K\u001b[1A") }
        out.append("\u001b[2K")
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
