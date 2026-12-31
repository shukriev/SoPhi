package dev.sophi.cli

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import dev.sophi.cli.streaming.StreamingTurnPresenter
import dev.sophi.core.agent.TurnEvent
import java.io.File
import java.time.Instant

class ConsoleGoldenTest : FunSpec({
    test("tool-rows") {
        withDslPalette {
            var t = Instant.EPOCH
            val p = StreamingTurnPresenter(now = { t })
            val lines = mutableListOf<String>()
            fun feed(e: TurnEvent) { (p.feed(e) as? StreamingTurnPresenter.Rendered.ToolLine)?.let { lines += it.text } }
            fun tool(name: String, args: String, result: String, ms: Long, err: Boolean = false) {
                feed(TurnEvent.ToolCallStarted(name, args)); feed(TurnEvent.ToolCallFinished(name, result, err, ms, args))
            }
            feed(TurnEvent.ReasoningToken("a")); t = t.plusMillis(2400); feed(TurnEvent.ReasoningToken("b"))
            tool("grep", """{"pattern":"@PostMapping(\"/login\")"}""", "api/src/main/kotlin/acme/auth/LoginController.kt:31", 100)
            tool("read_file", """{"path":"LoginController.kt"}""", "", 0)
            tool("glob", """{"pattern":"**/*RateLimit*.kt"}""", "no matches", 0)
            tool("bash", """{"command":"./gradlew :api:test"}""", "1 failure", 38_000, err = true)
            assertGolden("tool-rows", lines.joinToString("\n"))
        }
    }

    test("goal-progress") {
        withDslPalette {
            val titles = listOf("Read the release workflow", "Bump the japicmp baseline to 1.2.0", "Run the SDK compatibility check",
                "Push the tag v1.2.1", "Poll repo1.maven.org for the 1.2.1 pom", "Report what was published")
            val plan = dev.sophi.core.agent.plan.Plan(id = "plan_1", goalPrompt = "release",
                steps = titles.mapIndexed { i, t -> dev.sophi.core.agent.plan.PlanStep(id = "s${i + 1}", instruction = t) })
            var t = 0L
            val r = dev.sophi.cli.goal.GoalRenderer(dev.sophi.core.session.AgentSession(id = "s"), plan, LiveRegion(StringBuilder()) { 112 }, {},
                autoExitTokenView = true, model = "qwen3-30b-a3b", now = { t }, height = { 40 })
            fun done(i: Int) = plan.steps[i - 1].copy(status = dev.sophi.core.agent.plan.StepStatus.Done)
            kotlinx.coroutines.runBlocking {
                for ((i, ms) in listOf(1 to 400L, 2 to 12_000L)) {
                    r.handle(dev.sophi.core.agent.plan.PlanProgressEvent.StepStarted("plan_1", plan.steps[i - 1], 1)); t += ms
                    r.handle(dev.sophi.core.agent.plan.PlanProgressEvent.StepFinished("plan_1", done(i), 1, "ok"))
                }
                r.handle(dev.sophi.core.agent.plan.PlanProgressEvent.StepStarted("plan_1", plan.steps[2], 1))
                r.handle(dev.sophi.core.agent.plan.PlanProgressEvent.Escalating("plan_1", "s3", 0.42, "qwen3-30b-a3b"))
                r.handle(dev.sophi.core.agent.plan.PlanProgressEvent.Replanned(plan, "s4", "Central search lags behind downloads"))
            }
            val t0 = Instant.EPOCH
            t += 41_000
            val spinner = dev.sophi.cli.streaming.StreamingIndicator.renderSpinner(
                dev.sophi.cli.streaming.StreamingPhase.ExecutingTool("bash", """{"command":"mvn verify -B -pl sophi-sdk -am -DskipTests"}""", t0),
                2, t0.plusMillis(12_300), width = 112 - 8)
            assertGolden("goal-progress", r.checklist(spinner))
        }
    }

    test("my-day") {
        withDslPalette {
            val utc = java.time.ZoneOffset.UTC
            val now = Instant.parse("2026-12-17T08:12:00Z").toEpochMilli()
            fun at(h: Int, m: Int = 0) = Instant.parse("2026-12-17T00:00:00Z").plusSeconds(h * 3_600L + m * 60L).toEpochMilli()
            fun task(id: String, name: String, trigger: dev.sophi.schedule.model.Trigger, mode: dev.sophi.schedule.model.TaskMode, paused: String? = null) =
                dev.sophi.schedule.model.ScheduledTask(id = id, name = name, trigger = trigger, mode = mode, prompt = "p", enabled = paused == null, pausedReason = paused)
            val scheduleDir = java.nio.file.Files.createTempDirectory("day-schedule")
            java.nio.file.Files.writeString(scheduleDir.resolve("tasks.json"), kotlinx.serialization.json.Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(dev.sophi.schedule.model.ScheduledTask.serializer()), listOf(
                    task("t1", "uptime check", dev.sophi.schedule.model.Trigger.Cron("0 14 * * *"), dev.sophi.schedule.model.TaskMode.Recurring),
                    task("t2", "status page", dev.sophi.schedule.model.Trigger.Interval(600), dev.sophi.schedule.model.TaskMode.Watch("https://status.example")),
                    task("t3", "api health", dev.sophi.schedule.model.Trigger.Interval(300),
                        dev.sophi.schedule.model.TaskMode.Check(dev.sophi.schedule.model.Probe.Http("https://api.example/health"))),
                    task("t4", "nightly backup", dev.sophi.schedule.model.Trigger.Cron("0 2 * * *"), dev.sophi.schedule.model.TaskMode.Recurring, paused = "disk full"))))
            val plans = dev.sophi.core.dryrun.ChangePlanStore(java.nio.file.Files.createTempDirectory("day-plans")).apply {
                save(dev.sophi.core.dryrun.ChangePlan("plan_4e2a", at(7), "offboard jane@acme.com", "s1", reads = emptyList(), steps = emptyList(), runbook = "offboard@3"))
            }
            val reports = dev.sophi.core.reports.ReportStore(java.nio.file.Files.createTempDirectory("day-reports"), utc).apply {
                save("Postgres 17 upgrade notes", "research", "Upgrade in place [1].", listOf(dev.sophi.core.reports.ReportSource(1, "https://postgresql.org/docs", null)), null, "m", nowMs = at(7, 40))
            }
            val calendar = io.mockk.mockk<dev.sophi.calendar.provider.CalendarProvider>().also {
                io.mockk.every { it.listCalendars() } returns listOf(dev.sophi.calendar.model.CalendarInfo("Home", "Home", isDefault = true))
                io.mockk.every { it.list("Home", any(), any()) } returns listOf(
                    dev.sophi.calendar.model.CalendarEvent(title = "Team offsite", allDay = true, startDate = "2026-12-17", endDate = "2026-12-18"),
                    dev.sophi.calendar.model.CalendarEvent(title = "Standup", start = at(8), end = at(8, 30)),
                    dev.sophi.calendar.model.CalendarEvent(title = "Dentist", start = at(14), end = at(15), location = "Riverside Dental"))
            }
            val text = kotlinx.coroutines.runBlocking {
                dayText(scheduleDir, reports, now, { error("no model") }, { calendar }, { listOf("send the invoice to Acme", "call Ana back") }, plans, utc)
            }
            assertGolden("my-day", (listOf(paint(Role.P, YOU_PROMPT) + " /day") + paintDay(text)).joinToString("\n"))
        }
    }

    test("reports-list") {
        withDslPalette {
            fun at(day: String) = java.time.LocalDate.parse(day).atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val store = dev.sophi.core.reports.ReportStore(java.nio.file.Files.createTempDirectory("reports-list")).apply {
                save("Zebra migration routes", "research", "Zebras migrate [1] [2].", listOf(
                    dev.sophi.core.reports.ReportSource(1, "https://z.example/a", null), dev.sophi.core.reports.ReportSource(2, "https://z.example/b", null),
                    dev.sophi.core.reports.ReportSource(3, "https://z.example/c", null), dev.sophi.core.reports.ReportSource(4, "https://z.example/d", null)),
                    null, "m", nowMs = at("2026-12-16"))
                save("Heron census", "research", "Herons nest in reeds.", listOf(dev.sophi.core.reports.ReportSource(1, "https://h.example", null)), null, "m",
                    verified = false, nowMs = at("2026-12-17"))
            }
            val out = mutableListOf(paint(Role.P, YOU_PROMPT) + " /reports")
            reportsAction(store, emptyList(), { out += it }, ::paintReportLine)
            assertGolden("reports-list", out.joinToString("\n"))
        }
    }

    test("every non-ASCII glyph in a golden is on the allowed list (docs/cli-console.md), and none is an emoji") {
        // The en and em dash are punctuation in what the SDK writes (`15:00–16:00`, `id — title`), not glyphs.
        val allowed = "✓✗→←●┃◇◉○↻↑↓⤷↪▰▱›─…·–—▀▄█".codePoints().toArray().toSet()
        val bad = File("src/test/resources/console").listFiles { f -> f.extension == "dsl" }.orEmpty().flatMap { f ->
            f.readText().codePoints().toArray()
                .filter { it > 127 && it !in allowed && it !in 0xE000..0xE002 && it !in 0x2800..0x28FF } // DSL markers, braille spinner
                .map { "${f.name}: U+%04X".format(it) }
        }
        bad.shouldBeEmpty()
    }

    test("status-bar") {
        withDslPalette {
            val s = BarState(Activity.Running("bash"), "Ask before writes", "off", 18, 32_768)
            assertGolden("status-bar", listOf(s, s.copy(activity = Activity.NeedsYou("permission")), s.copy(activity = Activity.Idle))
                .joinToString("\n") { barLine(it, 112) })
        }
    }

    fun banner(width: Int, octopus: Boolean) = header("1.2.1", "local · qwen3-30b-a3b on LM Studio", "New session · ~/code/acme-api",
        listOf("Memory · 412 facts", "Skills · 23", "MCP · 2 servers connected"), width, octopus)

    test("header") {
        withDslPalette {
            assertGolden("header", banner(112, octopus = true))
            assertGolden("header-plain", banner(112, octopus = false))
        }
    }

    test("update notice") {
        val cache = kotlin.io.path.createTempDirectory("golden-update").resolve("u.json")
        UpdateCheck(cache, fetch = { RELEASES_JSON }).refreshIfStale()
        withDslPalette { assertGolden("update-notice", UpdateCheck(cache, fetch = { null }).notice("1.5.0")!!) }
    }

    test("restart-question") {
        withDslPalette {
            assertGolden("restart-question", restartQuestion(listOf(
                "job_1  running  95s  npm run dev",
                "sub_2  running  explore  2m  map the auth module")))
        }
    }

    test("slash-hints") {
        withDslPalette { assertGolden("slash-hints", paint(Role.P, YOU_PROMPT) + " /re\n" + paintedHints("/re", 112, 20)) }
    }

    test("working") {
        withDslPalette {
            var t = Instant.EPOCH
            val p = StreamingTurnPresenter(now = { t }, width = { 112 }, octopus = true)
            p.feed(TurnEvent.ToolCallStarted("read_file", """{"path":"LoginController.kt"}"""))
            t = t.plusMillis(2_300)
            assertGolden("working", p.renderFrame())
        }
    }

    test("an unknown width counts as 80 columns, as elsewhere in the console") {
        withDslPalette { banner(0, octopus = true).lines().dropLast(1) shouldBe banner(80, octopus = true).lines().dropLast(1) }
    }

    test("a narrow header leaves the octopus out") {
        withDslPalette { banner(60, octopus = true) shouldBe banner(60, octopus = false) }
    }

    fun promptOutput(requests: List<dev.sophi.core.tools.ConfirmationRequest>): String {
        val rec = com.github.ajalt.mordant.terminal.TerminalRecorder(width = 112)
        val dir = java.nio.file.Files.createTempDirectory("golden")
        val rules = dev.sophi.core.permissions.PermissionRules(emptyList(), emptyList(), dir.resolve("p.json"), dir.resolve("t.json"), emptySet())
        val input = ScriptedInputSource(emptyList(), confirmAnswers = listOf(ConfirmAnswer.NO))
        kotlinx.coroutines.runBlocking { TerminalConfirmationPolicy(com.github.ajalt.mordant.terminal.Terminal(terminalInterface = rec), input, rules).confirm(requests) }
        return rec.output().trimEnd('\n')
    }

    test("permission-single") {
        withDslPalette {
            val cmd = "git push --force-with-lease origin build/maven-central"
            val rule = dev.sophi.core.permissions.PermissionRule("bash", cmd, dev.sophi.core.permissions.Effect.ALLOW)
            assertGolden("permission-single", promptOutput(listOf(dev.sophi.core.tools.ConfirmationRequest(
                "c1", "bash", """{"command":"$cmd"}""", dev.sophi.core.tools.RiskLevel.CAUTION, alwaysAllow = listOf(rule)))))
        }
    }

    test("permission-batch") {
        withDslPalette {
            val patch = "--- LoginController.kt\n+++ LoginController.kt\n@@ LoginController.kt:31 @@\n @PostMapping(\"/login\")\n-fun login(req: LoginRequest)\n+fun login(req: LoginRequest, http: HttpServletRequest)"
            fun req(id: String, tool: String, args: String, risk: dev.sophi.core.tools.RiskLevel, preview: String? = null) =
                dev.sophi.core.tools.ConfirmationRequest(id, tool, args, risk, preview, // what alwaysAllowRules gives a path-subject tool: one exact rule per path
                    listOf(dev.sophi.core.permissions.PermissionRule(tool, Regex(""""path":"([^"]+)"""").find(args)!!.groupValues[1], dev.sophi.core.permissions.Effect.ALLOW)))
            assertGolden("permission-batch", promptOutput(listOf(
                req("c1", "write_file", """{"path":"api/src/main/kotlin/acme/auth/LoginRateLimiter.kt"}""", dev.sophi.core.tools.RiskLevel.DESTRUCTIVE),
                req("c2", "apply_patch", """{"path":"api/src/main/kotlin/acme/auth/LoginController.kt"}""", dev.sophi.core.tools.RiskLevel.CAUTION, patch),
                req("c3", "write_file", """{"path":"api/src/test/kotlin/acme/auth/LoginRateLimiterTest.kt"}""", dev.sophi.core.tools.RiskLevel.DESTRUCTIVE))))
        }
    }

    test("ask-user") {
        withDslPalette {
            val rec = com.github.ajalt.mordant.terminal.TerminalRecorder(width = 112)
            val asker = TerminalUserAsker(com.github.ajalt.mordant.terminal.Terminal(terminalInterface = rec), ScriptedInputSource(emptyList(), answers = listOf("a")))
            val choices = listOf("Commit", "Commit and open a PR", "Leave it uncommitted").map { dev.sophi.core.tools.Choice(it) }
            kotlinx.coroutines.runBlocking {
                asker.ask(dev.sophi.core.tools.UserQuestion("s", "Commit this?", choices, allowFreeText = true, unattended = false, deadlineMs = null), null)
            }
            assertGolden("ask-user", rec.output().trimEnd('\n'))
        }
    }

    test("plan-first") {
        withDslPalette {
            fun step(n: Int, tool: String, args: String) = dev.sophi.core.dryrun.PlanStep(n, tool, args, dev.sophi.core.tools.RiskLevel.DESTRUCTIVE, false)
            val steps = listOf(
                step(1, "okta__deactivate_user", """{"id":"00u9f…"}"""),
                step(2, "github__remove_org_member", """{"org":"acme","user":"jdoe"}"""),
                step(3, "slack__deactivate_user", """{"user":"U04…"}"""))
            val read = dev.sophi.core.dryrun.PlanRead("okta__find_user", "{}", "00u9f…", viaHint = false)
            val plan = dev.sophi.core.dryrun.ChangePlan("plan_g", 1L, "offboard jane@acme.com", "s1", reads = listOf(read), steps = steps)
            val out = mutableListOf<String>()
            kotlinx.coroutines.runBlocking { reviewPlan(plan, ScriptedInputSource(listOf("a")), out::add, { it }, width = 112) }
            out += paint(Role.F, YOU_PROMPT) + " A"
            steps.forEach { out += resultLine(plan, dev.sophi.core.dryrun.StepResult(it.n, "ok", "done")) }
            out += planSummary(plan.copy(results = steps.map { dev.sophi.core.dryrun.StepResult(it.n, "ok", "done") }))
            assertGolden("plan-first", out.joinToString("\n"))
        }
    }

    /** The review of [plan] answered `a`, then one `done` row per step and the summary: what a runbook run prints. */
    fun runbookRun(command: String, plan: dev.sophi.core.dryrun.ChangePlan): List<String> {
        val out = mutableListOf(paint(Role.P, YOU_PROMPT) + " " + command)
        kotlinx.coroutines.runBlocking { reviewPlan(plan, ScriptedInputSource(listOf("a")), out::add, { it }, width = 112) }
        out += paint(Role.F, YOU_PROMPT) + " A"
        plan.steps.forEach { out += resultLine(plan, dev.sophi.core.dryrun.StepResult(it.n, "ok", "done")) }
        out += planSummary(plan.copy(results = plan.steps.map { dev.sophi.core.dryrun.StepResult(it.n, "ok", "done") }))
        return out
    }
    fun rbStep(n: Int, tool: String, args: String) = dev.sophi.core.dryrun.PlanStep(n, tool, args, dev.sophi.core.tools.RiskLevel.DESTRUCTIVE, false)
    fun rbRead(tool: String, result: String) = dev.sophi.core.dryrun.PlanRead(tool, "{}", result, viaHint = false)

    test("runbook-plan") {
        withDslPalette {
            val plan = dev.sophi.core.dryrun.ChangePlan("plan_r", 1L, "offboard jane@acme.com", "s1", runbook = "offboard@3",
                reads = listOf(rbRead("okta__find_user", "00u9f…"), rbRead("github__list_org_members", "jdoe"), rbRead("slack__lookup_by_email", "U04…")),
                steps = listOf(
                    rbStep(1, "okta__deactivate_user", """{"id":"00u9f…"}"""),
                    rbStep(2, "github__remove_org_member", """{"org":"acme","user":"jdoe"}"""),
                    rbStep(3, "slack__deactivate_user", """{"user_id":"{{s1.id}}"}""")))
            assertGolden("runbook-plan", runbookRun("/run offboard user=jane@acme.com", plan).joinToString("\n"))
        }
    }

    test("runbook-stops") {
        withDslPalette {
            val out = mutableListOf(paint(Role.P, YOU_PROMPT) + " /run offboard user=lee@acme.com")
            out += stopLines(dev.sophi.core.runbook.RunbookStopped("offboard needs slack, which isn't connected here. Nothing ran.", missingServer = "slack"), repl = true)
            val plan = dev.sophi.core.dryrun.ChangePlan("plan_s", 1L, "offboard sam@acme.com", "s1", runbook = "offboard@3",
                reads = listOf(rbRead("okta__find_user", "00u7c…"), rbRead("github__list_org_members", "3 members"), rbRead("slack__lookup_by_email", "U07…")),
                steps = listOf(rbStep(1, "okta__deactivate_user", """{"id":"00u7c…"}"""), rbStep(3, "slack__deactivate_user", """{"user":"U07…"}""")),
                notes = listOf("skipped 2 github remove_org_member: no match for email = sam@acme.com in r2 (optional step)"))
            out += ""
            out += runbookRun("/run offboard user=sam@acme.com", plan)
            assertGolden("runbook-stops", out.joinToString("\n"))
        }
    }

    test("runbook-save") {
        withDslPalette {
            val plan = dev.sophi.core.dryrun.ChangePlan("plan_7f3c", 1L, "offboard Quinn Tempest", "s1", status = dev.sophi.core.dryrun.PlanStatus.DONE,
                reads = listOf(rbRead("idp__list_users", "u-103…")), steps = listOf(rbStep(1, "idp__disable_user", """{"user_id":"u-103"}""")))
            val out = runbookRun("offboard Quinn Tempest", plan).toMutableList()
            out += paint(Role.F, saveHint(plan.id))
            out += paint(Role.P, YOU_PROMPT) + " /runbooks save plan_7f3c offboard name=Quinn Tempest"
            val rb = dev.sophi.core.runbook.Runbook("offboard", 1, "Offboard a person", steps = emptyList())
            out += saveReport(dev.sophi.core.runbook.SaveResult.Saved(rb,
                listOf(dev.sophi.core.runbook.Binding(1, "user_id", "r1 [name=name].id")), emptyList()), repl = true)
            assertGolden("runbook-save", out.joinToString("\n"))
        }
    }

    test("settings") {
        withDslPalette {
            val home = java.nio.file.Files.createTempDirectory("g")
            val store = CliSettingsStore(home.resolve(".sophi/settings.json")) {}
            val ctl = SettingsController(store, emptyList(), mapOf("context-window-tokens" to "32768", "goal-escalation-model" to "qwen3-30b-a3b"), emptyMap(), null, null)
            val menu = SettingsMenu(ctl, home = home.toString())
            val idx = ctl.settings.indexOfFirst { it.key == "context-window-tokens" }
            kotlinx.coroutines.runBlocking { repeat(idx) { menu.onKey(TurnKey.Down) } }
            assertGolden("settings", menu.render())
        }
    }

    test("changed-files") {
        withDslPalette {
            val stats = listOf(
                dev.sophi.core.undo.FileStat("api/src/main/kotlin/acme/auth/LoginRateLimiter.kt", 40, 0, dev.sophi.core.undo.FileKind.NEW),
                dev.sophi.core.undo.FileStat("api/src/main/kotlin/acme/auth/LoginController.kt", 3, 1, null),
                dev.sophi.core.undo.FileStat("api/src/test/kotlin/acme/auth/LoginRateLimiterTest.kt", 52, 0, dev.sophi.core.undo.FileKind.NEW),
            )
            assertGolden("changed-files", changedFiles(stats, undoHint(listOf("e1"), 3), 112))
        }
    }
    test("schedule-check") {
        withDslPalette {
            val home = java.nio.file.Files.createTempDirectory("golden")
            val store = dev.sophi.schedule.store.TaskStore(home.resolve("tasks.json"))
            val log = dev.sophi.schedule.store.RunLog(home.resolve("runs.jsonl"))
            fun check(id: String, name: String, url: String) = store.add(dev.sophi.schedule.model.ScheduledTask(id = id, name = name,
                trigger = dev.sophi.schedule.model.Trigger.Interval(60), prompt = "check", alertVia = listOf("discord"),
                mode = dev.sophi.schedule.model.TaskMode.Check(dev.sophi.schedule.model.Probe.Http(url), confirmRuns = 2)))
            val api = check("acme-api-health", "acme-api health", "http://localhost:8080/health")
            check("acme-web-health", "acme-web health", "http://localhost:3000/health")
            check("acme-db-health", "acme-db health", "http://localhost:8081/health")
            val at = Instant.parse("2026-12-17T10:55:00Z").toEpochMilli()
            fun reading(state: dev.sophi.schedule.model.CheckState, detail: String, event: dev.sophi.schedule.model.AlertEvent? = null) =
                dev.sophi.schedule.model.CheckReading(state, null, detail, event)
            val bad = reading(dev.sophi.schedule.model.CheckState.BAD, "HTTP 503 in 1184ms (expected 2xx)")
            val ok = reading(dev.sophi.schedule.model.CheckState.OK, "HTTP 200 in 42ms")
            fun rec(id: String, t: Long, r: dev.sophi.schedule.model.CheckReading, summary: String = "") =
                dev.sophi.schedule.model.RunRecord(id, t, t + 1200, dev.sophi.schedule.model.RunOutcome.Succeeded, summary, check = r)
            log.append(rec("acme-web-health", at, ok))
            log.append(rec("acme-db-health", at, bad))
            log.append(rec(api.id, at, bad, "Check steady: bad 1/2 · HTTP 503 in 1184ms (expected 2xx)"))
            val firing = rec(api.id, at + 60_000, bad.copy(event = dev.sophi.schedule.model.AlertEvent.FIRING,
                explanation = "The upstream database refuses connections. Check that postgres is running on :5432."),
                "Alert firing: acme-api health · HTTP 503 in 1184ms (expected 2xx)\n" +
                    "The upstream database refuses connections. Check that postgres is running on :5432.")
            val out = mutableListOf<String>()
            fun you(cmd: String) { out += paint(Role.F, YOU_PROMPT) + " " + cmd }
            you("/schedule test acme-api-health")
            out += scheduleTestLine(bad.copy(event = dev.sophi.schedule.model.AlertEvent.FIRING))
            you("/schedule run acme-api-health")
            log.append(firing)
            out += scheduleRunLines(api, firing)
            you("/schedule list")
            ScheduleList(home, java.time.ZoneId.of("UTC")) { out += it }.run()
            assertGolden("schedule-check", out.joinToString("\n"))
        }
    }

    test("check-create") {
        withDslPalette {
            val dir = java.nio.file.Files.createTempDirectory("golden")
            val tool = dev.sophi.schedule.tools.ScheduleTaskTool(dev.sophi.schedule.store.TaskStore(dir.resolve("tasks.json")),
                dev.sophi.schedule.store.RunLog(dir.resolve("runs.jsonl")))
            val args = """{"action":"create","name":"acme-api health","mode":"check","check_type":"http","target":"http://localhost:8080/health",""" +
                """"trigger_type":"interval","every_seconds":60,"confirm_runs":2,"alert_via":["discord"]}"""
            assertGolden("check-create", promptOutput(listOf(dev.sophi.core.tools.ConfirmationRequest("c1", tool.name, args, tool.riskLevel(args),
                tool.confirmationPreview(args), dev.sophi.core.permissions.PermissionRules.alwaysAllowRules(tool.name, tool.permissionSubjects(args))))))
        }
    }
})
