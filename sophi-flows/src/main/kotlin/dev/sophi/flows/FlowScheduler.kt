package dev.sophi.flows

import dev.sophi.artifacts.ArtifactStore
import dev.sophi.artifacts.Kind
import dev.sophi.artifacts.kinds.Flow
import dev.sophi.artifacts.kinds.Kinds
import dev.sophi.schedule.engine.ScheduleEngine
import dev.sophi.schedule.model.ScheduledTask
import dev.sophi.schedule.model.TaskMode
import dev.sophi.schedule.model.Trigger
import dev.sophi.schedule.store.TaskStore
import kotlinx.coroutines.CancellationException

/** How often a watch start fetches its page. */
const val WATCH_EVERY_SECONDS = 3600L

/** Reads flow artifacts by id and version, for [Engine]. */
fun flowsFrom(store: ArtifactStore): (String, Int) -> Flow = { id, v ->
    val meta = store.get(id) ?: throw IllegalArgumentException("No flow $id")
    require(meta.kind == Kind.FLOW) { "$id is a ${meta.kind.wire}, not a flow" }
    Kinds.flow(store.version(id, v)?.source ?: throw IllegalArgumentException("$id has no version $v"))
}

/** One line for a run: `Flow <name>: run <id> done`, `... waiting for you`, `... failed: <why>`. */
fun describe(run: FlowRun, name: String): String {
    val what = when (run.status) {
        RunStatus.FAILED -> "failed: ${run.error}"
        RunStatus.STOPPED -> "stopped"
        else -> run.status.name.lowercase().replace('_', ' ')
    }
    return "Flow $name: run ${run.id} $what"
}

/**
 * Starts flows (by hand or on their trigger) and keeps each approved flow's schedule task in step with its start.
 *
 * Flow timers fire once whichever hosts run: give [schedule] the shared [flowTimerStore], and each round call
 * [tickTimers] with a [FlowTimerLease] and a ScheduleEngine on that same store whose `runFlow` is [fireScheduled].
 * The host holding the lease ticks; the others skip. An app keeps its lease while open; the CLI closes its lease after
 * each round. At startup, [adopt] moves flow tasks out of a host's own schedule from before timers were shared.
 */
class FlowScheduler(private val engine: Engine, private val store: ArtifactStore, private val approvals: Approvals, private val schedule: TaskStore) {

    /** The approved version and its flow; throws with what to do when there's none to run. */
    fun approved(flowId: String): Triple<Int, String, Flow> {
        val (version, hash) = approvals.approvedHash(flowId) ?: throw IllegalStateException("approve this flow first")
        val meta = store.get(flowId) ?: throw IllegalArgumentException("No flow $flowId")
        val source = store.version(flowId, version)?.source
        if (source == null || flowHash(source) != hash || meta.latest != version) {
            throw IllegalStateException("this flow changed after it was approved (now version ${meta.latest}); approve it again")
        }
        return Triple(version, hash, Kinds.flow(source))
    }

    /** Adds, updates or removes the one schedule task that starts [flowId] on its timer or watch. */
    fun sync(flowId: String) {
        val existing = schedule.list().firstOrNull { (it.mode as? TaskMode.Flow)?.flowId == flowId }
        val flow = runCatching { approved(flowId).third }.getOrNull()
        val start = flow?.start
        val (trigger, mode) = when (start?.type) {
            "timer" -> Trigger.Cron(start.cron!!) to TaskMode.Flow(flowId)
            "watch" -> Trigger.Interval(WATCH_EVERY_SECONDS) to TaskMode.Flow(flowId, watchUrl = start.url)
            else -> { existing?.let { schedule.remove(it.id) }; return }
        }
        val grants = if (mode.watchUrl != null) setOf("fetch_url") else emptySet()
        if (existing == null) {
            schedule.add(ScheduledTask(name = "flow: ${flow.name}", trigger = trigger, mode = mode, prompt = "Run flow ${flow.name}", toolGrants = grants))
        } else {
            schedule.update(existing.id) { it.copy(name = "flow: ${flow.name}", trigger = trigger, mode = mode, toolGrants = grants) }
        }
    }

    /** Starts a run of the approved version and runs it until it waits or ends. [triggered]: nobody is there to ask. */
    suspend fun fire(flowId: String, triggered: Boolean = true): FlowRun {
        // An edit since approval voids it: drop the old timer or watch task too (approving again re-adds it).
        val (version, hash, _) = try { approved(flowId) } catch (e: IllegalStateException) { sync(flowId); throw e }
        val run = engine.start(flowId, version, hash, triggered)
        return engine.advance(run.id)
    }

    /** For a schedule task: fires [flowId] and gives the run's one line; throws it when the run failed, so the schedule records a failure. */
    suspend fun fireScheduled(flowId: String): String {
        val run = fire(flowId)
        val line = describe(run, flowsFrom(store)(run.flowId, run.version).name)
        check(run.status != RunStatus.FAILED) { line }
        return line
    }

    /**
     * One round of flow timers, only while [lease] is (or can now be) held: [timers]' due timer and watch tasks fire,
     * runs a stopped process left are picked up ([Engine.resumeAll]), and runs whose wait is over carry on ([tick]).
     * [timers] is a ScheduleEngine on this scheduler's store with `runFlow` = [fireScheduled]. Returns false, doing
     * nothing, when another process holds the lease. A failing part doesn't stop the others.
     */
    suspend fun tickTimers(lease: FlowTimerLease, timers: ScheduleEngine): Boolean {
        if (!lease.tryAcquire()) return false
        for (part in listOf<suspend () -> Unit>({ timers.tickOnce() }, { engine.resumeAll() }, ::tick)) {
            try { part() } catch (e: CancellationException) { throw e } catch (e: Exception) { }
        }
        return true
    }

    /** Moves the flow tasks in [legacy] (a host's own schedule) into this scheduler's store, as each flow's approval stands; returns how many. */
    fun adopt(legacy: TaskStore): Int {
        val flows = legacy.list().filter { it.mode is TaskMode.Flow }
        for (t in flows) { legacy.remove(t.id); sync((t.mode as TaskMode.Flow).flowId) }
        return flows.size
    }

    /** Carries on every run waiting for a time that has come. */
    suspend fun tick() {
        engine.dueRuns().forEach { engine.advance(it.id) }
    }
}
