package dev.sophi.schedule.engine

import com.sun.net.httpserver.HttpServer
import dev.sophi.ai.api.LLMProvider
import dev.sophi.core.permissions.Effect
import dev.sophi.core.permissions.PermissionRule
import dev.sophi.core.permissions.PermissionRules
import dev.sophi.core.permissions.PermissionSubject
import dev.sophi.core.session.FileSessionManager
import dev.sophi.core.tools.EffectKind
import dev.sophi.core.tools.RiskLevel
import dev.sophi.core.tools.Tool
import dev.sophi.core.tools.ToolRegistry
import dev.sophi.schedule.model.AlertEvent
import dev.sophi.schedule.model.CheckReading
import dev.sophi.schedule.model.CheckState
import dev.sophi.schedule.model.Probe
import dev.sophi.schedule.model.RunOutcome
import dev.sophi.schedule.model.RunRecord
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Threshold
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.notify.Notifier
import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.time.ZoneId
import kotlin.io.path.createTempDirectory

class CheckRunTest : FunSpec({
    val over90 = Threshold(">", 90.0)
    fun reading(raw: String, t: Threshold?) = (commandReading(raw, t) as CommandResult.Read).reading
    /** What bash returns for a command that printed [out] and exited [code]: the exit marker the engine appends. */
    fun marked(out: String, code: Int = 0) = "$out\n__sophi_check_exit=$code\n"

    /** Stands in for bash: answers a queue of outputs and records its arguments. */
    class FakeBash : Tool {
        val outputs = ArrayDeque<String>()
        val seen = mutableListOf<String>()
        override val name = "bash"
        override val description = "bash"
        override val parametersJson = "{}"
        override fun riskLevel(argumentsJson: String) = RiskLevel.DESTRUCTIVE
        override fun effects(argumentsJson: String) = setOf(EffectKind.PROCESS)
        override fun permissionSubjects(argumentsJson: String) = listOf(PermissionSubject("cmd"))
        override suspend fun execute(argumentsJson: String): String { seen += argumentsJson; return outputs.removeFirstOrNull() ?: "0" }
    }

    class Rig(val engine: ScheduleEngine, val store: TaskStore, val runLog: RunLog, val bash: FakeBash,
              val notified: MutableList<RunRecord>, val provider: LLMProvider)

    val audited = mutableListOf<dev.sophi.core.audit.AuditEntry>()

    fun rig(withBash: Boolean = true, rules: PermissionRules? = null, realBash: Boolean = false): Rig {
        audited.clear()
        val home = tempdir().toPath()
        val store = TaskStore(home.resolve("tasks.json"))
        val runLog = RunLog(home.resolve("runs.jsonl"))
        val bash = FakeBash()
        val notified = mutableListOf<RunRecord>()
        val provider = mockk<LLMProvider>()
        val engine = ScheduleEngine(store, runLog, provider, ToolRegistry().apply { if (realBash) register(dev.sophi.core.tools.BashTool()) else if (withBash) register(bash) },
            FileSessionManager(createTempDirectory("check-test")), Notifier { _, r -> notified += r },
            model = "m", contextWindowTokens = 100_000, permissions = rules, audit = { audited += it })
        return Rig(engine, store, runLog, bash, notified, provider)
    }

    fun check(r: Rig, probe: Probe = Probe.Command("cat x"), confirmRuns: Int = 1, cwd: String? = null, grants: Set<String> = setOf("bash"), alertWhen: Threshold? = over90) =
        r.store.add(ScheduledTask(name = "disk", trigger = Trigger.Manual, prompt = "check", toolGrants = grants, cwd = cwd,
            mode = TaskMode.Check(probe, alertWhen, confirmRuns = confirmRuns, explain = false)))

    fun command(r: Rig) = kotlinx.serialization.json.Json.parseToJsonElement(r.bash.seen.single()).jsonObject["command"]!!.jsonPrimitive.content

    fun run(r: Rig, id: String, vararg outputs: String): List<RunRecord> =
        outputs.map { r.bash.outputs += if ("__sophi_check_exit=" in it || it.startsWith("Error:")) it else marked(it); runBlocking { r.engine.runNow(id) }!! }

    test("exit 1 is BAD even when the number is under the threshold") {
        reading(marked("72", 1), over90).let { it.state shouldBe CheckState.BAD; it.detail shouldBe "exit 1" }
    }
    test("a timeout is BAD") {
        reading("Error: command timed out after 60s\n", over90).let { it.state shouldBe CheckState.BAD; it.detail shouldBe "timeout" }
    }
    test("exit 0 with no threshold is OK") {
        reading(marked("200"), null).state shouldBe CheckState.OK
    }
    test("exit 0 with no number and a threshold is BAD") {
        reading(marked("all fine"), over90).let { it.state shouldBe CheckState.BAD; it.detail shouldBe "no number in output" }
    }
    test("the first number is read, with sign, decimals and a trailing %") {
        reading(marked("72%"), over90).value shouldBe 72.0
        reading(marked("temp -3.5 C"), over90).value shouldBe -3.5
        reading(marked("95"), over90).state shouldBe CheckState.BAD
    }

    test("OK then BAD fires once, BAD again is quiet, OK resolves") {
        val r = rig()
        val runs = run(r, check(r).id, "72", "95", "95", "72")
        runs.map { it.summary.substringBefore(" ·") } shouldBe listOf("Check steady: ok", "Alert firing: disk", "Check steady: bad 2/1", "Alert resolved: disk")
        runs.map { it.check!!.event } shouldBe listOf(null, AlertEvent.FIRING, null, AlertEvent.RESOLVED)
        r.notified.size shouldBe 2
        runs.last().summary shouldContain "bad for"
    }

    test("only a firing record keeps its evidence; steady and resolved ones drop it") {
        val r = rig()
        run(r, check(r).id, "72", "95", "95", "72").map { it.check!!.evidence } shouldBe listOf(null, "95", null, null)
        r.runLog.readAll().map { it.check!!.evidence } shouldBe listOf(null, "95", null, null)
    }

    test("output cut at bash's cap is a BAD reading, not a failed run") {
        commandReading("72\n".repeat(3) + "... output truncated\n", over90).let {
            (it as CommandResult.Read).reading.state shouldBe CheckState.BAD
            it.reading.detail shouldBe "output too large"
        }
    }

    test("confirmRuns 2 fires on the second bad run, not the first") {
        val r = rig()
        val runs = run(r, check(r, confirmRuns = 2).id, "95", "95")
        runs[0].summary shouldStartWith "Check steady: bad 1/2"
        runs[1].summary shouldStartWith "Alert firing: disk"
    }

    test("a skipped run between two bad ones doesn't break the count") {
        val r = rig()
        val id = check(r, confirmRuns = 2).id
        run(r, id, "95")
        r.runLog.append(RunRecord(id, 1, 2, RunOutcome.Skipped("paused"), ""))
        run(r, id, "95").single().summary shouldStartWith "Alert firing"
    }

    test("five bad runs send one firing alert and the recovery one resolved") {
        val r = rig()
        run(r, check(r).id, "95", "95", "95", "95", "95", "10")
        r.notified.map { it.summary.substringBefore(":") } shouldBe listOf("Alert firing", "Alert resolved")
    }

    test("a firing check is Succeeded and never pauses the task") {
        val r = rig()
        val id = check(r).id
        run(r, id, "95", "95", "95", "95").map { it.outcome } shouldBe List(4) { RunOutcome.Succeeded }
        r.store.get(id)!!.let { it.enabled shouldBe true; it.pausedReason.shouldBeNull() }
    }

    test("a steady run is logged but never notified") {
        val r = rig()
        val id = check(r).id
        val rec = run(r, id, "72").single()
        rec.isQuiet() shouldBe true
        r.notified.size shouldBe 0
        r.runLog.forTask(id).size shouldBe 1
    }

    test("a missing bash tool or a cwd that isn't a directory is Failed") {
        val none = rig(withBash = false)
        runBlocking { none.engine.runNow(check(none).id) }!!.outcome shouldBe RunOutcome.Failed("bash is not available to the scheduler")
        val r = rig()
        (runBlocking { r.engine.runNow(check(r, cwd = "/no/such/dir").id) }!!.outcome as RunOutcome.Failed).error shouldBe "cwd /no/such/dir is not a directory"
    }

    test("a bash call denied by a rule is Skipped, notified once in a row") {
        val r = rig(rules = PermissionRules(listOf(PermissionRule(effect = Effect.DENY, kind = EffectKind.PROCESS, unattended = true)),
            emptyList(), null, null, emptySet()))
        val id = check(r).id
        val runs = (1..2).map { runBlocking { r.engine.runNow(id) }!! }
        runs.forEach { (it.outcome as RunOutcome.Skipped).reason shouldStartWith "bash: " }
        r.notified.size shouldBe 1
        r.bash.seen.size shouldBe 0
    }

    test("the command runs cd'd into the task's cwd") {
        val r = rig()
        val dir = tempdir().absolutePath
        run(r, check(r, cwd = dir).id, "1")
        command(r) shouldContain "cd -- '$dir' && (\ncat x\n)"
    }

    test("a cwd with a single quote is quoted safely") {
        val dir = tempdir().resolve("bob's api").also { it.mkdirs() }.absolutePath
        val r = rig()
        run(r, check(r, cwd = dir).id, "1")
        command(r) shouldContain "cd -- '${dir.replace("'", "'\\''")}' && ("
        shellQuote("a'b") shouldBe "'a'\\''b'"
    }

    test("an HTTP check probes through check_probe and audits it") {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> ex.sendResponseHeaders(500, -1); ex.close() }; start()
        }
        try {
            val r = rig()
            val id = check(r, Probe.Http("http://127.0.0.1:${server.address.port}/"), grants = setOf("check_probe")).id
            val rec = runBlocking { r.engine.runNow(id) }!!
            rec.outcome shouldBe RunOutcome.Succeeded
            rec.check!!.state shouldBe CheckState.BAD
            rec.summary shouldStartWith "Alert firing: disk"
            audited.single().tool shouldBe "check_probe"
            io.mockk.coVerify(exactly = 0) { r.provider.complete(any()) }
        } finally { server.stop(0) }
    }

    test("testCheck probes and reports the would-be event without writing or sending") {
        val r = rig()
        val id = check(r).id
        r.bash.outputs += marked("95")
        runBlocking { r.engine.testCheck(id) }!!.first!!.event shouldBe AlertEvent.FIRING
        r.runLog.forTask(id).size shouldBe 0
        r.notified.size shouldBe 0
    }

    test("checkStatus labels ok, bad n of m and firing since") {
        val utc = ZoneId.of("UTC")
        val t = ScheduledTask(id = "c", name = "disk", trigger = Trigger.Manual, prompt = "p",
            mode = TaskMode.Check(Probe.Command("x"), over90, confirmRuns = 2, explain = false))
        fun rec(at: String, state: CheckState, event: AlertEvent? = null) = RunRecord("c",
            java.time.Instant.parse("2026-12-19T${at}:00Z").toEpochMilli(), 0, RunOutcome.Succeeded, "",
            check = CheckReading(state, null, "d", event))
        checkStatus(t, emptyList()).shouldBeNull()
        checkStatus(t, listOf(rec("10:00", CheckState.OK)))!!.label(utc) shouldBe "ok"
        checkStatus(t, listOf(rec("10:00", CheckState.OK), rec("10:05", CheckState.BAD)))!!.label(utc) shouldBe "bad 1/2"
        checkStatus(t, listOf(rec("10:00", CheckState.OK), rec("10:05", CheckState.BAD), rec("10:55", CheckState.BAD, AlertEvent.FIRING)))!!
            .label(utc) shouldBe "firing since 10:05"
    }

    test("a failing command whose output starts with Error: is BAD exit N; exit 0 printing Error: is judged on its output; a tool error is Failed") {
        reading(marked("Error: x", 2), over90).let { it.state shouldBe CheckState.BAD; it.detail shouldBe "exit 2" }
        reading(marked("Error: x"), null).state shouldBe CheckState.OK
        val r = rig()
        run(r, check(r, alertWhen = null).id, marked("Error: x")).single().let { it.outcome shouldBe RunOutcome.Succeeded; it.check!!.state shouldBe CheckState.OK }
        run(r, check(r, alertWhen = null).id, marked("Error: x", 2)).single().check!!.detail shouldBe "exit 2"
        r.bash.outputs += "Error: Tool 'bash' not found"
        (runBlocking { r.engine.runNow(check(r).id) }!!.outcome as RunOutcome.Failed).error shouldBe "Tool 'bash' not found"
    }

    test("the whole command runs as one unit in cwd, and its exit is the unit's") {
        val dir = tempdir().canonicalPath
        val r = rig(realBash = true)
        fun probe(cmd: String, cwd: String? = dir) = runBlocking { r.engine.testCheck(check(r, Probe.Command(cmd), cwd = cwd).id) }!!.first!!
        probe("pwd; pwd").evidence shouldBe "$dir\n$dir"
        probe("false; echo 1").state shouldBe CheckState.OK
        probe("true; false").let { it.state shouldBe CheckState.BAD; it.detail shouldBe "exit 1" }
        // A cwd that exists but can't be entered: the cd fails, and the commands after the `;` must not run elsewhere and read OK.
        val locked = tempdir().resolve("locked").also { it.mkdirs(); it.setExecutable(false) }
        // sh's failed cd exits 1 under bash (macOS) and 2 under dash (Ubuntu); either way nothing ran and the check is BAD
        try { probe("echo 1; echo 2", locked.absolutePath).let { it.state shouldBe CheckState.BAD; it.detail shouldBeIn listOf("exit 1", "exit 2") } }
        finally { locked.setExecutable(true) }
    }

    test("a cwd named -x, and a relative cwd, are the same absolute path for the check and the cd") {
        // A relative cwd that starts with "-": plain `cd -x` would be an option error.
        val dir = java.nio.file.Path.of("").toAbsolutePath().resolve("-cwdtest").toFile().also { it.mkdirs() }
        try {
            val r = rig(realBash = true)
            runBlocking { r.engine.testCheck(check(r, Probe.Command("pwd"), cwd = "-cwdtest").id) }!!.first!!.evidence shouldBe dir.canonicalPath
        } finally { dir.delete() }
    }

    test("bad for and firing since start at the same first bad run, with confirmRuns 2") {
        val t = ScheduledTask(id = "c", name = "disk", trigger = Trigger.Manual, prompt = "p",
            mode = TaskMode.Check(Probe.Command("x"), over90, confirmRuns = 2, explain = false))
        val min = 60_000L
        fun rec(at: Long, state: CheckState, event: AlertEvent? = null) =
            RunRecord("c", at * min, 0, RunOutcome.Succeeded, "", check = CheckReading(state, null, "d", event))
        val past = listOf(rec(0, CheckState.OK), rec(10, CheckState.BAD), rec(20, CheckState.BAD, AlertEvent.FIRING))
        checkStatus(t, past)!!.sinceMs shouldBe 10 * min
        checkSummary("disk", CheckReading(CheckState.OK, null, "d"), AlertEvent.RESOLVED, past, 2, 40 * min) shouldContain "bad for 30 min"
    }

    test("a failed run between two bad ones doesn't break the streak") {
        val r = rig()
        val id = check(r, confirmRuns = 2).id
        run(r, id, "95")
        r.runLog.append(RunRecord(id, 1, 2, RunOutcome.Failed("boom"), ""))
        run(r, id, "95").single().summary shouldStartWith "Alert firing"
    }

    test("a Recurring task skipped twice notifies once") {
        val r = rig()
        val id = r.store.add(ScheduledTask(name = "t", trigger = Trigger.Manual, mode = TaskMode.Recurring, prompt = "p", pausedReason = "x")).id
        repeat(2) { runBlocking { r.engine.runNow(id) } }
        r.notified.size shouldBe 1
        r.runLog.forTask(id).size shouldBe 2
    }

    test("a command check is audited as bash") {
        val r = rig()
        run(r, check(r).id, "1")
        audited.single().tool shouldBe "bash"
    }

    test("bash that never ran is Failed, not a silent OK: no exit marker means the shell did not run") {
        val r = rig()
        r.bash.outputs += "Error: Cannot run program \"bash\""
        (runBlocking { r.engine.runNow(check(r, alertWhen = null).id) }!!.outcome as RunOutcome.Failed).error shouldBe "Cannot run program \"bash\""
        r.notified.size shouldBe 1
    }

    test("the exit code comes from the marker, and output that mimics bash's own exit line doesn't count") {
        val r = rig(realBash = true)
        fun probe(cmd: String, cwd: String? = null) = runBlocking { r.engine.testCheck(check(r, Probe.Command(cmd), cwd = cwd, alertWhen = null).id) }!!.first!!
        probe("exit 3").let { it.state shouldBe CheckState.BAD; it.detail shouldBe "exit 3" }
        probe("exit 3", tempdir().absolutePath).detail shouldBe "exit 3"
        probe("printf '\\nCommand exited with code 9\\n'").state shouldBe CheckState.OK
        probe("echo 7").let { it.evidence shouldBe "7" ; it.value shouldBe 7.0 }
    }

    test("an unterminated heredoc is a Failed run, never a silent OK") {
        val r = rig(realBash = true)
        val dir = tempdir().absolutePath
        listOf(null, dir).forEach { cwd ->
            val rec = runBlocking { r.engine.runNow(check(r, Probe.Command("cat <<EOF\nhi"), cwd = cwd, alertWhen = null).id) }!!
            rec.outcome::class shouldBe RunOutcome.Failed::class
        }
    }

    test("checkStatus doesn't throw on a hand-edited log: firing event with an OK reading after it") {
        val t = ScheduledTask(id = "c", name = "disk", trigger = Trigger.Manual, prompt = "p",
            mode = TaskMode.Check(Probe.Command("x"), over90, explain = false))
        val past = listOf(
            RunRecord("c", 5_000, 0, RunOutcome.Succeeded, "", check = CheckReading(CheckState.BAD, null, "d", AlertEvent.FIRING)),
            RunRecord("c", 9_000, 0, RunOutcome.Succeeded, "", check = CheckReading(CheckState.OK, null, "d")))
        checkStatus(t, past)!!.let { it.firing shouldBe true; it.sinceMs shouldBe 5_000L }
    }
    test("testCheck says why a probe gave no reading") {
        val r = rig()
        val (reading, stopped) = runBlocking { r.engine.testCheck(check(r, cwd = "/no/such/dir").id) }!!
        reading shouldBe null
        (stopped as RunOutcome.Failed).error shouldBe "cwd /no/such/dir is not a directory"
        r.runLog.readAll().size shouldBe 0
    }
})
