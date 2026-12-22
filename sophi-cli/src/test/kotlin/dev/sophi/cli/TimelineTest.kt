package dev.sophi.cli

import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.undo.FileMove
import dev.sophi.core.undo.FileRestorer
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.ZoneOffset
import kotlin.io.path.exists
import kotlin.io.path.writeText

class TimelineTest : FunSpec({
    fun e(id: String, role: EntryRole, content: String, minute: Int, meta: Map<String, String> = emptyMap()) =
        SessionEntry(id, null, role, content, timestamp = minute * 60_000L, metadata = meta)

    test("rows list turns, tool calls, file changes and restores with times") {
        val calls = """[{"id":"c1","name":"edit_file","argumentsJson":"{\"path\":\"src/A.kt\",\"text\":\"x\"}"},{"id":"c2","name":"bash","argumentsJson":"{}"}]"""
        val branch = listOf(
            e("u1", EntryRole.USER, "fix the bug\nplease", 61),
            e("r1", EntryRole.ASSISTANT, "", 62, mapOf("replay" to "false", "toolCalls" to calls, "checkpoint" to "abc")),
            e("t1", EntryRole.TOOL_RESULT, "ok", 62, mapOf("replay" to "false", "toolCallId" to "c1")),
            e("a1", EntryRole.ASSISTANT, "Fixed it.", 63),
            e("m1", EntryRole.ASSISTANT, "Files restored to before entry r1.", 64, mapOf("replay" to "false", "restoredTo" to "r1")),
            e("g1", EntryRole.ASSISTANT, "[goal file changes]", 65, mapOf("replay" to "false", "moves" to "[]")),
        )
        timelineRows(branch, ZoneOffset.UTC).map { it.entryId to it.line } shouldBe listOf(
            "u1" to "01:01  you: fix the bug",
            "r1" to "01:02    tools: edit_file src/A.kt, bash  [files]",
            "a1" to "01:03    sophi: Fixed it.",
            "m1" to "01:04  files restored to before #2",
            "g1" to "01:05    [goal file changes]  [files]",
        )
    }

    val output = mutableListOf<String>()
    beforeTest { output.clear() }

    fun handler(sm: FileSessionManager, vararg answers: Boolean) = SlashHandler(
        sm, null, AgentConfig(model = "m"), fileRestorer = FileRestorer(null),
        input = ScriptedInputSource(emptyList(), answers.toList())
    ) { output.add(it) }

    test("/timeline lists rows and /timeline <n> offers to undo what changed after it") {
        val dir = tempdir().toPath()
        val original = dir.resolve("a.txt")
        val moved = dir.resolve("a.txt.moved").also { it.writeText("a") }
        val sm = FileSessionManager(tempdir().toPath())
        val s = AgentSession(id = "s1")
        s.append(EntryRole.USER, "hello")
        s.append(EntryRole.ASSISTANT, "hi")
        s.append(EntryRole.USER, "tidy")
        s.append(EntryRole.ASSISTANT, "", mapOf("replay" to "false", "toolCalls" to "[]",
            "moves" to Json.encodeToString(listOf(FileMove(original.toString(), moved.toString())))))
        sm.save(s)
        val h = handler(sm, true)

        h.handle("/timeline", s)
        output.joinToString("\n") shouldContain "1  "
        output.joinToString("\n") shouldContain "you: tidy"

        output.clear()
        h.handle("/timeline 2", s)
        output.joinToString("\n") shouldContain "sophi: hi"
        output.joinToString("\n") shouldContain "Restore these files?"
        output.last() shouldBe "Restored."
        original.exists() shouldBe true
    }

    test("/timeline <n> past the end says so") {
        val sm = FileSessionManager(tempdir().toPath())
        val s = AgentSession(id = "s2").also { it.append(EntryRole.USER, "hello"); sm.save(it) }
        handler(sm).handle("/timeline 9", s)
        output shouldBe listOf("No row 9. /timeline lists them.")
    }

    test("/timeline <n> with nothing after it says so") {
        val sm = FileSessionManager(tempdir().toPath())
        val s = AgentSession(id = "s3").also { it.append(EntryRole.USER, "hello"); sm.save(it) }
        handler(sm).handle("/timeline 1", s)
        output.last() shouldBe "No file changes after this point."
    }
})
