package dev.sophi.core.brief

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.agent.TurnEvent
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionEntry
import dev.sophi.core.tools.Answer
import dev.sophi.core.tools.Choice
import dev.sophi.core.tools.Unattended
import dev.sophi.core.tools.UserAsker
import dev.sophi.core.tools.UserQuestion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

const val MAX_BRIEF_QUESTIONS = 3

/** Long enough for a local model that slept while idle to load again; the turn would wait for that load anyway. */
const val BRIEF_TIMEOUT_MS = 45_000L

/** Before SoPhi acts on a task: judge the brief, ask its questions, fold the answers in. Fails open (null). */
class TaskBriefRunner(
    private val provider: LLMProvider,
    private val asker: UserAsker?,
    private val onUsage: (TokenUsage) -> Unit = {},
    private val timeoutMs: Long = BRIEF_TIMEOUT_MS,
    private val today: () -> java.time.ZonedDateTime = { java.time.ZonedDateTime.now() },
    private val log: (String) -> Unit = { System.err.println(it) },
) {
    /** Null = no brief: chat, failure, timeout. Otherwise the brief with answers folded into `known`. */
    suspend fun prepare(
        sessionId: String, entries: List<SessionEntry>, input: String, model: String,
        onEvent: suspend (TurnEvent) -> Unit = {},
    ): TaskBrief? {
        val current = currentBrief(entries)
        var brief = judge(entries, input, model, current)?.takeIf { it.kind != "chat" } ?: return null
        // The runner owns notes (the model may echo the current ones); a continuing brief keeps what the model dropped.
        brief = brief.copy(notes = emptyList())
        if (current != null) {
            val answered = current.known.map { it.item.trim().lowercase() }.toSet()
            brief = brief.copy(ask = brief.ask.filter { it.question.trim().lowercase() !in answered })
            if (brief.kind == "continue") {
                val mine = brief.known.map { it.item }.toSet()
                brief = brief.copy(known = brief.known + current.known.filter { it.item !in mine })
            }
        }
        val questions = brief.ask.take(MAX_BRIEF_QUESTIONS)
        val a = asker?.takeIf { coroutineContext[Unattended.Key] == null }
        if (a == null) return brief.copy(
            ask = emptyList(),
            notes = brief.notes + questions.map { "Assume conservatively and say so in your reply: ${it.question}" }
        )
        val known = brief.known.toMutableList()
        var notes = brief.notes
        for (q in questions) {
            // Told like ask_user's question, so a host stops drawing its spinner over this one.
            onEvent(TurnEvent.ConfirmationStarted(listOf("ask_user")))
            val answer = try {
                a.ask(
                    UserQuestion(sessionId, q.question, q.options.map { Choice(it) }, allowFreeText = true, unattended = false, deadlineMs = null),
                    null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Answer.Dismissed // fail open: an asker error ends the asking like a dismissal
            } finally {
                onEvent(TurnEvent.ConfirmationFinished)
            }
            if (answer !is Answer.Reply) {
                notes = notes + "the user skipped: ${q.question}, use your best judgment"
                break
            }
            val value = listOfNotNull(answer.choice?.label, answer.text).joinToString(", ")
            known += BriefItem(q.question, "$value (user)")
        }
        return brief.copy(known = known, ask = emptyList(), notes = notes)
    }

    private suspend fun judge(entries: List<SessionEntry>, input: String, model: String, current: TaskBrief?): TaskBrief? {
        val started = System.currentTimeMillis()
        fun took() = "${System.currentTimeMillis() - started} ms"
        return try {
        val now = today()
        val recent = entries.filter { it.role == EntryRole.USER || it.role == EntryRole.ASSISTANT }.takeLast(6)
            .map { BriefTurn(it.role.name.lowercase(), it.content.take(500)) }
        val json = kotlinx.serialization.json.Json.encodeToString(
            BriefInput.serializer(),
            BriefInput(input, recent, briefNow(now), now.zone.id, current)
        )
        withTimeoutOrNull(timeoutMs) {
            val r = provider.complete(TaskBriefJudgment.render(json, model))
            (r as? LLMResponse.Text)?.let { onUsage(it.usage); parseTaskBrief(it.content) }
        } ?: null.also { log("task brief: judgment timed out or gave no usable brief after ${took()}") }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("task brief: judgment failed after ${took()}: ${e.message}")
        null
    }
    }
}
