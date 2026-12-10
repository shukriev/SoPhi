package dev.sophi.sdk

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe

// docs/sdk.md example 3, verbatim: example 1 registers it.
private class MyCustomTool : dev.sophi.core.tools.Tool {
    override val name = "my_tool"
    override val description = "Does something useful"
    override val parametersJson = """{"type":"object","properties":{}}"""
    override suspend fun execute(argumentsJson: String): String = "result"
}

/** Each ```kotlin block of docs/sdk.md, verbatim but for the provider (a fake) and paths (a temp dir). */
class DocsExamplesTest : FunSpec({
    test("docs/sdk.md example 1 compiles and runs") {
        val runtime = Sophi.runtime {
            sessionsDir = tempdir().toPath()
            provider = JavaFakes.replying("v1.2 added the doctor command.")
            model = "qwen3-8b"
            systemPrompt = "You are a build assistant."
            contextWindowTokens(32_768)              // required: your model's context window, in tokens

            tool(MyCustomTool())                     // implement dev.sophi.core.tools.Tool
            grants(setOf("read_file"))               // tool names this runtime may use without confirmation
        }

        val sessionId = runtime.newSession(title = "release-check")
        val reply = runtime.turn(sessionId, "What changed since the last tag?")
        reply shouldBe "v1.2 added the doctor command."
    }

    test("docs/sdk.md example 2 compiles and runs") {
        val runtime = Sophi.runtime {
            sessionsDir = tempdir().toPath()
            val claudeModel = "<the Claude model id you chose>"   // required: SoPhi has no default model
            provider = JavaFakes.replying("ok")
            model = claudeModel
            systemPrompt = "You are a build assistant."
            contextWindowTokens(200_000)
        }
        runtime.config.model shouldBe "<the Claude model id you chose>"
    }

    test("docs/sdk.md example 3 compiles and runs") {
        MyCustomTool().execute("{}") shouldBe "result"
    }
})
