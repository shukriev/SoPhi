package dev.sophi.flows

import dev.sophi.artifacts.kinds.STEP_VALUE

import dev.sophi.artifacts.kinds.Expr
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Step
import dev.sophi.artifacts.kinds.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** What a run needs from the outside world: SoPhi for agent, tool and judge calls, the host for questions, a clock. */
interface FlowEffects {
    suspend fun agent(run: FlowRun, step: Step): Result<String>
    suspend fun tool(run: FlowRun, step: Step): Result<String>
    /** Records a pending question (a user step, or did-it-finish after a restart); the answer arrives via [Engine.answer]. */
    suspend fun ask(run: FlowRun, step: Step)
    /** The model's yes or no to a link's ask; a failure (a reply it didn't understand) counts as no and is recorded on the gateway. */
    suspend fun judge(run: FlowRun, question: String): Result<Boolean>
    fun now(): Long
}

/** The next [hhmm] (local "HH:mm" in [zone]) strictly after [nowMs]. */
fun nextClockTime(nowMs: Long, hhmm: String, zone: ZoneId = ZoneId.systemDefault()): Long {
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    var at = now.with(LocalTime.parse(hhmm))
    if (!at.isAfter(now)) at = at.plusDays(1)
    return at.toInstant().toEpochMilli()
}

/**
 * Runs flows as a state machine over [RunStore]: tokens move along links; the run is saved before and after every step,
 * so a restart picks up where it was ([resumeAll]). [flows] gives a flow by id and version: a run always reads its own
 * version. One step at a time per run; parallel branches take turns.
 */
class Engine(
    private val store: RunStore,
    private val flows: (flowId: String, version: Int) -> Flow,
    private val effects: FlowEffects,
    private val pid: Long = ProcessHandle.current().pid(),
    private val alive: (Long) -> Boolean = { p -> ProcessHandle.of(p).map { it.isAlive }.orElse(false) },
) {
    companion object {
        const val MAX_STEPS = 200
        const val LOOP_TEXT = "This flow ran $MAX_STEPS steps; stopped in case it's looping"
        private val random = SecureRandom()
    }

    // ponytail: per-run locks within this process, and [mine] keeps other processes off a run whose owner lives. Two
    // processes can still race for a run whose owner has died; a file lock per run would close that.
    private val locks = ConcurrentHashMap<String, Mutex>()
    private suspend fun locked(runId: String, block: suspend () -> FlowRun): FlowRun =
        locks.getOrPut(runId) { Mutex() }.withLock { try { block() } catch (s: Stopped) { s.run } }

    /** Thrown by [save] when [stop] (from any process) got to the run first; [locked] returns the stopped run. */
    private class Stopped(val run: FlowRun) : Exception(null, null, false, false)

    /** Every write of a run in progress: never overwrites a stop. */
    private fun save(run: FlowRun) {
        if (run.status != RunStatus.STOPPED) store.load(run.id)?.takeIf { it.status == RunStatus.STOPPED }?.let { throw Stopped(it) }
        store.save(run)
    }

    /** A run nobody else is running: no owner, ours, or an owner that has gone. */
    private fun mine(r: FlowRun) = r.owner == null || r.owner == pid || !alive(r.owner)

    /** Creates and saves a run at the flow's first step; [advance] runs it. */
    fun start(flowId: String, version: Int, versionHash: String, triggered: Boolean = false): FlowRun {
        val flow = flows(flowId, version)
        val first = flow.first() ?: throw IllegalArgumentException("this flow has no single first step")
        var id: String
        do { id = "run-" + "%08x".format(random.nextInt()) } while (store.load(id) != null)
        return FlowRun(id, flowId, version, versionHash, effects.now(), RunStatus.RUNNING, listOf(first.id), emptyMap(), 0, triggered = triggered)
            .also(store::save)
    }

    /** Runs until the run must wait, ends or fails. */
    suspend fun advance(runId: String): FlowRun = locked(runId) { step(load(runId)) }

    /** Your answer to a waiting user step (or to did-it-finish after a restart), then carries on. */
    suspend fun answer(runId: String, stepId: String, answer: String): FlowRun = locked(runId) {
        val run = load(runId)
        check(!run.status.finished) { "This run is ${run.status.name.lowercase().replace('_', ' ')}" }
        val outcome = run.results[stepId]
        val (_, choices) = run.pendingQuestion(stepId) ?: throw IllegalArgumentException("Step $stepId isn't waiting for an answer")
        val picked = if (choices.isEmpty()) answer.trim() else choices.firstOrNull { it.equals(answer.trim(), ignoreCase = true) }
            ?: throw IllegalArgumentException("Answer one of: ${choices.joinToString()}")
        val flow = flows(run.flowId, run.version)
        val next = if (outcome!!.status == "unsure") when (picked) {
            RESTART_CHOICES[0] -> move(run.copy(results = run.results + (stepId to outcome.copy(status = "done", result = "finished (you said so)"))), flow, stepId)
            RESTART_CHOICES[1] -> run.copy(results = run.results + (stepId to outcome.copy(status = "retry")))
            else -> return@locked run.copy(status = RunStatus.STOPPED, error = "Stopped by you").also(::save)
        } else {
            move(run.copy(results = run.results + (stepId to outcome.copy(status = "done", result = picked, answer = picked))), flow, stepId)
        }
        step(next.copy(status = RunStatus.RUNNING).also(::save))
    }

    /** At startup: applies the restart rules to every unfinished run, then advances it. */
    suspend fun resumeAll() {
        for (r in store.unfinished().filter(::mine)) locked(r.id) {
            val flow = flows(r.flowId, r.version)
            var run = r
            for (id in run.tokens.distinct()) {
                val o = run.results[id]?.takeIf { it.status == "started" } ?: continue
                val s = flow.steps.firstOrNull { it.id == id } ?: continue
                when (s.type) {
                    "agent" -> run = if (o.restarts == 0) run.copy(results = run.results + (id to o.copy(status = "retry", restarts = 1)))
                        else run.copy(status = RunStatus.FAILED, error = "SoPhi was stopped twice while running ${s.label}, so it wasn't tried again")
                    "tool" -> {
                        run = run.copy(results = run.results + (id to o.copy(status = "unsure", result = restartQuestion(s), choices = RESTART_CHOICES)))
                        save(run)
                        effects.ask(run, s)
                    }
                }
                if (run.status.finished) break
            }
            save(run)
            step(run)
        }
    }

    /** Runs waiting for a time that has come. */
    fun dueRuns(): List<FlowRun> = store.unfinished().filter { r ->
        mine(r) && r.status == RunStatus.WAITING_FOR_TIME && r.waitingUntilMs.values.any { it <= effects.now() }
    }

    fun stop(runId: String): FlowRun {
        val run = load(runId)
        if (run.status.finished) return run
        return run.copy(status = RunStatus.STOPPED, error = "Stopped by you").also(store::save)
    }

    private fun load(runId: String) = store.load(runId) ?: throw IllegalArgumentException("No run $runId")

    /** Moves one token off [from] to every link out of it. */
    private fun move(run: FlowRun, flow: Flow, from: String, to: List<String> = flow.links.filter { it.from == from }.map { it.to }): FlowRun {
        val i = run.tokens.indexOf(from)
        val rest = if (i < 0) run.tokens else run.tokens.toMutableList().also { it.removeAt(i) }
        return run.copy(tokens = rest + to)
    }

    private fun incoming(flow: Flow, id: String) = flow.links.count { it.to == id }

    /** True when the token at [id] can run now. */
    private fun ready(run: FlowRun, flow: Flow, s: Step, now: Long): Boolean = when {
        run.results[s.id]?.status in setOf("asked", "unsure") -> false
        s.type == "parallel" && incoming(flow, s.id) >= 2 -> run.tokens.count { it == s.id } >= incoming(flow, s.id)
        s.type == "wait" -> run.waitingUntilMs[s.id]?.let { it <= now } ?: true
        else -> true
    }

    private suspend fun step(start: FlowRun): FlowRun {
        var run = start.copy(owner = pid)
        if (run.status.finished) return run
        val flow = flows(run.flowId, run.version)
        val byId = flow.steps.associateBy { it.id }
        while (true) {
            val now = effects.now()
            val s = run.tokens.distinct().mapNotNull { byId[it] }.firstOrNull { ready(run, flow, it, now) } ?: break
            if (run.stepsTaken >= MAX_STEPS) return run.copy(status = RunStatus.FAILED, error = LOOP_TEXT).also(::save)
            run = run.copy(status = RunStatus.RUNNING)
            run = when (s.type) {
                "agent", "tool" -> work(run, flow, s).also { if (it.status.finished) return it }
                "user" -> {
                    // The question may show earlier results (${'$'}{sum.result}); one pass, so text that came in isn't expanded.
                    val vars = run.vars()
                    val shown = s.question?.let { q -> STEP_VALUE.replace(q) { m -> vars["${m.groupValues[1]}.${m.groupValues[2]}"] ?: m.value } }
                    val asked = run.copy(results = run.results + (s.id to StepOutcome("asked", shown ?: s.label, choices = s.choices)),
                        stepsTaken = run.stepsTaken + 1)
                    save(asked)
                    effects.ask(asked, s.copy(question = shown))
                    asked
                }
                "exclusive" -> {
                    val out = flow.links.filter { it.from == s.id }
                    val vars = run.vars()
                    val notes = mutableListOf<String>()
                    val pick = out.firstOrNull { l ->
                        when {
                            l.default -> false
                            l.condition != null -> Expr.parse(l.condition!!).map { Expr.eval(it, vars) }.getOrDefault(false)
                            l.ask != null -> effects.judge(run, l.ask!!).getOrElse { e -> notes += (e.message ?: "the yes/no question failed"); false }
                            else -> false
                        }
                    }
                    val note = notes.joinToString("\n").ifEmpty { null }
                    val to = (pick ?: out.firstOrNull { it.default }
                        ?: return fail(run.copy(results = run.results + (s.id to StepOutcome("failed", note = note))), "${s.label}: no way out matched and there is no default")).to
                    move(run.copy(results = run.results + (s.id to StepOutcome("done", to, note = note)), stepsTaken = run.stepsTaken + 1), flow, s.id, listOf(to))
                }
                "parallel" -> {
                    val arrived = run.tokens.count { it == s.id }
                    val left = run.tokens.toMutableList().also { t -> repeat(arrived - 1) { t.remove(s.id) } }
                    move(run.copy(tokens = left, results = run.results + (s.id to StepOutcome("done")), stepsTaken = run.stepsTaken + 1), flow, s.id)
                }
                "wait" -> {
                    val until = run.waitingUntilMs[s.id]
                    if (until == null) {
                        val at = s.waitMinutes?.let { now + it * 60_000L } ?: nextClockTime(now, s.until!!)
                        run.copy(waitingUntilMs = run.waitingUntilMs + (s.id to at), results = run.results + (s.id to StepOutcome("started")))
                    } else {
                        move(run.copy(waitingUntilMs = run.waitingUntilMs - s.id, results = run.results + (s.id to StepOutcome("done")),
                            stepsTaken = run.stepsTaken + 1), flow, s.id)
                    }
                }
                else -> move(run.copy(results = run.results + (s.id to StepOutcome("done")), stepsTaken = run.stepsTaken + 1), flow, s.id, emptyList())
            }
            save(run)
        }
        val waiting = run.tokens.mapNotNull { run.results[it]?.status }
        run = when {
            run.tokens.isEmpty() -> run.copy(status = RunStatus.DONE)
            waiting.any { it == "asked" || it == "unsure" } -> run.copy(status = RunStatus.WAITING_FOR_YOU)
            run.tokens.any { it in run.waitingUntilMs } -> run.copy(status = RunStatus.WAITING_FOR_TIME)
            else -> run.copy(status = RunStatus.FAILED,
                error = run.tokens.firstNotNullOfOrNull { byId[it] }?.let { "${it.label} waited for a branch that went another way" } ?: "stuck")
        }
        return run.also(::save)
    }

    private fun fail(run: FlowRun, why: String) = run.copy(status = RunStatus.FAILED, error = why).also(::save)

    /** An agent or tool step with its retries; a failed run is saved before it comes back. */
    private suspend fun work(start: FlowRun, flow: Flow, s: Step): FlowRun {
        var run = start
        val prior = run.results[s.id]
        var attempts = 0
        var error = ""
        while (attempts <= s.retries) {
            if (run.stepsTaken >= MAX_STEPS) return fail(run, LOOP_TEXT)
            attempts++
            run = run.copy(results = run.results + (s.id to StepOutcome("started", attempts = attempts, restarts = prior?.restarts ?: 0)),
                stepsTaken = run.stepsTaken + 1)
            save(run)
            val r = try {
                if (s.type == "agent") effects.agent(run, s) else effects.tool(run, s)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            r.onSuccess { return move(run.copy(results = run.results + (s.id to StepOutcome("done", it, attempts = attempts))), flow, s.id) }
            error = r.exceptionOrNull()?.message ?: "failed"
        }
        run = run.copy(results = run.results + (s.id to StepOutcome("failed", error, attempts = attempts)))
        if (s.onError != null) return move(run, flow, s.id, listOf(s.onError!!))
        return fail(run, "${s.label} failed: $error")
    }
}
