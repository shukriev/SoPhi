package dev.sophi.cli

import dev.sophi.core.agent.AgentProfiles
import dev.sophi.core.agent.PermissionMode
import dev.sophi.core.dryrun.PlanFirst
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

class ProfileCommandTest : FunSpec({
    fun actions(): Triple<ProfileActions, AgentProfiles, MutableList<String>> {
        val store = AgentProfiles(tempdir().toPath())
        val out = mutableListOf<String>()
        return Triple(ProfileActions(store) { out += it }, store, out)
    }

    test("create, show, edit, list and remove a profile") {
        val (a, store, out) = actions()
        a.create("work", ProfileChanges(description = "Work.", model = "qwen3", tools = "read_file, github__*",
            mode = "ask", planFirst = "every", skills = "s1", knowledge = "papers", prompt = "Be brief.")) shouldBe true
        val p = store.find("work")!!
        p.allowedTools shouldBe listOf("read_file", "github__*")
        p.permissionMode shouldBe PermissionMode.ASK
        p.planFirst shouldBe PlanFirst.EVERY
        p.knowledge shouldBe listOf("papers")
        p.systemPrompt shouldBe "Be brief."

        a.edit("work", ProfileChanges(model = "", tools = "", mode = "auto")) shouldBe true
        store.find("work")!!.let { it.model shouldBe null; it.allowedTools shouldBe emptyList(); it.permissionMode shouldBe PermissionMode.AUTO; it.skills shouldBe listOf("s1") }

        out.clear(); a.list(); out.joinToString("\n") shouldContain "work"
        out.clear(); a.show("work"); out.joinToString("\n") shouldContain store.file("work").toString()
        a.remove("work") shouldBe true
        store.find("work") shouldBe null
    }

    test("create refuses a duplicate, a bad name, a bad mode and an unknown provider") {
        val (a, _, out) = actions()
        a.create("work", ProfileChanges()) shouldBe true
        a.create("work", ProfileChanges()) shouldBe false
        out.last() shouldContain "sophi profile edit work"
        a.create("Work", ProfileChanges()) shouldBe false
        a.create("x", ProfileChanges(mode = "root")) shouldBe false
        out.last() shouldContain "ask|auto|god"
        a.create("y", ProfileChanges(provider = "paid")) shouldBe false
        out.last() shouldContain "local"
        a.edit("nope", ProfileChanges()) shouldBe false
        a.remove("nope") shouldBe false
    }

    test("the user's mode from the flags, then lowered by a profile") {
        userMode(auto = false, god = false) shouldBe PermissionMode.ASK
        userMode(auto = true, god = false) shouldBe PermissionMode.AUTO
        userMode(auto = true, god = true) shouldBe PermissionMode.GOD
    }

    test("provider and model: a flag beats the profile, the profile beats saved settings; a new provider drops the saved base URL") {
        val p = dev.sophi.core.agent.AgentDefinition("p", "d", "", emptyList(), model = "big", provider = "claude")
        profileProvider("local", "http://x/v1", "small", p, flagged = emptySet()) shouldBe Triple("claude", null, "big")
        profileProvider("local", "http://x/v1", "small", p, flagged = setOf("model")) shouldBe Triple("claude", null, "small")
        profileProvider("local", "http://x/v1", "small", p, flagged = setOf("provider", "base-url")) shouldBe Triple("local", "http://x/v1", "big")
        profileProvider("local", "http://x/v1", "small", p.copy(provider = "local"), flagged = emptySet()) shouldBe Triple("local", "http://x/v1", "big")
        profileProvider("local", "http://x/v1", "small", null, flagged = emptySet()) shouldBe Triple("local", "http://x/v1", "small")
    }

    test("sophi schedule profile sets and clears a task's profile, and refuses an unknown one") {
        val (_, profiles, _) = actions()
        profiles.save(dev.sophi.core.agent.AgentDefinition("work", "d", "", emptyList()))
        val home = tempdir().toPath()
        val tasks = TaskStore(home.resolve("tasks.json"))
        val t = tasks.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p"))
        val out = mutableListOf<String>()
        ScheduleProfile(home, profiles) { out += it }.run(t.id, "work") shouldBe true
        tasks.get(t.id)!!.profile shouldBe "work"
        ScheduleProfile(home, profiles) { out += it }.run(t.id, "ghost") shouldBe false
        out.last() shouldContain "ghost"
        ScheduleProfile(home, profiles) { out += it }.run(t.id, null) shouldBe true
        tasks.get(t.id)!!.profile shouldBe null
    }

    test("start notes: a mode the profile can't have, and knowledge stores this build can't attach") {
        val p = dev.sophi.core.agent.AgentDefinition("p", "d", "", emptyList(), permissionMode = PermissionMode.GOD, knowledge = listOf("papers"))
        val notes = profileNotes(p, PermissionMode.ASK)
        notes[0] shouldContain "stays at ask"
        notes[1] shouldContain "papers"
        profileNotes(p.copy(permissionMode = PermissionMode.ASK, knowledge = emptyList()), PermissionMode.GOD) shouldBe emptyList()
    }
})
