package dev.sophi.core.tools

import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.session.SessionIdContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.coroutines.coroutineContext

private const val SIZE = "stty cols 120 rows 40 2>/dev/null; "

enum class TerminalKind { SCRIPT, CONPTY, PIPES }

/** How a terminal program runs: `script` on macOS/Linux, ConPTY on Windows 10 1809+, else plain pipes. */
fun terminalKind(os: Os, hasScript: Boolean, hasConPty: Boolean): TerminalKind = when {
    os == Os.WINDOWS -> if (hasConPty) TerminalKind.CONPTY else TerminalKind.PIPES
    hasScript -> TerminalKind.SCRIPT
    else -> TerminalKind.PIPES
}

/** [args] as one Windows command line, quoted the way CreateProcess's C runtime splits it back. */
internal fun windowsCommandLine(args: List<String>): String = args.joinToString(" ") { a ->
    if (a.isNotEmpty() && a.none { it == ' ' || it == '\t' || it == '"' }) a
    else buildString {
        append('"')
        var slashes = 0
        for (c in a) when (c) {
            '\\' -> slashes++
            '"' -> { append("\\".repeat(slashes * 2 + 1)).append('"'); slashes = 0 }
            else -> { append("\\".repeat(slashes)).append(c); slashes = 0 }
        }
        append("\\".repeat(slashes * 2)).append('"')
    }
}

/**
 * [command] wrapped so it runs on a pseudo-terminal: BSD `script` on macOS, util-linux `script` on Linux. Null where
 * there is none (Windows, which uses [ConPty] instead, or no `script` on PATH): the program then gets plain pipes.
 */
fun ptyCommand(command: String, os: Os, hasScript: Boolean): List<String>? = when {
    !hasScript -> null
    os == Os.MAC -> listOf("script", "-q", "/dev/null", "sh", "-c", SIZE + command)
    os == Os.LINUX -> listOf("script", "-qfec", SIZE + command, "/dev/null")
    else -> null
}

private val ESCAPES = Regex("""\u001B(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001B]*(?:\u0007|\u001B\\)|[()][0-9A-Za-z]|[@-Z\\-_=>])""")

/** Other control characters (^D, backspace, bell); a backspace's erased character stays, a tolerable smudge. */
private val CONTROLS = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]")

/** Terminal output as plain text: escape codes dropped, `\r\n` → `\n`, a bare `\r` overwrites its line (progress bars). */
// ponytail: no screen model, so a full-screen program (vim, top) reads as a jumble; add a VT100 grid if that matters.
fun cleanTerminalOutput(text: String): String =
    ESCAPES.replace(text, "").replace(CONTROLS, "").replace("\r\n", "\n").split('\n').joinToString("\n") { it.substringAfterLast('\r') }

@Serializable private data class StartArgs(val command: String)
@Serializable private data class SendArgs(val id: String, val text: String, val wait_seconds: Int = 3)
@Serializable private data class ReadArgs(val id: String, val wait_seconds: Int = 0)

private val termJson = Json { ignoreUnknownKeys = true }
private suspend fun session() = coroutineContext[SessionIdContext]?.sessionId ?: "default"

/** `terminal_start` / `terminal_send` / `terminal_read`: programs that need a TTY, as interactive [BashJobs]; `bash_kill` stops one. */
fun terminalTools(root: Path, sandbox: BashSandbox?, jobs: BashJobs, os: Os = Os.current): List<Tool> =
    listOf(TerminalStartTool(root, sandbox, jobs, os), TerminalSendTool(jobs), TerminalReadTool(jobs))

private class TerminalStartTool(private val root: Path, private val sandbox: BashSandbox?, private val jobs: BashJobs, private val os: Os) : Tool {
    override val name = "terminal_start"
    override val description = "Start a program that needs a terminal (an interactive prompt, a REPL, a TUI, ssh, a setup wizard) " +
        "and keep it running. Returns a job id and its first output; type into it with terminal_send, read with terminal_read, stop with bash_kill."
    override val parametersJson = """
        {"type":"object","properties":{"command":{"type":"string","description":"Shell command to run in the terminal, from the workspace root"}},"required":["command"]}
    """.trimIndent()
    override val deferred = true
    // the same command as bash: same risk, rules and subjects
    private val bash = BashTool(root, sandbox)
    override fun riskLevel(argumentsJson: String) = bash.riskLevel(argumentsJson)
    override fun effects(argumentsJson: String) = bash.effects(argumentsJson)
    override fun ruleVerdict(argumentsJson: String) = bash.ruleVerdict(argumentsJson)
    override fun permissionSubjects(argumentsJson: String): List<PermissionSubject>? = bash.permissionSubjects(argumentsJson)

    override suspend fun execute(argumentsJson: String): String {
        val command = termJson.decodeFromString<StartArgs>(argumentsJson).command
        if (sandbox?.mode == SandboxMode.DOCKER) return "Error: terminals don't run in the Docker sandbox yet: stopping one " +
            "wouldn't stop it inside the container. Switch /settings sandbox to seatbelt or off."
        val kind = terminalKind(os, os != Os.WINDOWS && findOnPath("script", os = os) != null, os == Os.WINDOWS && ConPty.available)
        val pty = if (kind == TerminalKind.SCRIPT) ptyCommand(command, os, hasScript = true) else null
        val builder = shellProcess(command).directory(root.toFile())
        pty?.let { builder.command(it) }
        builder.environment()["TERM"] = "dumb"
        val lease = sandbox?.lease(builder.command())
        lease?.let { builder.command(it.command) }
        val started = try {
            jobs.start(session(), command, builder, interactive = true,
                launch = if (kind == TerminalKind.CONPTY) ConPty::start else null) { lease?.release() }
        } catch (e: IllegalStateException) {
            lease?.release()
            return "Error: ${e.message}"
        }
        val note = when {
            kind != TerminalKind.PIPES -> ""
            os == Os.WINDOWS -> "\n(no terminal: this Windows has no ConPTY (it needs Windows 10 version 1809 or later), so the program " +
                "gets plain pipes. Prompts and REPLs usually work; full-screen programs and ones that insist on a terminal won't.)"
            else -> "\n(no terminal: `script` isn't installed on this computer, so the program gets plain pipes. " +
                "Programs that insist on a terminal won't work.)"
        }
        return "terminal ${started.id} started$note\n${cleanTerminalOutput(started.initialOutput)}\n" +
            "Type with terminal_send(id, text) (\\n is Enter, \\u0003 is Ctrl-C), read with terminal_read(id), stop with bash_kill(id)."
    }
}

private class TerminalSendTool(private val jobs: BashJobs) : Tool {
    override val name = "terminal_send"
    override val description = "Type text into a terminal from terminal_start (\\n is Enter, \\u0003 is Ctrl-C, \\u0004 is Ctrl-D) " +
        "and return what the program printed until it went quiet (or wait_seconds passed)."
    override val parametersJson = """
        {"type":"object","properties":{"id":{"type":"string","description":"Terminal id from terminal_start, e.g. j1"},"text":{"type":"string","description":"What to type; include \n to press Enter"},"wait_seconds":{"type":"integer","description":"Wait up to this many seconds (max 120) for an answer; default 3"}},"required":["id","text"]}
    """.trimIndent()
    override val deferred = true
    // typing into a shell is running commands
    override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE

    override suspend fun execute(argumentsJson: String): String {
        val args = termJson.decodeFromString<SendArgs>(argumentsJson)
        jobs.send(session(), args.id, args.text)?.let { return "Error: $it" }
        return cleanTerminalOutput(jobs.output(session(), args.id, args.wait_seconds, quietMs = 300))
    }
}

private class TerminalReadTool(private val jobs: BashJobs) : Tool {
    override val name = "terminal_read"
    override val description = "Read a terminal's status and what it printed since you last read it. " +
        "wait_seconds (up to 120) waits for new output instead of polling."
    override val parametersJson = """
        {"type":"object","properties":{"id":{"type":"string","description":"Terminal id from terminal_start, e.g. j1"},"wait_seconds":{"type":"integer","description":"Wait up to this many seconds (max 120) for new output; default 0"}},"required":["id"]}
    """.trimIndent()
    override val deferred = true

    override suspend fun execute(argumentsJson: String): String {
        val args = termJson.decodeFromString<ReadArgs>(argumentsJson)
        return cleanTerminalOutput(jobs.output(session(), args.id, args.wait_seconds))
    }
}

