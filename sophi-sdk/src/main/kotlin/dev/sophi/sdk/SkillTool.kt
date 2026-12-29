package dev.sophi.sdk

import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.extensions.AgentHook
import dev.sophi.extensions.ContextContributor
import dev.sophi.extensions.Placement
import dev.sophi.extensions.SophiPlugin
import dev.sophi.skills.SkillRegistry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class SkillArgs(val name: String? = null)

/** [load] runs on every use, so a skill written mid-session (e.g. an auto-learned one) shows up at
 *  once. [topK] caps how many skills are listed — a HarnessConfig knob; `null` (the default) lists every skill.
 *  [listInDescription] false: the description stays fixed and [SkillListPlugin] lists the skills in each turn's
 *  context instead, so learning or installing a skill doesn't change the tool list (a local model would re-read its
 *  whole prompt: a sliding-window cache can't keep what came before an early change). */
@InternalSophiApi
public class SkillTool(
    private val load: () -> SkillRegistry,
    private val topK: Int? = null,
    private val listInDescription: Boolean = true,
) : Tool {
    public constructor(registry: SkillRegistry, topK: Int? = null) : this({ registry }, topK)

    override val name: String = "skill"
    override val description: String get() =
        if (!listInDescription) "Load a skill's instructions into context by name. The skills you can load are listed in the turn's context."
        else "Load a skill's instructions into context. Available skills:\n" + skillLines(load(), topK)
    override val parametersJson: String = """
        {"type":"object","properties":{"name":{"type":"string"}},"required":["name"]}
    """.trimIndent()

    private val json = Json { ignoreUnknownKeys = true }

    override fun riskLevel(argumentsJson: String): RiskLevel = RiskLevel.SAFE

    override suspend fun execute(argumentsJson: String): String {
        val args = runCatching { json.decodeFromString(SkillArgs.serializer(), argumentsJson) }.getOrNull()
        val skillName = args?.name ?: return "Error: missing 'name' argument"
        val registry = load()
        val skill = registry.get(skillName) ?: return "Error: skill not found: $skillName"
        val children = registry.childrenOf(skillName)
        if (children.isEmpty()) return skill.body
        return skill.body + "\n\nAvailable in this domain:\n" +
            children.joinToString("\n") { (id, child) -> "- $id: ${child.metadata.description}" }
    }
}

/** One "- id: description" line per top-level skill; auto-learned skills go last, so with a cap they can never
 *  crowd out other skills. */
internal fun skillLines(registry: SkillRegistry, topK: Int?): String =
    registry.topLevel().sortedBy { isAutoSkillId(it.first) }.let { all -> topK?.let { all.take(it) } ?: all }
        .joinToString("\n") { (id, skill) -> "- $id: ${skill.metadata.description}" }

/** The skills [SkillTool] can load, in each turn's context (after the cached prompt), when its description doesn't list them. */
internal class SkillListPlugin(private val load: () -> SkillRegistry, private val topK: Int? = null) : SophiPlugin, ContextContributor {
    override val name = "skill-list"
    override val placement = Placement.VOLATILE
    override fun hooks(): List<AgentHook> = emptyList()
    override suspend fun contribute(sessionId: String, userInput: String): String? =
        skillLines(load(), topK).ifEmpty { null }?.let { "Skills you can load with skill(name=...):\n$it" }
}
