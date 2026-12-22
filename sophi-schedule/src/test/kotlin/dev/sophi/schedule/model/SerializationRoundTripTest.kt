package dev.sophi.schedule.model

import dev.sophi.core.agent.plan.StopCondition
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

class SerializationRoundTripTest : FunSpec({
    val json = Json { encodeDefaults = true }

    test("ScheduledTask with Interval trigger and Recurring mode round-trips") {
        val task = ScheduledTask(
            id = "task_1",
            name = "monitor",
            trigger = Trigger.Interval(everySeconds = 3600),
            mode = TaskMode.Recurring,
            prompt = "check my feed",
            toolGrants = setOf("fetch_url"),
            createdAtMs = 1000L
        )
        val encoded = json.encodeToString(task)
        json.decodeFromString<ScheduledTask>(encoded) shouldBe task
    }

    test("ScheduledTask with Once trigger and Goal/ShellCheck mode round-trips") {
        val task = ScheduledTask(
            id = "task_2",
            name = "retry-until-green",
            trigger = Trigger.Once(atMs = 5000L),
            mode = TaskMode.Goal(StopCondition.ShellCheck("./run-tests.sh", expectExitZero = true), maxIterations = 3),
            prompt = "fix the failing test",
            createdAtMs = 1000L
        )
        val encoded = json.encodeToString(task)
        json.decodeFromString<ScheduledTask>(encoded) shouldBe task
    }

    test("ScheduledTask with Manual trigger and Goal/LlmJudged mode round-trips") {
        val task = ScheduledTask(
            id = "task_3",
            name = "goal-task",
            trigger = Trigger.Manual,
            mode = TaskMode.Goal(StopCondition.LlmJudged, maxIterations = 5),
            prompt = "keep trying",
            createdAtMs = 1000L
        )
        val encoded = json.encodeToString(task)
        json.decodeFromString<ScheduledTask>(encoded) shouldBe task
    }

    test("RunRecord with Failed outcome round-trips") {
        val record = RunRecord(
            taskId = "task_1", startedAtMs = 1L, finishedAtMs = 2L,
            outcome = RunOutcome.Failed("boom"), summary = ""
        )
        val encoded = json.encodeToString(record)
        json.decodeFromString<RunRecord>(encoded) shouldBe record
    }

    test("RunRecord with Succeeded outcome round-trips") {
        val record = RunRecord(
            taskId = "task_1", startedAtMs = 1L, finishedAtMs = 2L,
            outcome = RunOutcome.Succeeded, summary = "done"
        )
        val encoded = json.encodeToString(record)
        json.decodeFromString<RunRecord>(encoded) shouldBe record
    }

    test("RunRecord with a planId round-trips") {
        val record = RunRecord(
            taskId = "task_1", startedAtMs = 1L, finishedAtMs = 2L,
            outcome = RunOutcome.GoalMet, summary = "done",
            replans = 0, decompositions = 0, sessionId = "s1", planId = "plan_1"
        )
        val encoded = json.encodeToString(record)
        json.decodeFromString<RunRecord>(encoded) shouldBe record
    }

    test("RunRecord defaults planId to null") {
        val record = RunRecord(taskId = "task_1", startedAtMs = 1L, finishedAtMs = 2L, outcome = RunOutcome.GoalMet, summary = "done")
        record.planId shouldBe null
    }

    test("ScheduledTask default id is unique per instance") {
        val a = ScheduledTask(name = "a", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p")
        val b = ScheduledTask(name = "b", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p")
        (a.id != b.id) shouldBe true
    }

    test("ScheduledTask JSON with the old destructiveToolAllowlist key deserializes with toolGrants defaulted to empty") {
        // Exact shape verified empirically pre-rename by encoding a real ScheduledTask
        // (default kotlinx.serialization polymorphic discriminator: key "type", value
        // = fully-qualified subclass name — no @SerialName overrides exist on Trigger/TaskMode).
        // Uses a locally-configured ignoreUnknownKeys=true Json, matching TaskStore's own
        // Json config (TaskStore.kt) — production reads are always tolerant of unknown keys;
        // this file's shared `json` above intentionally isn't, to catch accidental field drift
        // in the round-trip tests.
        val tolerantJson = Json { ignoreUnknownKeys = true }
        val oldFormatJson = """
            {"id":"task_old","name":"legacy","trigger":{"type":"dev.sophi.schedule.model.Trigger.Manual"},
             "mode":{"type":"dev.sophi.schedule.model.TaskMode.Recurring"},"prompt":"p",
             "destructiveToolAllowlist":["fetch_url"],"subagentType":null,"enabled":true,
             "lastRunAtMs":null,"nextRunAtMs":null,"iterationCount":0,"createdAtMs":1000}
        """.trimIndent()
        val decoded = tolerantJson.decodeFromString<ScheduledTask>(oldFormatJson)
        decoded.toolGrants shouldBe emptySet()
        decoded.pausedReason shouldBe null
        decoded.mcpServers shouldBe null
    }

    test("a tasks.json without saveReport loads with false, and true round-trips") {
        val tolerantJson = Json { ignoreUnknownKeys = true }
        val old = """
            {"id":"task_old","name":"legacy","trigger":{"type":"dev.sophi.schedule.model.Trigger.Manual"},
             "mode":{"type":"dev.sophi.schedule.model.TaskMode.Recurring"},"prompt":"p","createdAtMs":1000}
        """.trimIndent()
        tolerantJson.decodeFromString<ScheduledTask>(old).saveReport shouldBe false
        val kept = ScheduledTask(id = "task_k", name = "k", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p", saveReport = true, createdAtMs = 1000L)
        json.decodeFromString<ScheduledTask>(json.encodeToString(kept)) shouldBe kept
    }

    test("a check task round-trips with each probe") {
        listOf(
            Probe.Http("https://x.test/health", 500, "ok"),
            Probe.Command("df -h"),
            Probe.LogScan("/var/log/a.log", "ERROR", 50),
        ).forEach { probe ->
            val task = ScheduledTask(
                id = "t", name = "c", trigger = Trigger.Interval(60), prompt = "p", createdAtMs = 1L,
                mode = TaskMode.Check(probe, Threshold(">", 1.0), 2, false, "restart it"),
                cwd = "/tmp", alertVia = listOf("hub", "discord"), maxTokensPerWindow = 5L, maxUsdPerWindow = 0.5,
            )
            val encoded = json.encodeToString(task)
            json.decodeFromString<ScheduledTask>(encoded) shouldBe task
        }
        json.encodeToString(TaskMode.Check(Probe.Http("u")) as TaskMode) shouldContain "\"type\":\"http\""
    }

    test("an old tasks.json and runs.jsonl line without the new fields still read") {
        val old = Json { ignoreUnknownKeys = true }
        val task = old.decodeFromString<ScheduledTask>("""
            {"id": "task_1", "name": "Disk usage alarm", "trigger": {"type": "dev.sophi.schedule.model.Trigger.Interval", "everySeconds": 900},
             "mode": {"type": "dev.sophi.schedule.model.TaskMode.Recurring"}, "enabled": true,
             "prompt": "Read /x/metrics/disk-usage.txt; notify the user only if the percentage is above 90."}
        """)
        task.alertVia shouldBe listOf("hub")
        task.cwd shouldBe null
        task.maxTokensPerWindow shouldBe null
        val rec = old.decodeFromString<RunRecord>(
            """{"taskId":"t","startedAtMs":1,"finishedAtMs":2,"outcome":{"type":"dev.sophi.schedule.model.RunOutcome.Succeeded"},"summary":"s"}""")
        rec.check shouldBe null
        rec.tokens shouldBe null
        rec.costUsd shouldBe null
    }
})
