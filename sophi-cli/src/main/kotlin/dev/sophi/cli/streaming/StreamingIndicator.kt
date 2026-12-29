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

    fun renderSpinner(phase: StreamingPhase, frameIndex: Int = 0, now: Instant = Instant.now(), width: Int = Int.MAX_VALUE): String {
        val frame = animationFrames[frameIndex % animationFrames.size]
        val elapsed = String.format(Locale.ROOT, "%.1f", phase.elapsedSeconds(now))
        return when (phase) {
            is StreamingPhase.Generating ->
                frame + " " + paint(Role.M, "Thinking · ${phase.tokenCount + phase.reasoningTokenCount} tokens · ${elapsed}s")
            is StreamingPhase.ExecutingTool -> {
                val tail = "${elapsed}s"
                val name = cutTo(phase.toolName, (width - 1 - 1 - 2 - 3 - tail.length).coerceAtLeast(1))
                val room = (width - 1 - 1 - name.length - 2 - 3 - tail.length).coerceAtLeast(0)
                frame + " " + paint(Role.TOOL, name) + "  " + paint(Role.M, cutTo(argSummary(phase.argsJson), room)) + "   " + paint(Role.F, tail)
            }
        }
    }

    private fun cutTo(s: String, n: Int) = if (s.length <= n) s else if (n <= 1) s.take(n) else s.take(n - 1) + "…"

    fun renderError(phase: StreamingPhase, tokenCount: Int): String {
        val elapsed = String.format(Locale.ROOT, "%.1f", phase.elapsedSeconds())
        return paint(Role.DEL, "✗ Generation failed ($tokenCount tokens received, ${elapsed}s)")
    }
}
