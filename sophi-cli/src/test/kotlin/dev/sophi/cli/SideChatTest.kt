package dev.sophi.cli

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.StreamEvent
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf

class SideChatTest : FunSpec({
    fun e(id: String, role: EntryRole, meta: Map<String, String> = emptyMap()) = SessionEntry(id, null, role, id, 0, meta)

    test("the seed keeps the last replayable entries only") {
        val branch = listOf(
            e("u1", EntryRole.USER), e("r1", EntryRole.ASSISTANT, mapOf("replay" to "false")),
            e("a1", EntryRole.ASSISTANT), e("u2", EntryRole.USER), e("a2", EntryRole.ASSISTANT),
        )
        sideSeed(branch, keep = 2).map { it.id } shouldBe listOf("u2", "a2")
        sideSeed(branch).map { it.id } shouldBe listOf("u1", "a1", "u2", "a2")
    }

    test("the undo record merges the side rounds that changed files into one, so one /undo reverts them all") {
        val side = listOf(
            e("u", EntryRole.USER),
            e("r1", EntryRole.ASSISTANT, mapOf("replay" to "false", "toolCalls" to "[]", "checkpoint" to "abc", "checkpointMs" to "3", "outsideCommands" to "[\"x\"]")),
            e("r2", EntryRole.ASSISTANT, mapOf("replay" to "false", "toolCalls" to "[]", "outsideCommands" to "[\"z\"]")),
            e("r3", EntryRole.ASSISTANT, mapOf("replay" to "false", "moves" to "[{\"from\":\"/a\",\"to\":\"/b\"}]")),
            e("r4", EntryRole.ASSISTANT, mapOf("replay" to "false", "checkpoint" to "def", "checkpointMs" to "4", "moves" to "[{\"from\":\"/c\",\"to\":\"/d\"}]", "outsideCommands" to "[\"y\"]")),
        )
        sideUndoRecord(side) shouldBe mapOf(
            "replay" to "false", "checkpoint" to "abc", "checkpointMs" to "3",
            "moves" to "[{\"from\":\"/a\",\"to\":\"/b\"},{\"from\":\"/c\",\"to\":\"/d\"}]",
            "outsideCommands" to "[\"x\",\"z\",\"y\"]",
        )
        sideUndoRecord(side.take(3)) shouldBe mapOf("replay" to "false", "checkpoint" to "abc", "checkpointMs" to "3", "outsideCommands" to "[\"x\",\"z\"]")
        sideUndoRecord(side.take(1)) shouldBe null
    }

    test("/side answers with the chat's recent context and leaves the chat and session list untouched") {
        val provider = mockk<LLMProvider>()
        val requests = mutableListOf<CompletionRequest>()
        every { provider.stream(capture(requests)) } returns flowOf(StreamEvent.Content("side answer"))
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(tempdir().toPath()), provider = provider,
            terminal = com.github.ajalt.mordant.terminal.Terminal(),
            input = ScriptedInputSource(emptyList())
        ))
        val main = cli.session
        main.append(EntryRole.USER, "the secret word is pineapple")
        main.append(EntryRole.ASSISTANT, "noted")
        cli.runtime.sessionManager.save(main)
        val before = cli.runtime.sessionManager.load(main.id).entries.size
        val sessionsBefore = cli.runtime.sessionManager.list().map { it.id }

        val input = ScriptedInputSource(listOf("/side what was the word?", "exit"))
        val rendered = mutableListOf<String>()
        val controller = TurnController(cli.runtime, input, LiveRegion(StringBuilder()) { 80 }) { rendered.add(it) }
        val slash = SlashHandler(cli.runtime.sessionManager, null, cli.runtime.config) { rendered.add(it) }
        TuiEngine(controller, slash, input).run(main)

        rendered.joinToString("\n") shouldContain "side answer"
        requests.last().messages.joinToString("\n") { it.content } shouldContain "pineapple"
        requests.last().messages.joinToString("\n") { it.content } shouldContain "what was the word?"
        cli.runtime.sessionManager.load(main.id).entries.size shouldBe before
        cli.runtime.sessionManager.list().map { it.id } shouldBe sessionsBefore
    }

    test("/side alone prints usage") {
        val provider = mockk<LLMProvider>()
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(tempdir().toPath()), provider = provider,
            terminal = com.github.ajalt.mordant.terminal.Terminal(),
            input = ScriptedInputSource(emptyList())
        ))
        val input = ScriptedInputSource(listOf("/side", "exit"))
        val rendered = mutableListOf<String>()
        val controller = TurnController(cli.runtime, input, LiveRegion(StringBuilder()) { 80 }) { rendered.add(it) }
        TuiEngine(controller, SlashHandler(cli.runtime.sessionManager, null, cli.runtime.config) { rendered.add(it) }, input).run(cli.session)
        rendered shouldBe listOf("Usage: /side <question>")
    }
})
