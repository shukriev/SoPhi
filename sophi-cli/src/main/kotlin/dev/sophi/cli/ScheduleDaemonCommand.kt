package dev.sophi.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

class ScheduleDaemonCommand : CliktCommand(
    name = "daemon",
    help = "Run sophi schedule run-due on a loop inside this process (convenience alternative to launchd/cron), " +
        "and serve webhook tasks on a local port."
) {
    private val provider by ProviderOptions()
    private val scheduleDirStr: String by option("--schedule-dir")
        .default("${System.getProperty("user.home")}/.sophi/schedule")
    private val sessionsDirStr: String by option("--sessions-dir")
        .default("${System.getProperty("user.home")}/.sophi/sessions")
    private val agentsDirStr: String by option("--agents-dir")
        .default("${System.getProperty("user.home")}/.sophi/agents")
    private val braveApiKeyOption: String? by option("--brave-api-key")
    private val webhooks: Boolean by option("--webhooks", help = "Serve webhook tasks (sophi schedule webhook-url)")
        .flag("--no-webhooks", default = true)
    private val webhookHost: String by option("--webhook-host", help = "Address to listen on; anything but 127.0.0.1 opens it to the network")
        .default("127.0.0.1")
    private val webhookPort: Int by option("--webhook-port").int().default(dev.sophi.schedule.engine.DEFAULT_WEBHOOK_PORT)
    private val webhookMaxPerHour: Int by option("--webhook-max-per-hour", help = "Accepted calls per task per hour").int().default(30)
    private val intervalSeconds: Long by option("--interval-seconds").long().default(60)
    private val taskTimeoutSeconds: Long by option(
        "--task-timeout-seconds",
        help = "Hard cap on one task's run. Especially important here: without it, one stuck " +
            "task's turn blocks tickOnce() from ever returning, freezing every future tick of " +
            "this daemon, not just the stuck task. Raise this for slow local models."
    ).long().default(300)
    private val maxTokens: Int by option(
        "--max-tokens",
        help = "Max completion tokens per turn. Raise this for local reasoning models — hidden " +
            "chain-of-thought counts against this budget, so a low value can exhaust it before " +
            "the model ever emits an answer or tool call."
    ).int().default(4096)
    private val memoryEnabled: Boolean by option(
        "--memory",
        help = "Enable Jane's Theory long-term memory for scheduled task outcomes (experimental). " +
            "Requires --embedding-model and --embedding-base-url. Defaults to a SEPARATE embedded " +
            "memory home (~/.sophi/memory-scheduled) — the daemon stays out of the shared server " +
            "(ADR-041). Pass --memory-home ~/.sophi/memory to share the interactive palace through " +
            "~/.sophi/db instead."
    ).flag(default = false)
    private val memoryHomeStr: String by option(
        "--memory-home",
        help = "Path for this daemon's memory store when --memory is set."
    ).default("${System.getProperty("user.home")}/.sophi/memory-scheduled")
    private val embeddingModel: String? by option(
        "--embedding-model",
        help = "Embedding model name for --memory, e.g. nomic-embed-text (Ollama) or text-embedding-3-small"
    )
    private val embeddingBaseUrl: String? by option(
        "--embedding-base-url",
        help = "Embeddings endpoint base URL (defaults to --base-url; e.g. http://localhost:11434/v1)"
    )
    private val embeddingDimensions: Int? by option(
        "--embedding-dimensions",
        help = "Embedding vector dimensions (default: 1024 for multilingual-e5-large-instruct, 768 for nomic-embed, else 1536)"
    ).int()

    override fun run() = runBlocking {
        val resolved = provider.resolveAndWarn()
        val saved = CliSettingsStore { echo(it) }.saved()
        val scheduleRuntime = try {
            exitOnBadPermissionRules { buildScheduleEngine(
                resolved, provider.apiKey,
                Path.of(scheduleDirStr), Path.of(sessionsDirStr), Path.of(agentsDirStr), braveApiKeyOption,
                taskTimeoutSeconds, maxTokens,
                memoryHome = if (memoryEnabled) Path.of(memoryHomeStr) else null,
                embeddingModel = embeddingModel,
                embeddingBaseUrl = embeddingBaseUrl ?: resolved.baseUrl,
                embeddingApiKey = provider.apiKey,
                embeddingDimensions = embeddingDimensions ?: defaultEmbeddingDimensions(embeddingModel),
                onWarning = { echo(it) },
                llmTimeoutSeconds = provider.timeoutSeconds, llmMaxRetries = provider.maxRetries,
                mcpConfigPath = defaultScheduleMcpConfig(),
                planFirst = savedPlanFirst().first, trustReadOnlyHints = savedPlanFirst().second,
                reportsDir = reportsDirOf(saved["reports-dir"]),
                workspaceRoot = scheduleWorkdir(saved, daemon = true) ?: Path.of("").toAbsolutePath(),
                alertChannels = alertNotifiers(saved, alertCredentialStore()),
            ) }
        } catch (e: com.arcadedb.exception.DatabaseOperationException) {
            echo(
                "Cannot start with --memory: another instance in this JVM already has " +
                    "$memoryHomeStr open. See ADR-026 (doc/adr/) — only one process may hold a " +
                    "given memory home open at a time."
            )
            return@runBlocking
        } catch (e: com.arcadedb.utility.LockException) {
            echo(
                "Cannot start with --memory: $memoryHomeStr is already locked by another process " +
                    "(interactive sophi, sophi-companion, or another daemon instance). See ADR-026 " +
                    "(doc/adr/) — only one process may hold a given memory home open at a time."
            )
            return@runBlocking
        }
        val engine = scheduleRuntime.engine
        val memoryPlugin = scheduleRuntime.memoryPlugin
        // close() drains in-flight encodes (bounded) before cancelling, so a SIGTERM shortly after a tick keeps that write.
        Runtime.getRuntime().addShutdownHook(Thread { memoryPlugin?.close() })
        if (webhooks) {
            val logFile = Path.of(scheduleDirStr).resolve("webhooks.log")
            startWebhookListener(Path.of(scheduleDirStr), webhookHost, webhookPort, webhookMaxPerHour, log = { line ->
                echo(line)
                runCatching { java.nio.file.Files.writeString(logFile, "${java.time.Instant.now()} $line\n",
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND) }
            }) { taskId, body ->
                launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { engine.runWebhook(taskId, body) } }
            }?.let { echo("Webhooks: listening on $webhookHost:${it.port}") }
        }
        bootstrapOrchestrator(dev.sophi.schedule.store.TaskStore(Path.of(scheduleDirStr).resolve("tasks.json")))
        while (true) {
            runCatching { engine.tickOnce() }
            scheduleRuntime.flowTick()
            memoryPlugin?.let { runCatching { it.consolidateIfDue() } }
            delay(intervalSeconds * 1000)
        }
    }
}
