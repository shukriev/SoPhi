package dev.sophi.core.agent

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import kotlinx.serialization.Serializable
import java.nio.file.Path

data class AgentDefinition(
    val name: String,
    val description: String,
    val systemPrompt: String,
    val allowedTools: List<String>,
    val model: String? = null,
    /** Deny and ask rules this agent's loop adds to its parent's; it can never loosen them. */
    val rules: List<PermissionRule> = emptyList(),
    // The rest is read only when this definition is used as a profile (AgentProfiles), never for a subagent.
    /** `local`, `openai-compat` or `claude`; null = the user's. */
    val provider: String? = null,
    /** Can only lower the user's mode ([narrowMode]). */
    val permissionMode: PermissionMode? = null,
    /** Can only make plan-first stricter ([stricterPlanFirst]). */
    val planFirst: PlanFirst? = null,
    /** The skills the skill tool offers; empty = every skill. */
    val skills: List<String> = emptyList(),
    /** Knowledge store names (C2), carried only. */
    val knowledge: List<String> = emptyList(),
)

@Serializable
private data class AgentDefinitionMetadata(
    val name: String,
    val description: String,
    val allowedTools: List<String> = emptyList(),
    val model: String? = null,
    val rules: List<PermissionRule> = emptyList(),
    val provider: String? = null,
    val permissionMode: String? = null,
    val planFirst: String? = null,
    val skills: List<String> = emptyList(),
    val knowledge: List<String> = emptyList(),
)

private inline fun <reified E : Enum<E>> enumOf(key: String, value: String?, source: Path): E? = value?.let { v ->
    enumValues<E>().firstOrNull { it.name.equals(v, ignoreCase = true) }
        ?: throw IllegalArgumentException("$source: $key is one of ${enumValues<E>().joinToString("|") { it.name.lowercase() }}, not '$v'")
}

private val writeYaml = Yaml(configuration = YamlConfiguration(encodeDefaults = false))

/** The file [parseAgentDefinition] reads back as [def]. */
fun renderAgentDefinition(def: AgentDefinition): String {
    val meta = AgentDefinitionMetadata(
        def.name, def.description, def.allowedTools, def.model, def.rules, def.provider,
        def.permissionMode?.name?.lowercase(), def.planFirst?.name?.lowercase(), def.skills, def.knowledge,
    )
    return "---\n" + writeYaml.encodeToString(AgentDefinitionMetadata.serializer(), meta).trimEnd() + "\n---\n" +
        def.systemPrompt.trim().let { if (it.isEmpty()) "" else it + "\n" }
}

/** [requireBody] false for a profile, whose prompt addition may be empty. */
internal fun parseAgentDefinition(text: String, source: Path, requireBody: Boolean = true): AgentDefinition {
    val content = text.replace("\r\n", "\n") // a file saved on Windows
    require(content.startsWith("---\n")) {
        "Agent definition file is missing YAML frontmatter: $source"
    }
    val lines = content.lines()
    val closeIdx = lines.drop(1).indexOfFirst { it == "---" }
    require(closeIdx >= 0) {
        "Agent definition file is missing closing '---' delimiter: $source"
    }
    val yaml = lines.drop(1).take(closeIdx).joinToString("\n")
    val body = lines.drop(closeIdx + 2).joinToString("\n").trim()
    require(body.isNotEmpty() || !requireBody) {
        "Agent definition file has no system prompt body: $source"
    }
    val metadata = Yaml.default.decodeFromString(AgentDefinitionMetadata.serializer(), yaml)
    val (allows, rules) = metadata.rules.partition { it.effect == Effect.ALLOW }
    if (allows.isNotEmpty()) System.err.println("warning: $source: an agent can only tighten rules; ignoring ${allows.size} allow rule(s)")
    return AgentDefinition(
        name = metadata.name,
        description = metadata.description,
        systemPrompt = body,
        allowedTools = metadata.allowedTools,
        model = metadata.model,
        rules = rules,
        provider = metadata.provider,
        permissionMode = enumOf<PermissionMode>("permissionMode", metadata.permissionMode, source),
        planFirst = enumOf<PlanFirst>("planFirst", metadata.planFirst, source),
        skills = metadata.skills,
        knowledge = metadata.knowledge,
    )
}
