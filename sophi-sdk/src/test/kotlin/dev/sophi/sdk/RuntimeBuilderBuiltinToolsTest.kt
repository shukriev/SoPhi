package dev.sophi.sdk

import dev.sophi.ai.api.LLMProvider
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.mockk

private const val TEST_CONTEXT_WINDOW = 100_000

class RuntimeBuilderBuiltinToolsTest : FunSpec({
    // The full name list buildBuiltinTools() returns is covered by BuiltinToolsTest.kt and
    // BuildCliRuntimeTest.kt's shouldContainAll — this test's job is only to prove the builder
    // actually registers whatever that function returns, so one representative name suffices.
    test("builtinTools() registers buildBuiltinTools()'s tool set") {
        val root = tempdir().toPath()
        val runtime = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }.builtinTools(root).build()

        runtime.toolNames() shouldContain "read_file"
    }

    test("session_search comes with the builtin tools") {
        fun build(builtins: Boolean) = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model"; if (builtins) builtinTools(tempdir().toPath()) }.build()
        build(true).toolNames() shouldContain "session_search"
        build(false).toolNames() shouldNotContain "session_search"
    }

    test("builder registers ask_user only with an asker") {
        fun build(ask: Boolean) = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model"; if (ask) askUser { _, _ -> dev.sophi.core.tools.Answer.Dismissed } }.build()
        build(true).toolNames() shouldContain "ask_user"
        build(false).toolNames() shouldNotContain "ask_user"
    }

    test("background jobs are wired and close() kills them") {
        val runtime = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
            jobsHome = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }.builtinTools(tempdir().toPath()).build()
        runtime.toolNames() shouldContain "bash_output"
        runtime.toolNames() shouldContain "bash_kill"
        kotlinx.coroutines.runBlocking { runtime.toolRegistry.get("bash").execute("""{"command":"sleep 30","background":true}""") }
        runtime.jobs!!.list().single().status shouldBe "running"
        runtime.close()
        runtime.jobs!!.list().single().status shouldBe "killed"
    }

    test("the runtime exposes its bash sandbox, off by default") {
        val runtime = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }.builtinTools(tempdir().toPath()).build()

        runtime.bashSandbox!!.mode shouldBe dev.sophi.core.tools.SandboxMode.OFF
    }

    test("sandboxed asks for this computer's own sandbox, or stays off where there is none") {
        val runtime = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }.builtinTools(tempdir().toPath(), sandboxed = true).build()

        val os = dev.sophi.core.tools.HostOs.current
        runtime.bashSandbox!!.mode shouldBe if (dev.sophi.core.tools.nativeSandboxProblem(os, network = true) == null)
            dev.sophi.core.tools.SandboxMode.NATIVE else dev.sophi.core.tools.SandboxMode.OFF
    }

    test("builtinTools() only registers web_search when a Brave API key is given") {
        val root = tempdir().toPath()
        val withoutKey = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }.builtinTools(root).build()
        val withKey = RuntimeBuilder().apply {
            provider = mockk<LLMProvider>()
            sessionsDir = tempdir().toPath()
        }.contextWindowTokens(TEST_CONTEXT_WINDOW).apply { model = "test-model" }.builtinTools(root, braveApiKey = "test-key").build()

        withoutKey.toolNames() shouldNotContain "web_search"
        withKey.toolNames() shouldContain "web_search"
    }
})
