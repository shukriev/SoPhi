package dev.sophi.cli

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.sdk.Sophi
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jline.terminal.Size
import org.jline.terminal.impl.ExternalTerminal
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** What the pinned row shows after [bytes]: a tiny replay of the cursor moves JLine's Status uses (ESC7/ESC8, CUP, CUF, EL). */
private fun barRow(bytes: String, rows: Int, cols: Int): String {
    val cells = CharArray(cols) { ' ' }
    var row = 1; var col = 0; var savedRow = 1; var savedCol = 0
    var i = 0
    while (i < bytes.length) {
        val c = bytes[i]
        when {
            c == '\u001b' && bytes.getOrNull(i + 1) == '7' -> { savedRow = row; savedCol = col; i += 2 }
            c == '\u001b' && bytes.getOrNull(i + 1) == '8' -> { row = savedRow; col = savedCol; i += 2 }
            c == '\u001b' && bytes.getOrNull(i + 1) == '[' -> {
                var j = i + 2
                while (j < bytes.length && bytes[j] !in '@'..'~') j++
                val params = bytes.substring(i + 2, j).split(';')
                when (bytes.getOrNull(j)) {
                    'H' -> { row = params[0].toIntOrNull() ?: 1; col = (params.getOrNull(1)?.toIntOrNull() ?: 1) - 1 }
                    'C' -> col += params[0].toIntOrNull() ?: 1
                    'K' -> if (row == rows) for (k in col until cols) cells[k] = ' '
                }
                i = j + 1
            }
            else -> { if (row == rows && c >= ' ' && col < cols) cells[col] = c; if (c >= ' ') col++; i++ }
        }
    }
    return String(cells).trimEnd()
}

private class Probe(override val name: String, private val body: suspend () -> Unit) : Tool {
    override val description = "probe"
    override val parametersJson = "{}"
    override fun riskLevel(argumentsJson: String) = RiskLevel.SAFE
    override suspend fun execute(argumentsJson: String): String { body(); return "ok" }
}

/** The real bar on a JLine terminal, driven by a real TurnController turn: what a person would see on the last row. */
class StatusBarTurnTest : FunSpec({
    test("a turn's tool events show Running · tool, then Running; a sibling call's event during an open ask keeps Needs you") {
        val out = ByteArrayOutputStream()
        val term = ExternalTerminal("t", "xterm-256color", ByteArrayInputStream(ByteArray(0)), out, Charsets.UTF_8).also { it.setSize(Size(100, 24)) }
        val bar = StatusBar(term, true, { "Ask before writes" }, "off")
        bar.show(BarState(Activity.Idle, "Ask before writes", "off", null, null))
        fun row() = barRow(out.toString(Charsets.UTF_8), 24, 100)
        val seen = mutableMapOf<String, String>()
        val release = CompletableDeferred<Unit>()
        val asker = Probe("ask_probe") {
            bar.asking("answer") {
                seen["asker, waiting"] = row()
                withTimeout(5_000) { release.await() }
                seen["asker, after sibling"] = row()
            }
        }
        val sibling = Probe("sibling_probe") { seen["sibling running"] = row(); release.complete(Unit) }
        val provider = mockk<LLMProvider>()
        every { provider.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c1", "ask_probe", "{}"), ToolCall("c2", "sibling_probe", "{}")))),
            flowOf(StreamEvent.Content("done")),
        )
        val solo = Probe("solo_probe") { seen["solo running"] = row() }
        val provider2 = mockk<LLMProvider>()
        every { provider2.stream(any()) } returnsMany listOf(
            flowOf(StreamEvent.ToolCallsReady(listOf(ToolCall("c3", "solo_probe", "{}")))),
            flowOf(StreamEvent.Content("done")),
        )
        fun runtime(p: LLMProvider, vararg tools: Tool) = Sophi.runtime {
            this.provider = p; model = "qwen3-30b-a3b"; contextWindowTokens(100_000); sessionsDir = tempdir().toPath()
            confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
            tools.forEach { tool(it) }
        }
        fun turn(rt: dev.sophi.sdk.SophiRuntime) = runBlocking {
            TurnController(rt, ScriptedInputSource(emptyList()), LiveRegion(StringBuilder()) { 100 }, statusBar = bar) {}
                .runTurn(rt.sessionManager.load(rt.newSession()), "go")
        }

        val rt2 = runtime(provider2, solo)
        turn(rt2)
        seen["solo running"]!! shouldStartWith "● Running · solo_probe"
        row() shouldStartWith "● Running · Ask before writes"
        row() shouldNotContain "solo_probe"

        turn(runtime(provider, asker, sibling))
        seen["asker, waiting"]!! shouldStartWith "● Needs you · answer"
        seen["sibling running"]!! shouldStartWith "● Needs you · answer"
        seen["asker, after sibling"]!! shouldStartWith "● Needs you · answer"
        row() shouldStartWith "● Running · Ask before writes"
        bar.close()
    }
})
