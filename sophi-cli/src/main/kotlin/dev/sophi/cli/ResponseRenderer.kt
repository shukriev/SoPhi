package dev.sophi.cli

import com.github.ajalt.mordant.rendering.TextStyles

object ResponseRenderer {
    private val codeFenceRegex = Regex("```[a-zA-Z0-9]*\\n([\\s\\S]*?)```")
    private val boldRegex = Regex("\\*\\*(.+?)\\*\\*")

    fun renderText(raw: String): String {
        var text = codeFenceRegex.replace(raw) { match ->
            match.groupValues[1].trimEnd('\n')
                .lineSequence()
                .joinToString("\n") { line -> paint(Role.F, "│ ") + line }
        }
        text = boldRegex.replace(text) { match -> TextStyles.bold(match.groupValues[1]) }
        return text
    }
}
