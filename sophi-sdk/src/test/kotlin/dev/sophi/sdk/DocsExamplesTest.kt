package dev.sophi.sdk

// docs/sdk.md imports, verbatim.
import dev.sophi.sdk.Sophi
import dev.sophi.ai.providers.buildOpenAiCompatProvider
import dev.sophi.ai.providers.buildClaudeProvider
import java.nio.file.Path
// README.md imports, verbatim.
import dev.sophi.core.agent.TurnEvent
import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.ai.api.ToolCall
import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.MessageRole
import io.mockk.every
import io.mockk.mockk
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.io.File

// docs/sdk.md example 3, verbatim: example 1 registers it.
class MyCustomTool : dev.sophi.core.tools.Tool {
    override val name = "my_tool"
    override val description = "Does something useful"
    override val parametersJson = """{"type":"object","properties":{}}"""
    override suspend fun execute(argumentsJson: String): String = "result"
}

/**
 * Each ```kotlin block of docs/sdk.md, verbatim; the first test fails when the doc and this file drift.
 * Extra lines only: a temp sessions dir, and a fake provider set after the doc's real one.
 */
class DocsExamplesTest : FunSpec({
    test("every line of every kotlin block in docs/sdk.md is in this test") {
        val here = File("src/test/kotlin/dev/sophi/sdk/DocsExamplesTest.kt").readLines().map { it.trim() }.toSet()
        val blocks = Regex("```kotlin\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .findAll(File("../docs/sdk.md").readText()).map { it.groupValues[1] }.toList()
        blocks.size shouldBe 3
        blocks.flatMap { it.lines() }.map { it.trim() }.filter { it.isNotEmpty() }.filterNot { it in here } shouldBe emptyList()
    }

    test("every line of the java block in docs/sdk.md is in SophiJavaTest") {
        val there = File("src/test/java/dev/sophi/sdk/SophiJavaTest.java").readLines().map { it.trim() }.toSet()
        val block = Regex("```java\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .findAll(File("../docs/sdk.md").readText()).single().groupValues[1]
        block.lines().map { it.trim() }.filter { it.isNotEmpty() }.filterNot { it in there } shouldBe emptyList()
    }

    test("docs/sdk.md example 1 compiles and runs") {
        val runtime = Sophi.runtime {
            sessionsDir = tempdir().toPath()
            // any LLMProvider; here a local OpenAI-compatible server (LM Studio on :1234, llama.cpp on :8080)
            provider = buildOpenAiCompatProvider(baseUrl = "http://localhost:1234/v1", apiKey = null, model = "qwen3-8b")
            provider = JavaFakes.replying("v1.2 added the doctor command.")
            model = "qwen3-8b"
            systemPrompt = "You are a build assistant."
            contextWindowTokens(32_768)              // required: your model's context window, in tokens

            builtinTools(root = Path.of("").toAbsolutePath()) // read_file, grep, bash, ...
            tool(MyCustomTool())                     // implement dev.sophi.core.tools.Tool
            grants(setOf("bash"))                    // tool names this runtime may use without confirmation
        }

        val sessionId = runtime.newSession(title = "release-check")
        val reply = runtime.turn(sessionId, "What changed since the last tag?")
        reply shouldBe "v1.2 added the doctor command."
    }

    // Compiled, not run: running it needs ANTHROPIC_API_KEY. Example 1 covers the runtime path.
    test("docs/sdk.md example 2 compiles") {
        @Suppress("UNUSED_VARIABLE") val example: () -> SophiRuntime = {
            val runtime = Sophi.runtime {
                val claudeModel = "<the Claude model id you chose>"   // required: SoPhi has no default model
                provider = buildClaudeProvider(apiKey = checkNotNull(System.getenv("ANTHROPIC_API_KEY")), model = claudeModel)
                model = claudeModel
                systemPrompt = "You are a build assistant."
                contextWindowTokens(200_000)
            }
            runtime
        }
    }

    test("every line of the kotlin block in README.md is in this test") {
        val here = File("src/test/kotlin/dev/sophi/sdk/DocsExamplesTest.kt").readLines().map { it.trim() }.toSet()
        val block = Regex("```kotlin\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .findAll(File("../README.md").readText()).single().groupValues[1]
        // `suspend fun main() {` becomes readmeExample's header below.
        block.lines().map { it.trim() }.filter { it.isNotEmpty() && it != "suspend fun main() {" }.filterNot { it in here } shouldBe emptyList()
    }

    test("README.md example runs: bash runs git without asking, and the answer streams") {
        val rounds = listOf<LLMResponse>(
            LLMResponse.ToolUse(listOf(ToolCall("c1", "bash", """{"command":"git describe --tags --abbrev=0"}""")), TokenUsage(1, 0)),
            LLMResponse.Text("Since the last tag: the doctor command.", TokenUsage(1, 1)),
        )
        val requests = mutableListOf<CompletionRequest>()
        val fake = mockk<LLMProvider>()
        every { fake.stream(any()) } answers { requests += firstArg<CompletionRequest>(); rounds[requests.size - 1].toStreamFlow() }
        val printed = readmeExample(tempdir().toPath(), fake)

        printed shouldBe "Since the last tag: the doctor command."
        // The model saw git's real answer, not a denial: bash ran ungated.
        val lastTag = ProcessBuilder("git", "describe", "--tags", "--abbrev=0").start().inputStream.bufferedReader().readText().trim()
        val toolResult = requests[1].messages.single { it.role == MessageRole.TOOL }.content
        (lastTag.isNotEmpty() && lastTag in toolResult) shouldBe true
    }

    test("docs/sdk.md example 3 compiles and runs") {
        MyCustomTool().execute("{}") shouldBe "result"
    }
})

/** README.md's example, verbatim; extra lines only: a temp sessions dir, the fake provider, and capturing what it prints. */
private suspend fun readmeExample(sessions: Path, fake: LLMProvider): String {
    val out = StringBuilder()
    fun print(text: String) { out.append(text) }
    val runtime = Sophi.runtime {
        sessionsDir = sessions
        provider = buildOpenAiCompatProvider(baseUrl = "http://localhost:11434/v1", apiKey = null, model = "qwen3:8b")
        provider = fake
        model = "qwen3:8b"
        contextWindowTokens(32_768)                    // required: your model's context window
        builtinTools(root = Path.of("").toAbsolutePath()) // files, grep, bash, ...
        grants(setOf("bash"))                          // let it run git without asking
    }
    val sessionId = runtime.newSession(title = "release-check")
    runtime.streamTurn(sessionId, "What changed since the last tag?") { if (it is TurnEvent.Token) print(it.text) }
    runtime.close()
    return out.toString()
}
