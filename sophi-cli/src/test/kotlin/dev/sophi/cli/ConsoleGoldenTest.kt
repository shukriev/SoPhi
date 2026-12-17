package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import dev.sophi.cli.streaming.StreamingTurnPresenter
import dev.sophi.core.agent.TurnEvent
import java.io.File
import java.time.Instant

class ConsoleGoldenTest : FunSpec({
    test("tool-rows") {
        withDslPalette {
            var t = Instant.EPOCH
            val p = StreamingTurnPresenter(now = { t })
            val lines = mutableListOf<String>()
            fun feed(e: TurnEvent) { (p.feed(e) as? StreamingTurnPresenter.Rendered.ToolLine)?.let { lines += it.text } }
            fun tool(name: String, args: String, result: String, ms: Long, err: Boolean = false) {
                feed(TurnEvent.ToolCallStarted(name, args)); feed(TurnEvent.ToolCallFinished(name, result, err, ms, args))
            }
            feed(TurnEvent.ReasoningToken("a")); t = t.plusMillis(2400); feed(TurnEvent.ReasoningToken("b"))
            tool("grep", """{"pattern":"@PostMapping(\"/login\")"}""", "api/src/main/kotlin/acme/auth/LoginController.kt:31", 100)
            tool("read_file", """{"path":"LoginController.kt"}""", "", 0)
            tool("glob", """{"pattern":"**/*RateLimit*.kt"}""", "no matches", 0)
            tool("bash", """{"command":"./gradlew :api:test"}""", "1 failure", 38_000, err = true)
            assertGolden("tool-rows", lines.joinToString("\n"))
        }
    }

    test("no golden contains an emoji") {
        val bad = File("src/test/resources/console").listFiles { f -> f.extension == "dsl" }.orEmpty().flatMap { f ->
            f.readText().codePoints().toArray()
                .filter { (it in 0x1F300..0x1FAFF || it in 0x2600..0x27BF) && it != 0x2713 && it != 0x2717 }
                .map { "${f.name}: U+%04X".format(it) }
        }
        bad.shouldBeEmpty()
    }

    test("header") {
        withDslPalette {
            assertGolden("header", header("1.2.1", "local · qwen3-30b-a3b on LM Studio", "New session · ~/code/acme-api",
                listOf("Memory · 412 facts", "Skills · 23", "MCP · 2 servers connected"), 112))
        }
    }
})
