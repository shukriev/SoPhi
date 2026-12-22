package dev.sophi.cli

import dev.sophi.ai.api.LLMProvider
import dev.sophi.ai.api.LLMResponse
import dev.sophi.ai.api.TokenUsage
import dev.sophi.core.agent.AgentConfig
import dev.sophi.core.tools.ConfirmationPolicy
import dev.sophi.core.tools.ToggleableConfirmationPolicy
import dev.sophi.core.session.AgentSession
import dev.sophi.core.session.EntryRole
import dev.sophi.core.session.SessionManager
import dev.sophi.core.session.SessionMeta
import dev.sophi.learning.LearningConfig
import dev.sophi.learning.LearningPlugin
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import dev.sophi.sdk.Sophi
import dev.sophi.sdk.SophiRuntime
import dev.sophi.skills.SkillRegistry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.io.path.writeText

class SlashCommandsTest : FunSpec({
    val sessionManager = mockk<SessionManager>(relaxed = true)
    val config = AgentConfig(model = "test-model")
    val output = mutableListOf<String>()

    beforeTest {
        clearMocks(sessionManager)
        output.clear()
    }

    /** A real runtime over a temp sessions dir: /branch, /checkout and /compact run on it. */
    fun runtimeWith(llm: LLMProvider = mockk()): SophiRuntime = Sophi.runtime {
        provider = llm
        model = "test-model"
        contextWindowTokens(100_000)
        sessionsDir = tempdir().toPath()
        confirmationPolicy(ConfirmationPolicy.ALLOW_ALL)
    }

    fun makeSession(pairs: Int = 0): AgentSession {
        val s = AgentSession(id = "s1")
        repeat(pairs) { i ->
            s.append(EntryRole.USER, "msg $i")
            s.append(EntryRole.ASSISTANT, "resp $i")
        }
        return s
    }

    test("/list outputs one line per session") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        every { sessionManager.list() } returns listOf(
            SessionMeta("sess-1", 4, 1000L),
            SessionMeta("sess-2", 8, 2000L)
        )
        handler.handle("/list", AgentSession(id = "x"))
        output shouldBe listOf("sess-1  4 entries", "sess-2  8 entries")
    }

    test("/list shows empty message when no sessions") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        every { sessionManager.list() } returns emptyList()
        handler.handle("/list", AgentSession(id = "x"))
        output shouldBe listOf("No saved sessions.")
    }

    test("/auto toggles auto mode on and off") {
        val toggle = ToggleableConfirmationPolicy(ConfirmationPolicy.ALLOW_ALL, ConfirmationPolicy.DENY_ALL, autoModeEnabled = false)
        val handler = SlashHandler(sessionManager, null, config, autoModeToggle = toggle) { output.add(it) }

        handler.handle("/auto", AgentSession(id = "x"))
        toggle.autoModeEnabled shouldBe true
        output shouldBe listOf("Auto mode: on")

        handler.handle("/auto", AgentSession(id = "x"))
        toggle.autoModeEnabled shouldBe false
        output shouldBe listOf("Auto mode: on", "Auto mode: off")
    }

    test("/auto in a profile set to ask turns auto on and warns that it overrides the profile for this session") {
        val toggle = ToggleableConfirmationPolicy(ConfirmationPolicy.ALLOW_ALL, ConfirmationPolicy.DENY_ALL, autoModeEnabled = false)
        val handler = SlashHandler(sessionManager, null, config, autoModeToggle = toggle, askProfile = "research") { output.add(it) }

        handler.handle("/auto", AgentSession(id = "x"))
        toggle.autoModeEnabled shouldBe true
        output shouldBe listOf(
            "Auto mode: on",
            "Note: profile research is set to ask before writes; /auto overrides that for this session.",
        )

        handler.handle("/auto", AgentSession(id = "x"))
        toggle.autoModeEnabled shouldBe false
        output.last() shouldBe "Auto mode: off"
    }

    test("/auto reports unavailable when no toggle is configured") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/auto", AgentSession(id = "x"))
        output shouldBe listOf("Auto mode is not available in this session.")
    }

    test("/branch shows numbered entries with role and content preview") {
        val rt = runtimeWith()
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        val session = makeSession(pairs = 1)
        handler.handle("/branch", session)
        output shouldHaveSize 2
        output[0].contains("USER") shouldBe true
        output[1].contains("ASSISTANT") shouldBe true
    }

    test("/branch shows empty message for empty session") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/branch", AgentSession(id = "s1"))
        output shouldBe listOf("(empty)")
    }

    test("/checkout switches session tip to the given entry id") {
        val rt = runtimeWith()
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        val session = makeSession(pairs = 2)
        val targetId = session.branch().first().id
        handler.handle("/checkout $targetId", session)
        session.tip?.id shouldBe targetId
        output shouldHaveSize 1
        output[0] shouldBe "Checked out entry $targetId"
    }

    test("/checkout saves the session so a resume lands on the checked-out entry") {
        val rt = runtimeWith()
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        val session = makeSession(pairs = 2)
        handler.handle("/checkout ${session.branch().first().id}", session)
        rt.sessionManager.load(session.id).tip?.id shouldBe session.branch().first().id
    }

    test("/checkout with a bad id saves nothing") {
        val rt = runtimeWith()
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        val session = makeSession(pairs = 1)
        handler.handle("/checkout nope", session)
        shouldThrow<Exception> { rt.sessionManager.load(session.id) }
    }

    test("/checkout with no argument shows usage message") {
        val rt = runtimeWith()
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        handler.handle("/checkout", AgentSession(id = "s1"))
        output shouldBe listOf("Usage: /checkout <entry-id>")
    }

    test("/checkout with invalid id outputs error without throwing") {
        val rt = runtimeWith()
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        handler.handle("/checkout nonexistent-id", AgentSession(id = "s1"))
        output shouldHaveSize 1
        output[0].startsWith("Error:") shouldBe true
    }

    test("/compact compacts session, saves it, and reports entry count") {
        val provider = mockk<LLMProvider>()
        coEvery { provider.complete(any()) } returns LLMResponse.Text("summary", TokenUsage(0, 0))
        val rt = runtimeWith(provider)
        val handler = SlashHandler(rt.sessionManager, rt, config) { output.add(it) }
        val session = makeSession(pairs = 4)  // 8 entries — more than keepRecentCount=4
        val compacted = handler.handle("/compact", session)
        rt.sessionManager.load(compacted.id).branch().size shouldBe compacted.branch().size
        output shouldHaveSize 1
        output[0].startsWith("Compacted to") shouldBe true
    }

    test("/compact without compactor configured shows error") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/compact", AgentSession(id = "s1"))
        output shouldBe listOf("No compactor configured.")
    }

    test("unknown command points at /help") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/banana", AgentSession(id = "s1"))
        output shouldBe listOf("Unknown command: /banana  Type /help for the list.")
    }

    test("/schedule (no args) lists tasks with their enabled/paused state") {
        val scheduleDir = tempdir().toPath()
        val taskStore = TaskStore(scheduleDir.resolve("tasks.json"))
        taskStore.add(ScheduledTask(name = "t1", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p"))
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = scheduleDir) { output.add(it) }
        handler.handle("/schedule", AgentSession(id = "s1"))
        output shouldHaveSize 1
        output[0] shouldContain "t1"
        output[0] shouldContain "enabled"
    }

    test("/schedule list shows 'No scheduled tasks.' when empty") {
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = tempdir().toPath()) { output.add(it) }
        handler.handle("/schedule list", AgentSession(id = "s1"))
        output shouldBe listOf("No scheduled tasks.")
    }

    test("/schedule pause pauses a task by id") {
        val scheduleDir = tempdir().toPath()
        val taskStore = TaskStore(scheduleDir.resolve("tasks.json"))
        val task = taskStore.add(ScheduledTask(name = "t1", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p"))
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = scheduleDir) { output.add(it) }
        handler.handle("/schedule pause ${task.id}", AgentSession(id = "s1"))
        output shouldBe listOf("Paused ${task.id}")
        taskStore.get(task.id)?.enabled shouldBe false
    }

    test("/schedule pause with no id shows usage") {
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = tempdir().toPath()) { output.add(it) }
        handler.handle("/schedule pause", AgentSession(id = "s1"))
        output shouldBe listOf("Usage: /schedule pause <task-id>")
    }

    test("/schedule resume resumes a paused task by id") {
        val scheduleDir = tempdir().toPath()
        val taskStore = TaskStore(scheduleDir.resolve("tasks.json"))
        val task = taskStore.add(ScheduledTask(
            name = "t1", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p", enabled = false
        ))
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = scheduleDir) { output.add(it) }
        handler.handle("/schedule resume ${task.id}", AgentSession(id = "s1"))
        output shouldBe listOf("Resumed ${task.id}")
        taskStore.get(task.id)?.enabled shouldBe true
    }

    test("/schedule remove removes a task by id") {
        val scheduleDir = tempdir().toPath()
        val taskStore = TaskStore(scheduleDir.resolve("tasks.json"))
        val task = taskStore.add(ScheduledTask(name = "t1", trigger = Trigger.Interval(60), mode = TaskMode.Recurring, prompt = "p"))
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = scheduleDir) { output.add(it) }
        handler.handle("/schedule remove ${task.id}", AgentSession(id = "s1"))
        output shouldBe listOf("Removed ${task.id}")
        taskStore.get(task.id) shouldBe null
    }

    test("/schedule log shows 'No run history.' when empty") {
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = tempdir().toPath()) { output.add(it) }
        handler.handle("/schedule log", AgentSession(id = "s1"))
        output shouldBe listOf("No run history.")
    }

    test("/schedule with an unknown subcommand reports it") {
        val handler = SlashHandler(sessionManager, null, config, scheduleDir = tempdir().toPath()) { output.add(it) }
        handler.handle("/schedule banana", AgentSession(id = "s1"))
        output shouldHaveSize 1
        output[0] shouldContain "Unknown /schedule subcommand"
    }

    test("/feedback shows disabled message when learning is not enabled") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/feedback list", AgentSession(id = "s1"))
        output shouldBe listOf("Learning is not enabled.")
    }

    test("/calendar shows disabled message when no provider/calendarProvider was wired") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/calendar list", AgentSession(id = "s1"))
        output shouldBe listOf("Calendar is not enabled.")
    }

    test("/feedback list shows 'No feedback records.' when empty") {
        val home = tempdir().toPath()
        val learning = LearningPlugin(LearningConfig(home = home, scope = "/proj"))
        val handler = SlashHandler(sessionManager, null, config, learning, learningHome = home) { output.add(it) }
        handler.handle("/feedback list /proj", AgentSession(id = "s1"))
        output shouldBe listOf("No feedback records.")
    }

    test("/feedback list shows a recorded feedback entry from the same learning home") {
        val home = tempdir().toPath()
        val learning = LearningPlugin(LearningConfig(home = home, scope = "/proj"))
        learning.recordExplicitFeedback("s1", 0, "positive", "great answer")
        val handler = SlashHandler(sessionManager, null, config, learning, learningHome = home) { output.add(it) }
        handler.handle("/feedback list /proj", AgentSession(id = "s1"))
        output shouldHaveSize 1
        output[0] shouldContain "positive"
        output[0] shouldContain "great answer"
    }

    test("/feedback delete with no id shows usage") {
        val home = tempdir().toPath()
        val learning = LearningPlugin(LearningConfig(home = home, scope = "/proj"))
        val handler = SlashHandler(sessionManager, null, config, learning, learningHome = home) { output.add(it) }
        handler.handle("/feedback delete", AgentSession(id = "s1"))
        output shouldBe listOf("Usage: /feedback delete <id>")
    }

    test("/lessons shows disabled message when learning is not enabled") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/lessons list", AgentSession(id = "s1"))
        output shouldBe listOf("Learning is not enabled.")
    }

    test("/lessons list shows 'No lessons.' when empty") {
        val home = tempdir().toPath()
        val learning = LearningPlugin(LearningConfig(home = home, scope = "/proj"))
        val handler = SlashHandler(sessionManager, null, config, learning, learningHome = home) { output.add(it) }
        handler.handle("/lessons list /proj", AgentSession(id = "s1"))
        output shouldBe listOf("No lessons.")
    }

    test("/lessons archive with no id shows usage") {
        val home = tempdir().toPath()
        val learning = LearningPlugin(LearningConfig(home = home, scope = "/proj"))
        val handler = SlashHandler(sessionManager, null, config, learning, learningHome = home) { output.add(it) }
        handler.handle("/lessons archive", AgentSession(id = "s1"))
        output shouldBe listOf("Usage: /lessons archive <id>")
    }

    test("/skill lists installed skills with descriptions") {
        val dir = tempdir().toPath()
        dir.resolve("code-review.md").writeText("---\ntitle: Code Review\ndescription: Reviews a diff\n---\n\nBody.")
        val registry = SkillRegistry.load(dir.resolve("no-global"), dir)
        val handler = SlashHandler(sessionManager, null, config, skillRegistry = registry) { output.add(it) }
        handler.handle("/skill", AgentSession(id = "s1"))
        output shouldBe listOf("code-review: Reviews a diff")
    }

    test("/skill list shows a message when no skills are installed") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/skill list", AgentSession(id = "s1"))
        output shouldBe listOf("No skills installed.")
    }

    test("/skill <id> injects the skill body as a TOOL_RESULT entry") {
        val dir = tempdir().toPath()
        dir.resolve("code-review.md").writeText("---\ntitle: Code Review\n---\n\nFollow these steps.")
        val registry = SkillRegistry.load(dir.resolve("no-global"), dir)
        val handler = SlashHandler(sessionManager, null, config, skillRegistry = registry) { output.add(it) }
        val session = AgentSession(id = "s1")
        handler.handle("/skill code-review", session)
        session.tip?.role shouldBe EntryRole.TOOL_RESULT
        session.tip?.content shouldBe "Follow these steps."
        output shouldBe listOf("Injected skill: code-review")
    }

    test("/skill <id> saves the session, so exiting right after keeps the skill") {
        val dir = tempdir().toPath()
        dir.resolve("code-review.md").writeText("---\ntitle: Code Review\n---\n\nFollow these steps.")
        val registry = SkillRegistry.load(dir.resolve("no-global"), dir)
        val handler = SlashHandler(sessionManager, null, config, skillRegistry = registry) { output.add(it) }
        val session = AgentSession(id = "s1")
        handler.handle("/skill code-review", session)
        verify(exactly = 1) { sessionManager.save(session) }
    }

    test("/skill <unknown-id> reports an error without touching the session") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        val session = AgentSession(id = "s1")
        handler.handle("/skill nonexistent", session)
        session.entries shouldHaveSize 0
        output shouldBe listOf("Unknown skill: nonexistent. Run /skill list to see available skills.")
    }

    test("/goal with no controller wired prints that goal mode is unavailable") {
        val handler = SlashHandler(sessionManager, null, config, goalController = null) { output.add(it) }
        val session = makeSession()
        handler.handle("/goal do something", session)
        output.any { it.contains("Goal mode is not available") } shouldBe true
    }

    test("/export writes the current session as HTML") {
        val mgr = dev.sophi.core.session.FileSessionManager(tempdir().toPath())
        val session = AgentSession(id = "s1").also { it.append(EntryRole.USER, "hello export"); mgr.save(it) }
        val out = tempdir().toPath().resolve("s.html")
        SlashHandler(mgr, null, config) { output.add(it) }.handle("/export $out", session)
        output.single() shouldContain "Wrote $out"
        java.nio.file.Files.readString(out) shouldContain "hello export"
    }

    test("/help prints one line per command; an unknown command points at it") {
        val handler = SlashHandler(sessionManager, null, config) { output.add(it) }
        handler.handle("/help", AgentSession(id = "x"))
        val text = output.joinToString("\n")
        SLASH_HELP.forEach { (cmd, _) -> text shouldContain cmd }
        listOf("/skill", "/goal", "/undo", "/settings", "/help").forEach { c -> SLASH_HELP.any { it.first.startsWith(c) } shouldBe true }
        output.clear()
        handler.handle("/nope", AgentSession(id = "x"))
        output.single() shouldBe "Unknown command: /nope  Type /help for the list."
    }

    context("runbooks") {
        fun handlerFor(f: RunbookFixture, vararg answers: String): SlashHandler {
            f.rt.saveRunbook("plan_q", "offboard", mapOf("name" to "Quinn Tempest"), "Offboard a person")
            val input = ScriptedInputSource(answers.toList())
            return SlashHandler(sessionManager, f.rt, config, input = input, planFirst = PlanFirstHost(f.rt, input, output = { output.add(it) })) { output.add(it) }
        }

        test("/run replays: the plan is reviewed, approved, and the change runs") {
            val f = runbookFixture()
            handlerFor(f, "A").handle("/run offboard name=Ari Novak", AgentSession(id = "s1"))
            f.disable.calls shouldBe listOf("""{"user_id":"u-105"}""")
            output.joinToString("\n") shouldContain "runbook offboard v1"
            output.joinToString("\n") shouldNotContain "Save it to run again"
            f.rt.plans().single { it.id != "plan_q" }.sessionId shouldBe "s1"
        }

        test("/run with no name prints usage; a typo'd input stops before any prompt") {
            val f = runbookFixture()
            val h = handlerFor(f)
            h.handle("/run", AgentSession(id = "s1"))
            output.last() shouldContain "Usage: /run <name>"
            output.clear()
            h.handle("/run offboard nmae=x", AgentSession(id = "s1"))
            output.joinToString("\n") shouldContain "has no input nmae"
            output.joinToString("\n") shouldNotContain "name ("
            f.disable.calls shouldBe emptyList()
        }

        test("/runbooks save without an id takes the newest plan of this session, not another session's, and the report speaks REPL") {
            val f = runbookFixture()
            val h = handlerFor(f)
            val store = f.rt.planFirst!!.store
            val ari = QUINN_PLAN.copy(steps = listOf(QUINN_PLAN.steps[0].copy(args = """{"user_id":"u-105"}""")))
            store.save(ari.copy(id = "plan_new", createdAtMs = 5, sessionId = "s"))
            store.save(QUINN_PLAN.copy(id = "plan_other", createdAtMs = 9, sessionId = "other"))
            h.handle("/runbooks save ari name=Ari Novak", AgentSession(id = "s"))
            output.joinToString("\n") shouldContain "Saved ari v1"
            output.joinToString("\n") shouldContain "run it with: /run ari"
            output.joinToString("\n") shouldNotContain "sophi run"
        }

        test("/runbooks save without an id skips a runbook's own plan, as save_runbook does") {
            val f = runbookFixture()
            val h = handlerFor(f)
            f.rt.planFirst!!.store.save(QUINN_PLAN.copy(id = "plan_rb", createdAtMs = 9, runbook = "offboard@1"))
            h.handle("/runbooks save quinn name=Quinn Tempest", AgentSession(id = "s"))
            output.joinToString("\n") shouldContain "Saved quinn v1"
            f.rt.runbook("quinn")!!.from shouldBe "plan_q"
        }

        test("/runbooks lists; save without a plan id takes this session's newest plan; /help lists both") {
            val f = runbookFixture()
            val h = handlerFor(f)
            h.handle("/runbooks", AgentSession(id = "s1"))
            output.joinToString("\n") shouldContain "offboard  v1  name"
            output.clear()
            h.handle("/runbooks save offboard2 name=Quinn Tempest", AgentSession(id = "s"))
            output.joinToString("\n") shouldContain "Saved offboard2 v1"
            output.clear()
            h.handle("/runbooks save offboard3 name=x", AgentSession(id = "none"))
            output.joinToString("\n") shouldContain "No plan to save"
            output.clear()
            h.handle("/help", AgentSession(id = "s1"))
            output.joinToString("\n").let { it shouldContain "/run <name>"; it shouldContain "/runbooks" }
        }
    }
})
