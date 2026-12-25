package dev.sophi.core.brief

import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.providers.buildProviderFromType
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

@Serializable
private data class EvalCase(
    val id: String,
    val message: String,
    val recent: List<BriefTurn> = emptyList(),
    val current: TaskBrief? = null,
    val expectKind: String,
    val mustFind: List<String> = emptyList(),
    val mustNotAsk: List<String> = emptyList(),
)

/**
 * Live measurement of the task-brief judgment over evals/task-brief/cases.jsonl. Runs only when
 * SOPHI_TASK_BRIEF_BASE_URL (an OpenAI-compatible local server) and SOPHI_TASK_BRIEF_MODEL are set; prints the scores, asserts none.
 */
class TaskBriefEvalTest : FunSpec({
    val baseUrl = System.getenv("SOPHI_TASK_BRIEF_BASE_URL")
    val model = System.getenv("SOPHI_TASK_BRIEF_MODEL")

    test("task brief over evals/task-brief").config(enabled = baseUrl != null && model != null) {
        val provider = buildProviderFromType("local", System.getenv("SOPHI_TASK_BRIEF_API_KEY"), baseUrl, model!!)
        val file = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve("evals/task-brief/cases.jsonl") }.first { Files.isRegularFile(it) }
        val lines = Files.readAllLines(file).filter { it.isNotBlank() }
        val cases = lines.map { Json { ignoreUnknownKeys = true }.decodeFromString(EvalCase.serializer(), it) }
        cases.size shouldBe lines.size

        var kindRight = 0; var askedFindable = 0; var vague = 0; var over = 0
        for (c in cases) {
            val input = Json.encodeToString(BriefInput.serializer(), BriefInput(c.message, c.recent, "2026-12-25", "Europe/Sofia", c.current))
            val reply = (provider.complete(TaskBriefJudgment.render(input, model)) as? LLMResponse.Text)?.content.orEmpty()
            val b = TaskBriefJudgment.parse(reply)?.let { parseTaskBrief(it) }
            val kindOk = b?.kind == c.expectKind
            val asked = b != null && b.ask.any { q -> c.mustNotAsk.any { q.question.contains(it, ignoreCase = true) } }
            val finds = b?.find.orEmpty().joinToString("\n") { "${it.item} ${it.how.orEmpty()}" }
            val vagueFind = c.mustFind.any { !finds.contains(it, ignoreCase = true) }
            val tooMany = (b?.ask?.size ?: 0) > 3
            if (kindOk) kindRight++; if (asked) askedFindable++; if (vagueFind) vague++; if (tooMany) over++
            println("${c.id}: kind=${b?.kind ?: "UNPARSED"} ok=$kindOk askedFindable=$asked vague=$vagueFind over3=$tooMany")
        }
        println("model=$model n=${cases.size} kind right=$kindRight askedFindable=$askedFindable vague=$vague over3=$over")
    }
})
