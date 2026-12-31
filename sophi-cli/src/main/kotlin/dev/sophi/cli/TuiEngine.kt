package dev.sophi.cli

import dev.sophi.artifacts.Ask
import dev.sophi.artifacts.Asks
import dev.sophi.artifacts.askComposerText
import dev.sophi.artifacts.fenceAsks
import dev.sophi.core.reports.researchPrompt
import dev.sophi.core.session.AgentSession
import dev.sophi.core.tools.oneLine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select

/** How the chat loop ended: the person left, or asked for `/restart`. */
enum class EngineExit { END, RESTART }

class TuiEngine(
    private val turnController: TurnController,
    private val slashHandler: SlashHandler,
    private val input: InputSource,
    // Messages the companion sent via the hub while this CLI session was idle at the prompt.
    // Buffered (Channel.UNLIMITED at the call site) so a message sent while a turn is running
    // is not lost — it's simply picked up the next time this loop is idle here.
    private val hubMessages: ReceiveChannel<String>? = null,
    private val statusBar: StatusBar? = null,
    // Questions asked from an artifact page: they land in the composer, and you press Enter to send them.
    private val asks: Asks? = null,
    // Secrets out of the error line a failed slash command prints (its message can carry a token).
    private val mask: (String) -> String = { it },
    // `/restart`: whether to go ahead (asks when background work would stop), and whether SoPhi can be started again at all.
    private val restartAllowed: suspend () -> Boolean = { true },
    private val canRestart: () -> Boolean = { true },
) {
    // Asks that came while you were typing; they join the next prompt instead of replacing your text.
    private val held = ConcurrentLinkedQueue<String>()

    // Unsent text from the last turn, kept until the user's own prompt takes it: a companion
    // message winning the prompt race must not drop it.
    private var draft = ""

    private companion object {
        val EXIT_COMMANDS = setOf("exit", "quit")
        /** Slash commands that run the model or tools, so the bar says Running rather than Idle. */
        val WORKING_SLASH = setOf("/plan", "/goal", "/day", "/side", "/update")
        const val ASK_CHECK_MS = 2_000L
    }

    /** [first]: a message to send before the first prompt, as is (a build from an artifact, already fenced; or a resume message). */
    suspend fun run(session: AgentSession, first: String? = null, firstBrief: Boolean = true): EngineExit {
        var current = session
        if (first != null) {
            statusBar?.update { it.copy(activity = Activity.Running(null)) }
            current = turnController.runTurn(current, first, brief = firstBrief)
        }
        while (true) {
            statusBar?.update { it.copy(activity = Activity.Idle) }
            val line = nextLine(current.id) ?: break
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.lowercase() in EXIT_COMMANDS) break
            val word = trimmed.substringBefore(" ").lowercase()
            if (word == "/restart") {
                // checked before anything closes: a restart that can't happen leaves the session as it was
                if (!canRestart()) slashHandler.say("Couldn't restart: no way to start SoPhi again found.")
                else if (restartAllowed()) return EngineExit.RESTART
                continue
            }
            val research = researchPrompt(trimmed)
            if (research != null || !trimmed.startsWith("/") || word in WORKING_SLASH) statusBar?.update { it.copy(activity = Activity.Running(null)) }
            current = if (research != null) {
                turnController.runTurn(current, research)
            } else if (word == "/side") {
                val question = trimmed.substringAfter(" ", "").trim()
                if (question.isEmpty()) current.also { slashHandler.say("Usage: /side <question>") }
                else turnController.runSide(current, question)
            } else if (trimmed.startsWith("/")) {
                // no slash command may end the session: what one throws is an error line, and the prompt comes back
                try { slashHandler.handle(trimmed, current) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    current.also { slashHandler.say("✗ $word failed: ${mask(oneLine(e.message ?: e.javaClass.simpleName))}") }
                }
            } else {
                turnController.runTurn(current, fenceAsks(trimmed))
            }
        }
        return EngineExit.END
    }

    private suspend fun nextLine(sessionId: String): String? {
        // Whatever the user typed during the last turn and never sent comes back at the prompt.
        draft = listOf(draft, turnController.takeDraft()).filter { it.isNotEmpty() }.joinToString("\n")
        val a = asks ?: return prompt()
        a.open(sessionId)
        val waiting = generateSequence { held.poll() }.toList() + listOfNotNull(composerText(a.take(sessionId)))
        if (waiting.isNotEmpty()) draft = (listOf(draft).filter { it.isNotEmpty() } + waiting).joinToString("\n")
        return coroutineScope {
            // The prompt blocks its thread, so look for new asks on another one.
            val watcher = launch(Dispatchers.IO) {
                while (isActive) {
                    delay(ASK_CHECK_MS)
                    val text = composerText(a.take(sessionId)) ?: continue
                    if (!input.offerDraft(text)) held += text
                }
            }
            try { prompt() } finally { watcher.cancel() }
        }
    }

    private fun composerText(taken: List<Ask>): String? =
        taken.takeIf { it.isNotEmpty() }?.joinToString("\n", postfix = "\n") { askComposerText(it) }

    private suspend fun prompt(): String? {
        val hub = hubMessages ?: return input.readLine(draft, hints = true).also { draft = "" }
        return coroutineScope {
            val local = async { input.readLine(draft, hints = true) }
            val remote = async { hub.receive() }
            select<String?> {
                local.onAwait { line -> remote.cancel(); draft = ""; line }
                remote.onAwait { text -> local.cancel(); text }
            }
        }
    }
}
