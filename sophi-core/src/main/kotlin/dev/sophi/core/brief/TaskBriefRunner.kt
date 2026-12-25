package dev.sophi.core.brief

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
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

/** Before SoPhi acts on a task: judge the brief, ask its questions, fold the answers in. Fails open (null). */
class TaskBriefRunner(
    private val provider: LLMProvider,
    private val asker: UserAsker?,
    private val onUsage: (TokenUsage) -> Unit = {},
    private val timeoutMs: Long = 20_000,
    private val today: () -> java.time.ZonedDateTime = { java.time.ZonedDateTime.now() },
) {
    /** Null = no brief: chat, failure, timeout. Otherwise the brief with answers folded into `known`. */
    suspend fun prepare(sessionId: String, entries: List<SessionEntry>, input: String, model: String): TaskBrief? {
        val brief = judge(entries, input, model)?.takeIf { it.kind != "chat" } ?: return null
        val questions = brief.ask.take(MAX_BRIEF_QUESTIONS)
        val a = asker?.takeIf { coroutineContext[Unattended.Key] == null }
        if (a == null) return brief.copy(
            ask = emptyList(),
            notes = brief.notes + questions.map { "Assume conservatively and say so in your reply: ${it.question}" }
        )
        val known = brief.known.toMutableList()
        var notes = brief.notes
        for (q in questions) {
            val answer = try {
                a.ask(
                    UserQuestion(sessionId, q.question, q.options.map { Choice(it) }, allowFreeText = true, unattended = false, deadlineMs = null),
                    null
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Answer.Dismissed // fail open: an asker error ends the asking like a dismissal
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

    private suspend fun judge(entries: List<SessionEntry>, input: String, model: String): TaskBrief? = try {
        val now = today()
        val recent = entries.filter { it.role == EntryRole.USER || it.role == EntryRole.ASSISTANT }.takeLast(6)
            .map { BriefTurn(it.role.name.lowercase(), it.content.take(500)) }
        val json = kotlinx.serialization.json.Json.encodeToString(
            BriefInput.serializer(),
            BriefInput(input, recent, now.toLocalDate().toString(), now.zone.id, currentBrief(entries))
        )
        withTimeoutOrNull(timeoutMs) {
            val r = provider.complete(TaskBriefJudgment.render(json, model))
            (r as? LLMResponse.Text)?.let { onUsage(it.usage); parseTaskBrief(it.content) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}
