package dev.sophi.core.agent

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.core.reports.ReportSource
import dev.sophi.core.reports.TurnEvidence
import dev.sophi.core.reports.checkCitations
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.session.SessionManager
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain as strContain
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.currentCoroutineContext

class AgentLoopTurnEvidenceTest : FunSpec({
    val config = AgentConfig(model = "m", systemPrompt = "s")

    class FakeRead : Tool {
        override val name = "read_file"
        override val description = "read"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "max 5"
    }

    class FakeFetch : Tool {
        override val name = "fetch_url"
        override val description = "fetch"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String) = "page text"
    }

    class Probe : Tool {
        var ran = false
        var seen: List<SessionEntry>? = null
        var later: List<SessionEntry>? = null
        override val name = "probe"
        override val description = "probe"
        override val parametersJson = "{}"
        override suspend fun execute(argumentsJson: String): String {
            ran = true
            seen = currentCoroutineContext()[TurnEvidence]?.entries?.invoke()
            Thread.sleep(5)
            later = currentCoroutineContext()[TurnEvidence]?.entries?.invoke()
            return "probed"
        }
    }

    fun loop(probe: Probe, vararg rounds: LLMResponse): AgentLoop {
        val p = mockk<LLMProvider>()
        val sm = mockk<SessionManager>()
        var n = 0
        every { p.stream(any()) } answers { rounds[(n++).coerceAtMost(rounds.size - 1)].toStreamFlow() }
        every { sm.save(any()) } just Runs
        return AgentLoop(p, ToolRegistry().register(FakeRead()).register(FakeFetch()).register(probe), sm, contextWindowTokens = 100_000)
    }

    fun use(vararg c: ToolCall) = LLMResponse.ToolUse(c.toList(), TokenUsage(1, 0))
    val done = LLMResponse.Text("done", TokenUsage(1, 1))
    val read = ToolCall("r1", "read_file", """{"path":"/tmp/notes.txt"}""")
    val probeCall = ToolCall("p1", "probe", "{}")

    test("a tool sees the earlier rounds of its own turn, before the turn is saved") {
        val probe = Probe()
        loop(probe, use(read), use(probeCall), done).turn(AgentSession("s"), "go", config) {}
        probe.seen!!.filter { it.role == EntryRole.TOOL_RESULT }.map { it.content } shouldBe listOf("max 5")
        probe.seen!!.any { it.metadata["toolCalls"]?.contains("\"read_file\"") == true } shouldBe true
    }

    test("the evidence includes entries already in the session") {
        val probe = Probe()
        val session = AgentSession("s").also { it.append(EntryRole.TOOL_RESULT, "old", emptyMap()) }
        loop(probe, use(probeCall), done).turn(session, "go", config) {}
        probe.seen!!.map { it.content } shouldContain "old"
    }

    test("the turn persists exactly as before") {
        val probe = Probe()
        val session = loop(probe, use(read), use(probeCall), done).turn(AgentSession("s"), "go", config) {}
        session.entries.map { it.role } shouldBe listOf(
            EntryRole.USER, EntryRole.ASSISTANT, EntryRole.TOOL_RESULT, EntryRole.ASSISTANT, EntryRole.TOOL_RESULT, EntryRole.ASSISTANT)
        session.entries.none { it.id.startsWith("pending-") } shouldBe true
    }

    test("callTool has no TurnEvidence (called inside a turn it would inherit the outer one)") {
        val probe = Probe()
        loop(probe, done).callTool(AgentSession("s"), "probe", "{}")
        probe.ran shouldBe true
        probe.seen shouldBe null
    }

    test("pending entries have the shapes checkCitations reads") {
        val probe = Probe()
        loop(probe, use(read), use(probeCall), done).turn(AgentSession("s"), "go", config) {}
        checkCitations("The cap is 5 [1].", listOf(ReportSource(1, "/tmp/notes.txt")), probe.seen!!) shouldBe emptyList()
    }

    test("a call in the same round as the probe is seen without its result: the result is recorded after the whole round ran") {
        val probe = Probe()
        val fetch = ToolCall("f1", "fetch_url", """{"url":"https://x.io"}""")
        loop(probe, use(fetch, probeCall), done).turn(AgentSession("s"), "go", config) {}
        probe.seen!!.none { it.role == EntryRole.TOOL_RESULT } shouldBe true
        checkCitations("A claim [1].", listOf(ReportSource(1, "https://x.io")), probe.seen!!)
            .single() strContain "was never fetched"
    }

    test("two snapshots of the same pending round carry the same timestamps") {
        val probe = Probe()
        loop(probe, use(read), use(probeCall), done).turn(AgentSession("s"), "go", config) {}
        fun stamps(l: List<SessionEntry>) = l.filter { it.id.startsWith("pending-") }.map { it.timestamp }
        stamps(probe.seen!!).isNotEmpty() shouldBe true
        stamps(probe.later!!) shouldBe stamps(probe.seen!!)
    }
})
