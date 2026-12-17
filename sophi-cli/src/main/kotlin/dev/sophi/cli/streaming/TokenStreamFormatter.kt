package dev.sophi.cli.streaming

import dev.sophi.cli.Role
import dev.sophi.cli.paint
import java.util.Locale

object TokenStreamFormatter {
    fun formatTokenCount(phase: StreamingPhase): String {
        val elapsed = String.format(Locale.ROOT, "%.1f", phase.elapsedSeconds())
        return when (phase) {
            is StreamingPhase.Generating ->
                "(${phase.tokenCount + phase.reasoningTokenCount} tokens, ${elapsed}s)"
            is StreamingPhase.ExecutingTool -> "(${elapsed}s)"
        }
    }

    /** Renders the reasoning buffer (dimmed) ahead of the content buffer, alongside a live token/latency footer. */
    fun renderTokenStream(phase: StreamingPhase, reasoningText: String, contentText: String): String {
        return when (phase) {
            is StreamingPhase.Generating -> buildString {
                if (reasoningText.isNotEmpty()) {
                    append(paint(Role.F, reasoningText))
                    append("\n")
                }
                append(contentText)
                append("\n")
                append(formatTokenCount(phase))
            }
            is StreamingPhase.ExecutingTool -> "${phase.toolName}… ${formatTokenCount(phase)}"
        }
    }
}
