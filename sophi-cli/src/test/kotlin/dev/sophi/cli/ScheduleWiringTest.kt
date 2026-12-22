package dev.sophi.cli

import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import dev.sophi.ai.providers.NO_LOCAL_SERVER_MESSAGE
import dev.sophi.core.credentials.CredentialStore
import dev.sophi.sdk.ModelCatalog
import dev.sophi.sdk.SCHEDULER_LOG
import dev.sophi.sdk.checkScheduler
import dev.sophi.sdk.isCleanTick
import dev.sophi.sdk.isIdleTick
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import kotlin.io.path.createTempDirectory

private class ProviderHolder : CliktCommand() {
    val provider by ProviderOptions()
    override fun run() = Unit
}

private class MapStore(private val values: Map<String, String>) : CredentialStore {
    override fun get(name: String, actor: String) = values[name]
    override fun set(name: String, value: String, actor: String) = Unit
    override fun remove(name: String, actor: String) = Unit
    override fun names(actor: String) = values.keys.toList()
}

class ScheduleWiringTest : FunSpec({

    test("run-due's workdir is the setting, else ~/.sophi/schedule/work; the daemon keeps its cwd when unset") {
        val home = tempdir().toPath()
        val work = tempdir().toPath().toAbsolutePath()
        val set = mapOf("schedule-workdir" to work.toString())
        scheduleWorkdir(set, daemon = false, home) shouldBe work
        scheduleWorkdir(set, daemon = true, home) shouldBe work
        Files.createDirectories(home.resolve("w"))
        scheduleWorkdir(mapOf("schedule-workdir" to "~/w"), daemon = false, home) shouldBe home.resolve("w")
        val default = scheduleWorkdir(mapOf("schedule-workdir" to " "), daemon = false, home)
        default shouldBe home.resolve(".sophi/schedule/work")
        Files.isDirectory(default!!) shouldBe true
        scheduleWorkdir(emptyMap(), daemon = true, home) shouldBe null
    }

    test("a schedule-workdir that isn't an existing absolute folder is refused, not guessed at") {
        val home = tempdir().toPath()
        listOf("relative/work", "/nonexistent/sophi-work", "~/missing").forEach { v ->
            shouldThrow<com.github.ajalt.clikt.core.UsageError> { scheduleWorkdir(mapOf("schedule-workdir" to v), daemon = false, home) }
                .message shouldBe "schedule-workdir $v is not an existing absolute folder"
            shouldThrow<com.github.ajalt.clikt.core.UsageError> { scheduleWorkdir(mapOf("schedule-workdir" to v), daemon = true, home) }
        }
        shouldThrow<com.github.ajalt.clikt.core.UsageError> { scheduleWorkdir(mapOf("schedule-workdir" to "x\u001b[2Jy"), daemon = false, home) }
            .message shouldBe "schedule-workdir xy is not an existing absolute folder"
    }

    test("resolution warnings go to the log, with no unavailable reason") {
        val logged = mutableListOf<String>()
        val opts = ProviderHolder().apply { parse(listOf("--model", "m")) }.provider
        val server = dev.sophi.ai.providers.LocalServer(null, "http://127.0.0.1:1/v1", listOf("m"))
        val (resolved, reason) = opts.resolveForSchedule({ logged += it }, ModelCatalog.bundled(), discover = { server })
        reason shouldBe null
        resolved.model shouldBe "m"
        logged.single() shouldContain "context window"
    }

    test("no local server gives the unavailable placeholder and its reason, not a throw") {
        val logged = mutableListOf<String>()
        val opts = ProviderHolder().apply { parse(emptyList()) }.provider
        val (resolved, reason) = opts.resolveForSchedule({ logged += it }, ModelCatalog.bundled(), discover = { null })
        resolved shouldBe ResolvedProvider("local", null, "unavailable", 8192, null, emptyList())
        reason!! shouldContain NO_LOCAL_SERVER_MESSAGE
        logged shouldBe emptyList() // the caller counts the reason as a warning; resolveForSchedule only returns it
        val named = ProviderHolder().apply { parse(listOf("--model", "qwen3-8b")) }.provider
        named.resolveForSchedule({}, ModelCatalog.bundled(), discover = { null }).first.model shouldBe "qwen3-8b"
    }

    test("an unavailable reason makes a model run a skip, not a failure") {
        val scheduleDir = createTempDirectory("schedule-test")
        val (engine, _) = buildScheduleEngine(
            resolved = ResolvedProvider("local", null, "unavailable", 8192, null, emptyList()), apiKeyOption = null,
            scheduleDir = scheduleDir, sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = createTempDirectory("agents-test"), braveApiKeyOption = null,
            workspaceRoot = createTempDirectory("work-test"), unavailable = "no server answered",
            reportsDir = createTempDirectory("reports-test"),
        )
        val task = TaskStore(scheduleDir.resolve("tasks.json")).add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val outcome = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }!!.outcome
        (outcome as RunOutcome.Skipped).reason shouldContain "no server answered"
    }

    test("telegram is configured only with a token and alert-telegram-chat") {
        val chat = mapOf("alert-telegram-chat" to "12345")
        val token = MapStore(mapOf("alert-telegram-token" to "123:abc"))
        alertChannelConfigured(emptyMap(), null) { null }("telegram") shouldBe false
        alertChannelConfigured(emptyMap(), token) { null }("telegram") shouldBe false
        alertChannelConfigured(chat, null) { null }("telegram") shouldBe false
        alertChannelConfigured(chat, token) { null }("telegram") shouldBe true
        alertChannelConfigured(chat, null) { if (it == "SOPHI_ALERT_TELEGRAM_TOKEN") "123:abc" else null }("telegram") shouldBe true
        val none = alertChannelConfigured(emptyMap(), null) { null }
        listOf("hub", "desktop", "discord", "slack").map(none) shouldBe listOf(true, true, false, false)
        alertChannelConfigured(emptyMap(), MapStore(mapOf("alert-discord-webhook" to "https://x")))  { null }("discord") shouldBe true
        alertNotifiers(emptyMap(), null).keys shouldBe setOf("hub", "desktop", "discord")
        alertNotifiers(chat, null).keys shouldBe setOf("hub", "desktop", "discord", "telegram")
    }

    test("alert-channels splits on commas; blank is hub") {
        alertDefaults(" discord, telegram ,,") shouldBe listOf("discord", "telegram")
        alertDefaults("") shouldBe listOf("hub")
        alertDefaults(null) shouldBe listOf("hub")
    }

    test("schedulerLine is timestamped to the second") {
        schedulerLine("3 due, 0 failed", LocalDateTime.of(2026, 12, 17, 10, 55)) shouldBe "2026-12-17T10:55:00 run-due: 3 due, 0 failed"
        schedulerLine("run-due: 1 due, 0 failed", LocalDateTime.of(2026, 12, 17, 10, 55, 7, 123_000_000)) shouldBe
            "2026-12-17T10:55:07 run-due: 1 due, 0 failed"
        schedulerLine("boom\n\u001b[31mred") shouldEndWith " run-due: boom red"
    }

    test("a warning before the tick line is reported by doctor; a working clean tick reads back clean; a note isn't counted") {
        fun doctorLog(write: (TickReport) -> Unit): Pair<Boolean, List<String>> {
            val dir = tempdir().toPath()
            val log = dir.resolve(SCHEDULER_LOG).also { Files.createDirectories(it.parent) }
            val lines = mutableListOf<String>()
            write(TickReport { lines += it })
            Files.write(log, lines)
            return checkScheduler(dir, dir.resolve("none.plist"), os = "Linux").single().ok to lines
        }
        val (warnedOk, warned) = doctorLog { it.warn("alert via telegram failed for t_1: telegram answered 401"); it.tick(emptyList()) }
        warnedOk shouldBe false
        warned.last() shouldContain "run-due: 0 due, 0 failed, 1 warning"
        val failed = dev.sophi.schedule.model.RunRecord("t_9", 0, 1, dev.sophi.schedule.model.RunOutcome.Failed("boom\nat line 2"), "")
        val (failedOk, failedLines) = doctorLog { it.tick(listOf(failed)) }
        failedOk shouldBe false
        failedLines.single() shouldEndWith "run-due: 1 due, 1 failed (t_9: boom)"
        val ok = dev.sophi.schedule.model.RunRecord("t_8", 0, 1, dev.sophi.schedule.model.RunOutcome.Succeeded, "")
        val (cleanOk, clean) = doctorLog { it.tick(listOf(ok)) }
        cleanOk shouldBe true
        isCleanTick(clean.single()) shouldBe true
        val (notedOk, noted) = doctorLog { it.note("Couldn't read the server's context window; assuming 8192."); it.tick(listOf(ok)) }
        notedOk shouldBe true
        noted.first() shouldContain "run-due: Couldn't read"
        isCleanTick(noted.last()) shouldBe true
        val (idleOk, idle) = doctorLog { it.tick(emptyList()) }
        idleOk shouldBe true
        isIdleTick(idle.single()) shouldBe true
    }

    test("buildScheduleEngine fails a task closed when its subagentType matches no definition loaded from agentsDir") {
        val agentsDir = createTempDirectory("agents-test-empty")
        val scheduleDir = createTempDirectory("schedule-test")
        val (engine, _) = buildScheduleEngine(
            resolved = ResolvedProvider("claude", null, "m", 100_000, null, emptyList()), apiKeyOption = "test-key",
            scheduleDir = scheduleDir, sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = agentsDir, braveApiKeyOption = null,
            reportsDir = createTempDirectory("reports-test"),
        )
        val taskStore = TaskStore(scheduleDir.resolve("tasks.json"))
        val task = taskStore.add(ScheduledTask(
            name = "orphaned", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p",
            subagentType = "ghost"
        ))

        // This throws (and is caught into RunOutcome.Failed) before any provider call is made —
        // ScheduleEngine.runTask resolves subagentType before constructing the AgentLoop — so
        // this test needs no real or mocked LLM endpoint. It proves buildScheduleEngine's new
        // Sophi.runtime{}-based wiring threads agentsDir's (empty, here) definitions into the
        // resulting ScheduleEngine correctly, exercising the exact production code path.
        val record = kotlinx.coroutines.runBlocking { engine.runNow(task.id) }

        (record?.outcome is RunOutcome.Failed) shouldBe true
        (record?.outcome as RunOutcome.Failed).error shouldContain "ghost"
    }

    test("scheduled runs take plan-first and trust-read-only-hints from settings.json") {
        val file = createTempDirectory("settings").resolve("settings.json")
        savedPlanFirst(CliSettingsStore(file) {}) shouldBe (dev.sophi.core.dryrun.PlanFirst.OUTSIDE to true)
        java.nio.file.Files.writeString(file, """{"plan-first":"off","trust-read-only-hints":"false"}""")
        savedPlanFirst(CliSettingsStore(file) {}) shouldBe (dev.sophi.core.dryrun.PlanFirst.OFF to false)
    }

    test("the scheduler's runtime takes undo checkpoints") {
        val runtime = buildScheduleEngine(
            resolved = ResolvedProvider("claude", null, "m", 100_000, null, emptyList()), apiKeyOption = "test-key",
            scheduleDir = createTempDirectory("schedule-test"), sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = createTempDirectory("agents-test"), braveApiKeyOption = null,
            reportsDir = createTempDirectory("reports-test"),
        ).runtime
        (runtime.checkpointStore != null) shouldBe true
    }

    test("run_tournament asks the model through the runtime's metered provider, so its calls are counted") {
        val runtime = buildScheduleEngine(
            resolved = ResolvedProvider("claude", null, "m", 100_000, null, emptyList()), apiKeyOption = "test-key",
            scheduleDir = createTempDirectory("schedule-test"), sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = createTempDirectory("agents-test"), braveApiKeyOption = null,
            reportsDir = createTempDirectory("reports-test"),
        ).runtime
        // Both private to sophi-sdk: read them reflectively rather than widen the API for a test.
        fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
        val registry = runtime.field("toolRegistry") as dev.sophi.core.tools.ToolRegistry
        val tournamentProvider = registry.get("run_tournament").field("provider")
        (tournamentProvider is dev.sophi.sdk.MeteredProvider) shouldBe true
        (tournamentProvider === runtime.provider) shouldBe true
    }

    test("a scheduler started in the home folder says its runs can't be undone") {
        val warnings = mutableListOf<String>()
        buildScheduleEngine(
            resolved = ResolvedProvider("claude", null, "m", 100_000, null, emptyList()), apiKeyOption = "test-key",
            scheduleDir = createTempDirectory("schedule-test"), sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = createTempDirectory("agents-test"), braveApiKeyOption = null,
            onWarning = { warnings += it }, reportsDir = createTempDirectory("reports-test"), workspaceRoot = java.nio.file.Path.of(System.getProperty("user.home"))
        )
        warnings.single() shouldContain "too broad"
    }

    test("a scheduler whose reports-dir is / warns that read_file won't read it") {
        val warnings = mutableListOf<String>()
        buildScheduleEngine(
            resolved = ResolvedProvider("claude", null, "m", 100_000, null, emptyList()), apiKeyOption = "test-key",
            scheduleDir = createTempDirectory("schedule-test"), sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = createTempDirectory("agents-test"), braveApiKeyOption = null,
            onWarning = { warnings += it }, reportsDir = java.nio.file.Path.of("/"), workspaceRoot = createTempDirectory("ws-test"),
        )
        warnings.single() shouldContain "read_file"
    }

    test("my_day in a scheduled run reads the configured schedule dir, not ~/.sophi/schedule") {
        val scheduleDir = createTempDirectory("schedule-myday")
        TaskStore(scheduleDir.resolve("tasks.json")).add(
            ScheduledTask(name = "status-page", trigger = Trigger.Interval(600), mode = TaskMode.Watch("https://a.example"), prompt = "watch"))
        val runner = TaskStore(scheduleDir.resolve("tasks.json")).add(
            ScheduledTask(name = "runner", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "what is on today?"))
        var calls = 0
        var toolResult = ""
        val llm = io.mockk.mockk<dev.sophi.ai.api.LLMProvider>()
        io.mockk.every { llm.stream(any()) } answers {
            if (calls++ == 0) kotlinx.coroutines.flow.flowOf(dev.sophi.ai.api.StreamEvent.ToolCallsReady(listOf(dev.sophi.ai.api.ToolCall("c1", "my_day", "{}"))))
            else {
                toolResult = firstArg<dev.sophi.ai.api.CompletionRequest>().messages.last { it.role == dev.sophi.ai.api.MessageRole.TOOL }.content
                kotlinx.coroutines.flow.flowOf(dev.sophi.ai.api.StreamEvent.Content("done"))
            }
        }
        val (engine, _) = buildScheduleEngine(
            resolved = ResolvedProvider("local", null, "m", 100_000, null, emptyList()), apiKeyOption = null,
            scheduleDir = scheduleDir, sessionsDir = createTempDirectory("sessions-test"),
            agentsDir = createTempDirectory("agents-test"), braveApiKeyOption = null,
            workspaceRoot = createTempDirectory("work-test"),
            reportsDir = createTempDirectory("reports-test"), calendar = { error("no calendar") }, provider = llm,
        )
        kotlinx.coroutines.runBlocking { engine.runNow(runner.id) }
        toolResult shouldContain "status-page"
    }
})
