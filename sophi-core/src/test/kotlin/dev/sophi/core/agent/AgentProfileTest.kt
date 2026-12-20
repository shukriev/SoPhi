package dev.sophi.core.agent

import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.tools.EffectKind
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path

class AgentProfileTest : FunSpec({

    val source = Path.of("researcher.md")

    test("a profile file reads provider, permission mode, plan-first, skills and knowledge") {
        val md = """
            ---
            name: researcher
            description: Reads the web.
            model: qwen3
            provider: local
            allowedTools: [web_search, "github__*"]
            permissionMode: auto
            planFirst: every
            skills: [summarise]
            knowledge: [papers, notes]
            ---
            Cite every source.
        """.trimIndent()
        val p = parseAgentDefinition(md, source)
        p.provider shouldBe "local"
        p.permissionMode shouldBe PermissionMode.AUTO
        p.planFirst shouldBe PlanFirst.EVERY
        p.skills shouldBe listOf("summarise")
        p.knowledge shouldBe listOf("papers", "notes")
        p.systemPrompt shouldBe "Cite every source."
    }

    test("a profile may have no prompt body; a subagent still must") {
        val md = "---\nname: quiet\ndescription: d\n---\n"
        parseAgentDefinition(md, source, requireBody = false).systemPrompt shouldBe ""
        shouldThrow<IllegalArgumentException> { parseAgentDefinition(md, source) }
    }

    test("render and parse round-trip") {
        val p = AgentDefinition(
            name = "researcher", description = "Reads the web.", systemPrompt = "Cite.",
            allowedTools = listOf("web_search"), model = "qwen3",
            rules = listOf(PermissionRule(kind = EffectKind.WRITES, effect = Effect.DENY)),
            provider = "claude", permissionMode = PermissionMode.ASK, planFirst = PlanFirst.OUTSIDE,
            skills = listOf("a"), knowledge = listOf("k"),
        )
        parseAgentDefinition(renderAgentDefinition(p), source, requireBody = false) shouldBe p
        val bare = AgentDefinition("b", "d", "", emptyList())
        parseAgentDefinition(renderAgentDefinition(bare), source, requireBody = false) shouldBe bare
    }

    test("narrowMode never widens past the user's mode") {
        narrowMode(PermissionMode.ASK, PermissionMode.GOD) shouldBe PermissionMode.ASK
        narrowMode(PermissionMode.AUTO, PermissionMode.GOD) shouldBe PermissionMode.AUTO
        narrowMode(PermissionMode.GOD, PermissionMode.AUTO) shouldBe PermissionMode.AUTO
        narrowMode(PermissionMode.GOD, PermissionMode.ASK) shouldBe PermissionMode.ASK
        narrowMode(PermissionMode.AUTO, null) shouldBe PermissionMode.AUTO
    }

    test("stricterPlanFirst picks the stricter one") {
        stricterPlanFirst(PlanFirst.OFF, PlanFirst.EVERY) shouldBe PlanFirst.EVERY
        stricterPlanFirst(PlanFirst.EVERY, PlanFirst.OFF) shouldBe PlanFirst.EVERY
        stricterPlanFirst(PlanFirst.OUTSIDE, null) shouldBe PlanFirst.OUTSIDE
    }

    test("toolAllowedBy: empty list allows all, globs match, result_read and tool_search always stay") {
        toolAllowedBy(emptyList(), "bash") shouldBe true
        toolAllowedBy(listOf("read_file", "github__*"), "github__list_issues") shouldBe true
        toolAllowedBy(listOf("read_file"), "bash") shouldBe false
        toolAllowedBy(listOf("read_file"), "result_read") shouldBe true
        toolAllowedBy(listOf("read_file"), "tool_search") shouldBe true
    }

    test("AgentProfiles saves, lists, finds and removes profiles") {
        val dir = Files.createTempDirectory("profiles")
        val store = AgentProfiles(dir)
        store.list() shouldBe emptyList()
        val p = AgentDefinition("work", "Work things.", "Be brief.", listOf("read_file"), permissionMode = PermissionMode.ASK)
        store.save(p)
        store.find("work") shouldBe p
        store.list().map { it.name } shouldBe listOf("work")
        store.remove("work") shouldBe true
        store.find("work") shouldBe null
        store.remove("work") shouldBe false
    }

    test("AgentProfiles refuses names that can't be one file on every OS") {
        listOf("../x", "Work", "con", "NUL".lowercase(), "com1", "lpt9", "", "a b", "a/b", "a\\b").forEach { bad ->
            (profileNameProblem(bad) != null) shouldBe true
        }
        profileNameProblem("work-2_x") shouldBe null
        val store = AgentProfiles(Files.createTempDirectory("profiles"))
        shouldThrow<IllegalArgumentException> { store.save(AgentDefinition("con", "d", "", emptyList())) }
            .message shouldContain "con"
    }

    test("a profile file whose name doesn't match its file is not found under another name") {
        val dir = Files.createTempDirectory("profiles")
        Files.writeString(dir.resolve("a.md"), "---\nname: b\ndescription: d\n---\n")
        AgentProfiles(dir).find("a") shouldBe null
    }
})
