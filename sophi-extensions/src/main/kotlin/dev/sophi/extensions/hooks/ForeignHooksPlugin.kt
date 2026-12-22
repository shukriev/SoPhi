package dev.sophi.extensions.hooks

import dev.sophi.core.agent.HookResult
import dev.sophi.extensions.AgentHook
import dev.sophi.extensions.ContextContributor
import dev.sophi.extensions.HookContext
import dev.sophi.extensions.HookPoint
import dev.sophi.extensions.Placement
import dev.sophi.extensions.SophiPlugin
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_CONTEXT = 10_000

/** Runs [hook]'s command with [stdin] in [cwd] under its timeout, and reads its answer. Never throws (but on cancel). */
suspend fun runHook(hook: ForeignHook, stdin: String, cwd: Path): HookAnswer = runInterruptible(Dispatchers.IO) {
    val windows = ForeignHooks.windows
    val command = ForeignHooks.shell(windows, hook.command, hook.commandWindows, if (windows) ForeignHooks.detectGitBash() else null)
    val process = try {
        ProcessBuilder(command).directory(cwd.toFile()).apply { environment()["CLAUDE_PROJECT_DIR"] = cwd.toString() }.start()
    } catch (e: IOException) {
        return@runInterruptible HookAnswer(warning = "couldn't start (${command.first()}): ${e.message}")
    }
    try {
        val out = CompletableFuture.supplyAsync { process.inputStream.readBytes().decodeToString() }
        val err = CompletableFuture.supplyAsync { process.errorStream.readBytes().decodeToString() }
        // Own thread: a hook that doesn't read a big stdin would block the write and so the timeout.
        thread(isDaemon = true, name = "hook-stdin") {
            try { process.outputStream.use { it.write(stdin.toByteArray()) } } catch (_: IOException) { } // a hook that doesn't read stdin
        }
        if (!process.waitFor(hook.timeoutSeconds, TimeUnit.SECONDS)) {
            return@runInterruptible HookAnswer(warning = "timed out after ${hook.timeoutSeconds}s")
        }
        ForeignHooks.answer(hook.event, process.exitValue(), out.get(), err.get())
    } finally {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }
}

/**
 * Claude Code and Codex command hooks running at SoPhi's hook points (see the K4 design). Context a hook adds is
 * given to the model with the session's next message; [warn] gets what the user should see.
 */
class ForeignHooksPlugin(
    private val all: List<ForeignHook>,
    private val cwd: Path,
    private val warn: (String) -> Unit,
    private val run: suspend (ForeignHook, String) -> HookAnswer = { h, stdin -> runHook(h, stdin, cwd) },
) : SophiPlugin, ContextContributor {
    override val name = "foreign-hooks"
    override val placement = Placement.VOLATILE
    private val pending = ConcurrentHashMap<String, MutableList<String>>()

    private fun queue(sessionId: String, text: String) {
        pending.computeIfAbsent(sessionId) { mutableListOf() }.let { synchronized(it) { it += text.take(MAX_CONTEXT) } }
    }

    override suspend fun contribute(sessionId: String, userInput: String): String? =
        pending.remove(sessionId)?.let { synchronized(it) { it.toList() } }?.takeIf { it.isNotEmpty() }
            ?.joinToString("\n\n", "<hook_context>\n", "\n</hook_context>")

    private fun label(h: ForeignHook) = "${h.source.label} ${h.event} hook '${h.command.take(60)}'"

    /** Runs [h] with the common fields plus [extra]; its warning goes to [warn]. */
    private suspend fun ask(h: ForeignHook, ctx: HookContext, extra: Map<String, JsonElement>): HookAnswer {
        val payload = mapOf(
            "session_id" to JsonPrimitive(ctx.sessionId), "transcript_path" to JsonNull, "cwd" to JsonPrimitive(cwd.toString()),
            "hook_event_name" to JsonPrimitive(h.event), "permission_mode" to JsonPrimitive("default"),
        ) + extra
        return run(h, JsonObject(payload).toString()).also { a -> a.warning?.let { warn("${label(h)}: $it") } }
    }

    /** Every hook for [point] whose matcher takes [toolName] (null = no tool), in file order. */
    private fun matching(point: HookPoint, toolName: String?) =
        all.filter { it.point == point && (toolName == null || ForeignHooks.toolMatches(it.matcher, toolName)) }

    private suspend fun answers(point: HookPoint, toolName: String?, extra: Map<String, JsonElement>, ctx: HookContext) =
        matching(point, toolName).map { h -> h to ask(h, ctx, extra) }

    private fun toolStdin(ctx: HookContext, args: String = ctx.argumentsJson.orEmpty()) = mapOf(
        "tool_name" to JsonPrimitive(ForeignHooks.claudeName(ctx.toolName.orEmpty())),
        "tool_input" to ForeignHooks.toolInput(ctx.toolName.orEmpty(), args, cwd),
    )

    private fun hook(point: HookPoint, decide: suspend (HookContext) -> HookResult) = object : AgentHook {
        override val point = point
        override suspend fun decide(context: HookContext): HookResult = decide(context)
    }

    override fun hooks(): List<AgentHook> = all.map { it.point }.distinct().map { point ->
        when (point) {
            HookPoint.BEFORE_TOOL -> hook(point) { ctx ->
                val name = ctx.toolName.orEmpty()
                var args = ctx.argumentsJson.orEmpty()
                for (h in matching(point, name)) {
                    val a = ask(h, ctx, toolStdin(ctx, args))
                    a.block?.let { return@hook HookResult.Veto("A hook (${h.source.label}) blocked this: $it") }
                    a.context?.let { queue(ctx.sessionId, it) }
                    (a.rewrite as? JsonObject)?.let { args = ForeignHooks.fromToolInput(name, it) }
                }
                if (args == ctx.argumentsJson) HookResult.Continue else HookResult.Rewrite(args)
            }
            HookPoint.ON_CONFIRMATION -> hook(point) { ctx ->
                answers(point, ctx.toolName.orEmpty(), toolStdin(ctx), ctx).firstNotNullOfOrNull { (h, a) ->
                    a.block?.let { HookResult.Veto("A hook (${h.source.label}) denied this: $it") }
                } ?: HookResult.Continue
            }
            HookPoint.AFTER_TOOL -> hook(point) { ctx ->
                answers(point, ctx.toolName.orEmpty(), toolStdin(ctx) + ("tool_response" to JsonPrimitive(ctx.toolResult.orEmpty())), ctx).forEach { (h, a) ->
                    a.block?.let { queue(ctx.sessionId, "A ${h.source.label} PostToolUse hook said about the ${ForeignHooks.claudeName(ctx.toolName.orEmpty())} call: $it") }
                    a.context?.let { queue(ctx.sessionId, it) }
                }
                HookResult.Continue
            }
            HookPoint.BEFORE_TURN -> hook(point) { ctx ->
                answers(point, null, mapOf("prompt" to JsonPrimitive(ctx.userInput.orEmpty())), ctx).forEach { (h, a) ->
                    a.block?.let {
                        queue(ctx.sessionId, "A ${h.source.label} hook blocked the user's message: $it. Don't act on the message; " +
                            "tell the user it was blocked and why.")
                    }
                    a.context?.let { queue(ctx.sessionId, it) }
                }
                HookResult.Continue
            }
            HookPoint.ON_SESSION_START -> hook(point) { ctx ->
                answers(point, null, mapOf("source" to JsonPrimitive("startup")), ctx).forEach { (_, a) -> a.context?.let { queue(ctx.sessionId, it) } }
                HookResult.Continue
            }
            HookPoint.AFTER_TURN -> hook(point) { ctx ->
                answers(point, null, mapOf(
                    "stop_hook_active" to JsonPrimitive(false), "last_assistant_message" to JsonPrimitive(ctx.assistantReply.orEmpty()),
                ), ctx).forEach { (h, a) ->
                    a.block?.let { warn("${label(h)} asked SoPhi to keep going (SoPhi can't do that yet): $it") }
                }
                HookResult.Continue
            }
            else -> hook(point) { ctx ->
                val extra = when (point) {
                    HookPoint.ON_SESSION_END -> mapOf("reason" to JsonPrimitive("other"))
                    else -> mapOf("trigger" to JsonPrimitive("auto"))
                }
                answers(point, null, extra, ctx)
                HookResult.Continue
            }
        }
    }
}
