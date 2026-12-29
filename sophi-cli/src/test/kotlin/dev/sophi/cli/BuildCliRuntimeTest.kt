package dev.sophi.cli

import com.github.ajalt.mordant.terminal.Terminal
import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.audit.AuditEntry
import dev.sophi.core.audit.DecisionNotes
import dev.sophi.core.tools.AutoModeConfirmationPolicy
import dev.sophi.core.tools.ConfirmationRequest
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import dev.sophi.sdk.DefaultPrompt
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlinx.coroutines.withContext

private const val TEST_CONTEXT_WINDOW = 100_000

/** Shared by BuildCliRuntimeTest and TuiEngineTest's end-to-end tests. */
internal fun optionsFor(
    dir: Path,
    autoMode: Boolean = false,
    godMode: Boolean = false,
    mcpConfigPath: Path = dir.resolve("mcp.json"),
    taskBrief: Boolean = true,
) = CliOptions(
    model = "test-model",
    maxTokens = 4096,
    contextWindowTokens = TEST_CONTEXT_WINDOW,
    systemPrompt = null,
    sessionsDir = dir.resolve("sessions").toString(),
    agentsDir = dir.resolve("agents").toString(),
    scheduleDir = dir.resolve("schedule").toString(),
    plansDir = dir.resolve("plans").toString(),
    mcpConfigPath = mcpConfigPath.toString(),
    // Points learning at the test's own directory; LearningConfig otherwise defaults to the
    // developer's real ~/.sophi/learning.
    learningHome = dir.resolve("learning"),
    // Keep the context index out of the developer's real ~/.sophi/db.
    contextRoot = dir.resolve("db"),
    // Keep background-job logs (and their startup cleanup) out of the developer's real ~/.sophi/jobs.
    jobsHome = dir.resolve("jobs"),
    startContext = false,
    braveApiKey = null,
    autoMode = autoMode,
    godMode = godMode,
    taskBrief = taskBrief,
    // The hub is a live socket; these tests are about wiring, so stay local.
    noRemote = true
)

/**
 * Characterization tests for the CLI's wiring: they assert *what gets registered and chosen*,
 * not how. Written against the hand-wired implementation so the SDK migration can be checked
 * against them without editing the assertions.
 */
class BuildCliRuntimeTest : FunSpec({

    suspend fun build(
        autoMode: Boolean = false,
        godMode: Boolean = false,
        writeMcpConfig: Boolean = false,
        interactive: Boolean = false,
        taskBrief: Boolean = true,
    ): CliRuntime {
        val dir = tempdir().toPath()
        val mcpPath = dir.resolve("mcp.json")
        if (writeMcpConfig) mcpPath.writeText("""{"servers":[]}""")
        return autoClose(buildCliRuntime(
            opts = optionsFor(dir, autoMode = autoMode, godMode = godMode, taskBrief = taskBrief),
            provider = mockk<LLMProvider>(relaxed = true),
            terminal = Terminal(),
            input = ScriptedInputSource(emptyList()),
            interactive = interactive,
        ))
    }

    test("background job logs go under the options' jobsHome") {
        val dir = tempdir().toPath()
        val cli = autoClose(buildCliRuntime(optionsFor(dir), mockk<LLMProvider>(relaxed = true), Terminal(), ScriptedInputSource(emptyList())))
        kotlinx.coroutines.withContext(dev.sophi.core.session.SessionIdContext("s")) {
            cli.registry.get("bash").execute("""{"command":"echo hi","background":true}""")
        }
        java.nio.file.Files.exists(dir.resolve("jobs/${ProcessHandle.current().pid()}/s/j1.log")) shouldBe true
    }

    test("--profile narrows the CLI's tools, calendar ones included, and adds its prompt") {
        val dir = tempdir().toPath()
        val p = dev.sophi.core.agent.AgentDefinition("work", "d", "Be brief.", listOf("read_file", "manage_scheduled_task"))
        val cli = autoClose(buildCliRuntime(optionsFor(dir).copy(profile = p), mockk<LLMProvider>(relaxed = true), Terminal(), ScriptedInputSource(emptyList())))
        cli.registry.names().toSet() shouldBe setOf("read_file", "manage_scheduled_task", "result_read")
        cli.runtime.config.systemPrompt!! shouldContain "Be brief."
    }

    test("result_read pages at the options' result-page-chars") {
        val dir = tempdir().toPath()
        val cli = autoClose(buildCliRuntime(optionsFor(dir).copy(resultPageChars = 1_234), mockk<LLMProvider>(relaxed = true), Terminal(), ScriptedInputSource(emptyList())))
        (cli.registry.get("result_read") as dev.sophi.core.tools.ResultReadTool).store.pageChars shouldBe 1_234
    }

    test("--kb registers search_knowledge; without it there is none") {
        val dir = tempdir().toPath()
        val cli = autoClose(buildCliRuntime(optionsFor(dir).copy(kbStores = listOf("research")), mockk<LLMProvider>(relaxed = true), Terminal(), ScriptedInputSource(emptyList())))
        cli.registry.names() shouldContain "search_knowledge"
        build().registry.names() shouldNotContain "search_knowledge"
    }

    test("ask_user is registered only in an interactive terminal") {
        build(interactive = true).registry.names() shouldContain "ask_user"
        build(interactive = false).registry.names() shouldNotContain "ask_user"
    }

    fun briefRunner(cli: CliRuntime): Any? = cli.runtime.javaClass.getDeclaredField("taskBrief").also { it.isAccessible = true }.get(cli.runtime)

    test("the task brief is on by default and off when the option is false") {
        briefRunner(build()).shouldNotBeNull()
        briefRunner(build(taskBrief = false)) shouldBe null
    }

    test("with no terminal, the brief runs but asks nothing") {
        val runner = briefRunner(build(interactive = false)).shouldNotBeNull()
        runner.javaClass.getDeclaredField("asker").also { it.isAccessible = true }.get(runner) shouldBe null
        val asked = briefRunner(build(interactive = true)).shouldNotBeNull()
        asked.javaClass.getDeclaredField("asker").also { it.isAccessible = true }.get(asked).shouldNotBeNull()
    }

    test("desktop tools are registered only in an interactive terminal") {
        build(interactive = true).registry.names() shouldContain "notify"
        build(interactive = false).registry.names() shouldNotContain "notify"
    }

    test("registers the builtin, calendar, office, schedule and goal-decomposition tools") {
        build().registry.names() shouldContainAll listOf(
            "read_file", "write_file", "grep", "glob", "edit_file", "apply_patch", "bash", "todo", "fetch_url",
            "get_current_datetime", "manage_scheduled_task",
            "create_calendar_event", "list_calendar_events", "get_calendar_event",
            "update_calendar_event", "delete_calendar_event", "list_calendars",
            "office_read", "office_write", "office_edit",
            // Registered post-build() because it needs the registry it is registered into.
            "decompose_goal"
        )
    }

    test("osCalendar = false registers no calendar tools, so an eval never reaches the machine's own calendar") {
        val dir = tempdir().toPath()
        val cli = autoClose(buildCliRuntime(optionsFor(dir).copy(osCalendar = false), mockk<LLMProvider>(relaxed = true), Terminal(), ScriptedInputSource(emptyList())))
        cli.registry.names().filter { "calendar" in it } shouldBe emptyList()
        cli.calendarProvider shouldBe dev.sophi.calendar.provider.UnsupportedCalendarProvider
    }

    test("registers the artifact tools") {
        build().registry.names() shouldContainAll listOf("artifact_create", "artifact_update", "artifact_read")
    }

    test("a missing mcp.json neither throws nor registers MCP tools") {
        // MCP tools are namespaced "<server>__<tool>"; with no config file none should appear.
        build(writeMcpConfig = false).registry.names().none { it.contains("__") } shouldBe true
    }

    test("an empty mcp.json is loaded without error") {
        build(writeMcpConfig = true).registry.names() shouldContainAll listOf("bash")
    }

    test("the confirmation policy is toggleable by default") {
        val cli = build()
        cli.confirmationPolicy.shouldBeInstanceOf<ToggleableConfirmationPolicy>()
        cli.autoModeToggle.shouldNotBeNull()
    }

    test("god mode replaces the toggleable policy with a fixed auto-mode policy") {
        val cli = build(godMode = true)
        cli.autoModeToggle shouldBe null
        cli.confirmationPolicy.shouldBeInstanceOf<AutoModeConfirmationPolicy>()
    }

    test("the --system prompt flows through to the agent config") {
        val dir = tempdir().toPath()
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(dir).copy(systemPrompt = "BASE PROMPT"),
            provider = mockk<LLMProvider>(relaxed = true),
            terminal = Terminal(),
            input = ScriptedInputSource(emptyList())
        ))
        cli.runtime.config.systemPrompt.shouldNotBeNull() shouldContain "BASE PROMPT"
    }

    test("memory enabled without an embedding model warns and leaves memory off") {
        val dir = tempdir().toPath()
        val warnings = mutableListOf<String>()
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(dir).copy(memoryEnabled = true, embeddingModel = null),
            provider = mockk<LLMProvider>(relaxed = true),
            terminal = Terminal(),
            input = ScriptedInputSource(emptyList()),
            onWarning = { warnings.add(it) }
        ))
        cli.runtime.memoryPlugin shouldBe null
        warnings.single() shouldContain "memory: disabled — --memory needs --embedding-model"
        warnings.single() shouldContain "nomic-embed model loaded on the local server"
    }

    test("memory enabled without an embedding base URL or --base-url warns and leaves memory off") {
        val dir = tempdir().toPath()
        val warnings = mutableListOf<String>()
        val cli = autoClose(buildCliRuntime(
            opts = optionsFor(dir).copy(
                memoryEnabled = true, embeddingModel = "nomic-embed-text",
                embeddingBaseUrl = null, baseUrl = null
            ),
            provider = mockk<LLMProvider>(relaxed = true),
            terminal = Terminal(),
            input = ScriptedInputSource(emptyList()),
            onWarning = { warnings.add(it) }
        ))
        cli.runtime.memoryPlugin shouldBe null
        warnings.single() shouldContain "memory: disabled — --memory needs --embedding-model"
    }

    test("model and maxTokens flow through to the agent config") {
        val cli = build()
        cli.runtime.config.model shouldBe "test-model"
        cli.runtime.config.maxTokens shouldBe 4096
    }

    // A fresh learning home has no distilled lessons yet, so promptSections contributes nothing.
    // With no --system passed, the prompt is exactly the SDK default (RuntimeBuilder always
    // includes DefaultPrompt.BASE now) — pinning this so the migration cannot quietly change it.
    test("with no --system and an empty learning home the system prompt is exactly the default") {
        build().runtime.config.systemPrompt shouldBe "${DefaultPrompt.BASE}\n\n${dev.sophi.core.tools.DATA_FENCE_NOTE}"
    }

    test("a new session is created with an id but is not persisted until a turn saves it") {
        val cli = build()
        cli.session.id.isNotBlank() shouldBe true
        shouldThrow<IllegalArgumentException> { cli.runtime.sessionManager.load(cli.session.id) }
    }
    test("god mode notes its approvals as allow-all, not as a classifier verdict") {
        val cli = build(godMode = true)
        cli.registry.register(object : Tool {
            override val name = "fake_write"
            override val description = "fake"
            override val parametersJson = "{}"
            override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
            override suspend fun execute(argumentsJson: String) = "ok"
        })
        val notes = DecisionNotes()
        withContext(notes) {
            cli.confirmationPolicy.confirm(listOf(ConfirmationRequest("c1", "fake_write", "{}", RiskLevel.DESTRUCTIVE)))
        } shouldBe mapOf("c1" to true)
        notes.rules shouldBe mapOf("c1" to "allow-all")
    }

    test("an audit write failure reaches buildCliRuntime's onWarning") {
        val home = tempdir().toPath()
        home.resolve(".sophi/audit.jsonl").createDirectories() // a directory where the file should be: the write fails
        val warnings = mutableListOf<String>()
        val original = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        try {
            val dir = tempdir().toPath()
            val cli = autoClose(buildCliRuntime(
                opts = optionsFor(dir), provider = mockk<LLMProvider>(relaxed = true), terminal = Terminal(),
                input = ScriptedInputSource(emptyList()), onWarning = { warnings.add(it) }
            ))
            cli.runtime.auditSink.shouldNotBeNull().record(
                AuditEntry(ts = 0, actor = "local", session = "s", tool = "t", risk = RiskLevel.SAFE, args = "{}",
                    decision = "allowed", rule = "safe", outcome = "ok", result = "", durationMs = 0)
            )
        } finally {
            System.setProperty("user.home", original)
        }
        warnings.any { it.startsWith("audit log write failed") } shouldBe true
    }
})
