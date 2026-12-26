package dev.sophi.core.brief

import dev.sophi.ai.api.CompletionRequest
import dev.sophi.ai.api.Message
import dev.sophi.ai.api.MessageRole
import dev.sophi.ai.system1.JudgmentSpec
import dev.sophi.ai.system1.Judgments
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BriefTurn(val role: String, val content: String)

@Serializable
data class BriefInput(
    val message: String,
    val recent: List<BriefTurn>,
    val today: String,
    val timeZone: String,
    val current: TaskBrief? = null,
)

private val inputJson = Json { ignoreUnknownKeys = true }

private val SYSTEM = """
You prepare a brief before an AI assistant acts on the user's message. Reply with one JSON object only.
{"kind":"chat|task|continue","goal":"","known":[{"item":"","value":""}],"find":[{"item":"","how":""}],"ask":[{"question":"","options":[]}]}
kind: chat = a question, small talk or anything that can just be answered (leave the rest empty). task = a new task; the brief replaces any earlier one. continue = the message carries on the current task (an answer, a correction, "go on"); update the current brief and ask only about gaps still open.
Rules:
- Ask only what only the user knows.
- Put anything that can be looked up or explored under "find", with a concrete "how".
- Turn vague values ("asap", "next available", "cheapest") into "find", never "ask".
- For "next", "first" or "asap", start from now (date and time): anything earlier today has already passed.
- At most 3 questions, most important first. Give "options" when the choices are few and obvious.
- Use the recent exchanges to read the message (for example "return on the 30th" answers the current task).
Example. Message: "book me the first available Wizz Air flight from Sofia to Stuttgart"
{"kind":"task","goal":"Book the first available Wizz Air flight Sofia → Stuttgart","known":[{"item":"route","value":"Sofia → Stuttgart"},{"item":"airline","value":"Wizz Air"}],"find":[{"item":"first date with a flight","how":"open the booking date picker on wizzair.com and step through the dates from now until one has a flight that has not left yet"}],"ask":[{"question":"One way or return?","options":["One way","Return"]},{"question":"How many people are travelling?","options":[]}]}
""".trim()

/** The task-brief judgment: a small System-1 call that lists the goal, what is known, what to find and what to ask. */
object TaskBriefJudgment : JudgmentSpec {
    override val name = Judgments.TASK_BRIEF

    override fun render(inputJson: String, model: String): CompletionRequest {
        val i = dev.sophi.core.brief.inputJson.decodeFromString(BriefInput.serializer(), inputJson)
        val user = buildString {
            appendLine("Now: ${i.today}" + if (i.timeZone in i.today) "" else " (${i.timeZone})")
            i.current?.let { appendLine("Current brief: ${it.toJson()}") }
            if (i.recent.isNotEmpty()) {
                appendLine("Recent exchanges:")
                i.recent.forEach { appendLine("${it.role}: ${it.content}") }
            }
            append("Message: ${i.message}")
        }
        return CompletionRequest(
            messages = listOf(Message(MessageRole.SYSTEM, SYSTEM), Message(MessageRole.USER, user)),
            model = model, maxTokens = 400, temperature = 0.0, judgment = name,
            reasoningEffort = "none", // as Summariser: no thinking, or a thinking model spends the budget before the JSON
        )
    }

    override fun parse(reply: String) = parseTaskBrief(reply)?.toJson()
}
