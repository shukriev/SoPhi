package dev.sophi.sdk

import dev.sophi.core.credentials.KeychainCredentialStore
import dev.sophi.core.credentials.OAuthFlow
import dev.sophi.core.credentials.SecretMask
import dev.sophi.core.tools.oneLine
import dev.sophi.mcp.McpClientManager
import dev.sophi.mcp.StreamableHttpMcpConnector
import dev.sophi.mcp.auth.McpOAuth
import dev.sophi.mcp.auth.signInRequired
import dev.sophi.mcp.config.McpServerConfig
import dev.sophi.skills.SkillRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** One line of `sophi doctor`: what was checked, whether it's fine, and for a failure how to fix it. */
@InternalSophiApi
public data class DoctorCheck(val name: String, val ok: Boolean, val detail: String, val fix: String? = null)

/** Pinned skills whose files no longer match their install pin: `sophi` leaves them out. */
@InternalSophiApi
public fun checkSkillPins(globalDir: Path, projectDir: Path): List<DoctorCheck> {
    val refused = SkillRegistry.load(globalDir, projectDir).refused
    if (refused.isEmpty()) return listOf(DoctorCheck("skills", true, "every pinned skill matches its install"))
    return refused.map { DoctorCheck("skills", false, it, "reinstall it with `sophi skills install --update`, or remove it") }
}

/**
 * Connects each enabled server alone through [connect] (its tool count back) within [timeout]. A connect that
 * ignores cancellation is abandoned, not waited for.
 */
@InternalSophiApi
public suspend fun checkMcpServers(
    configs: List<McpServerConfig>,
    configPath: Path,
    connect: suspend (McpServerConfig) -> Int,
    timeout: Duration,
): List<DoctorCheck> {
    val enabled = configs.filter { it.enabled }
    if (enabled.isEmpty()) return listOf(DoctorCheck("mcp", true, "no MCP servers configured"))
    return enabled.map { c ->
        val name = "mcp ${c.name}"
        // ponytail: an abandoned blocking connect keeps its IO thread until the process exits; doctor exits right after.
        val attempt = CoroutineScope(Dispatchers.IO).async { runCatching { connect(c) } }
        val result = withTimeoutOrNull(timeout) { attempt.await() }
        when {
            result == null -> {
                attempt.cancel()
                DoctorCheck(name, false, "timed out after $timeout", "check the command in $configPath")
            }
            result.isSuccess -> DoctorCheck(name, true, "${result.getOrThrow()} tools")
            else -> {
                val e = result.exceptionOrNull()!!
                val signIn = e.signInRequired()
                DoctorCheck(name, false, e.message ?: e.toString(),
                    if (signIn != null) "sophi mcp login ${c.name}" else "check the command in $configPath")
            }
        }
    }
}

/**
 * The connect `sophi` itself makes (Keychain secrets, stored sign-ins), for [checkMcpServers]: connects, counts
 * the tools, disconnects. Never opens a browser.
 */
@InternalSophiApi
public fun mcpToolCounter(manager: McpClientManager = doctorMcpManager()): suspend (McpServerConfig) -> Int = { config ->
    // Disconnect in finally: connectOne keeps the session even when listTools then fails.
    try {
        var failure: Throwable? = null
        val tools = manager.connectOne(config, onFailure = { failure = it })
        failure?.let { throw it }
        tools.size
    } finally {
        manager.disconnect(config.name)
    }
}

private fun doctorMcpManager(): McpClientManager {
    val mask = SecretMask()
    val store = KeychainCredentialStore(mask = mask)
    val oauth = McpOAuth(store, mask, OAuthFlow(openBrowser = { error("doctor never signs in") }))
    return McpClientManager(httpConnector = StreamableHttpMcpConnector(auth = oauth), credentials = store, mask = mask)
}

/**
 * Runs [command] for up to [timeout]. Missing, non-zero or too slow: a failure with [hint] as its fix when
 * [required], else ok with [hint] as information.
 */
@InternalSophiApi
public fun checkCommand(name: String, command: List<String>, timeout: Duration, required: Boolean, hint: String): DoctorCheck {
    val ok = try {
        val p = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        p.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS).also { done -> if (!done) p.destroyForcibly() } && p.exitValue() == 0
    } catch (e: IOException) {
        false
    }
    return when {
        ok -> DoctorCheck(name, true, "`${command.joinToString(" ")}` works")
        required -> DoctorCheck(name, false, "`${command.joinToString(" ")}` failed", hint)
        else -> DoctorCheck(name, true, "not found: $hint")
    }
}

private val LAUNCHCTL_TIMEOUT = 5.seconds

/** Runs [command] and returns its exit code; one still running after [timeout] is killed and counts as failed (1). */
internal fun runBounded(command: List<String>, timeout: Duration): Int {
    val p = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
    try {
        return if (p.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)) p.exitValue() else 1
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw e
    } finally {
        if (p.isAlive) p.destroyForcibly()
    }
}

private fun launchctlFailed(launchctl: (List<String>) -> Int): Boolean =
    try { launchctl(listOf("launchctl", "list", "dev.sophi.schedule")) != 0 }
    catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw e }
    catch (_: Exception) { true }

/** The scheduler's own log, relative to the schedule dir; run-due writes it and the launchd plist points at it. */
@InternalSophiApi
public const val SCHEDULER_LOG: String = "logs/scheduler.log"

private val CLEAN_TICK = Regex("""^(\S+ )?run-due: [1-9]\d* due, 0 failed$""")

/**
 * The line `sophi schedule run-due` writes to the scheduler log at the end of every tick (the writer prepends its
 * timestamp and a space). Failures are `<id>: <error>` entries; [warnings] counts things worth a look that were
 * printed earlier in the tick, such as a failed alert send.
 */
@InternalSophiApi
public fun schedulerTickLine(due: Int, failed: List<String>, warnings: Int): String =
    "run-due: $due due, ${failed.size} failed" +
        (if (warnings > 0) ", $warnings warning${if (warnings == 1) "" else "s"}" else "") +
        (if (failed.isNotEmpty()) " (${failed.joinToString("; ")})" else "")

/** True for a [schedulerTickLine] that ran at least one task with no failures and no warnings, with or without the writer's timestamp prefix. */
@InternalSophiApi
public fun isCleanTick(line: String): Boolean = CLEAN_TICK.matches(line)

private val IDLE_TICK = Regex("""^(\S+ )?run-due: 0 due, 0 failed$""")

/** True for a [schedulerTickLine] with nothing due and nothing to report: proof the scheduler is alive, and nothing else. */
@InternalSophiApi
public fun isIdleTick(line: String): Boolean = IDLE_TICK.matches(line)

private val PLIST_BINARY = Regex("""<key>ProgramArguments</key>\s*<array>\s*<string>([^<]*)</string>""")
private const val SCHEDULER_FIX = "run `sophi schedule install-launchd`"

/**
 * Whether scheduled tasks can run unattended: on macOS the launchd job is installed, loaded and points at a real
 * binary; everywhere, the scheduler log has no error lines since the last good run. [launchctl] is injected so
 * tests never touch the real one.
 */
@InternalSophiApi
public fun checkScheduler(
    scheduleDir: Path,
    plistPath: Path,
    os: String = System.getProperty("os.name"),
    launchctl: (List<String>) -> Int = { runBounded(it, LAUNCHCTL_TIMEOUT) },
): List<DoctorCheck> {
    val checks = mutableListOf<DoctorCheck>()
    if (os.startsWith("Mac")) {
        // Nobody to run for and nothing installed: a Mac that never scheduled anything is not a problem. An installed job must be healthy either way.
        val skip = !Files.exists(plistPath) &&
            !runCatching { dev.sophi.schedule.store.TaskStore(scheduleDir.resolve("tasks.json")).list().any { it.enabled } }.getOrDefault(true)
        val binary = runCatching { PLIST_BINARY.find(Files.readString(plistPath))?.groupValues?.get(1)?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&amp;", "&") }.getOrNull()
        checks += when {
            skip -> DoctorCheck("scheduler", true, "no scheduled tasks; scheduler not needed")
            !Files.exists(plistPath) -> DoctorCheck("scheduler", false, "launchd job not installed (${oneLine(plistPath.toString())} is missing)", SCHEDULER_FIX)
            binary == null -> DoctorCheck("scheduler", false, "${oneLine(plistPath.toString())} has no program to run", SCHEDULER_FIX)
            !Files.isExecutable(Path.of(binary)) -> DoctorCheck("scheduler", false, "launchd job runs ${oneLine(binary)}, which is missing", SCHEDULER_FIX)
            launchctlFailed(launchctl) ->
                DoctorCheck("scheduler", false, "launchd job dev.sophi.schedule is not loaded", SCHEDULER_FIX)
            else -> DoctorCheck("scheduler", true, "launchd job loaded, runs ${oneLine(binary)}")
        }
    }
    val log = scheduleDir.resolve(SCHEDULER_LOG)
    // ponytail: reads the whole log; run-due trims it to 1 MB.
    val lines = if (Files.exists(log)) String(Files.readAllBytes(log), Charsets.UTF_8).lines().filter { it.isNotBlank() } else emptyList()
    // Judged by content: only what came after the last clean run-due tick is a live problem. Idle ticks (written every
    // minute with nothing due) neither clear a problem nor count as one.
    val problems = lines.filterNot(::isIdleTick).takeLastWhile { !isCleanTick(it) }.takeLast(50)
    checks += if (problems.isEmpty()) DoctorCheck("scheduler log", true, "no errors since the last clean run-due")
    else DoctorCheck("scheduler log", false, oneLine(problems.takeLast(3).joinToString(" | ")).take(300), "see ${oneLine(log.toString())}")
    return checks
}
