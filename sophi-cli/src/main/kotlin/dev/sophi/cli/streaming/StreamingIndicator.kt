package dev.sophi.cli.streaming

import dev.sophi.cli.Role
import dev.sophi.cli.argSummary
import dev.sophi.cli.paint
import java.time.Instant
import java.util.Locale

object StreamingIndicator {
    private val animationFrames = listOf(
        "⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏"
    )

    fun getAnimationFrames(): List<String> = animationFrames

    fun renderSpinner(phase: StreamingPhase, frameIndex: Int = 0, now: Instant = Instant.now()): String {
        val frame = animationFrames[frameIndex % animationFrames.size]
        val elapsed = String.format(Locale.ROOT, "%.1f", phase.elapsedSeconds(now))
        return when (phase) {
            is StreamingPhase.Generating ->
                frame + " " + paint(Role.M, "Thinking · ${phase.tokenCount + phase.reasoningTokenCount} tokens · ${elapsed}s")
            is StreamingPhase.ExecutingTool ->
                frame + " " + paint(Role.TOOL, phase.toolName) + "  " + paint(Role.M, argSummary(phase.argsJson)) + "   " + paint(Role.F, "${elapsed}s")
        }
    }

    fun renderError(phase: StreamingPhase, tokenCount: Int): String {
        val elapsed = String.format(Locale.ROOT, "%.1f", phase.elapsedSeconds())
        return paint(Role.DEL, "✗ Generation failed ($tokenCount tokens received, ${elapsed}s)")
    }
}
