package dev.sophi.core.session

import dev.sophi.core.agent.TurnEvent
import kotlinx.serialization.Serializable
import kotlin.math.abs

/**
 * Says on disk that a turn of a session is running, in which process, and which tool calls it has
 * started. [trackTurn] writes it at turn start and deletes it when the turn ends; one left behind by a
 * process that is gone is an interrupted turn (a crash, a kill, a power cut).
 */
@Serializable
data class TurnMarker(
    /** The user's text: a crash loses the turn from the session log, so the resume repeats it. */
    val request: String,
    val startedAt: Long,
    val updatedAt: Long,
    val pid: Long,
    val processStartedAt: Long,
    /** Calls started and not finished: they may or may not have taken effect. */
    val inFlight: List<Call> = emptyList(),
    /** Calls that finished, latest [MAX_FINISHED]; their results are lost. */
    val finished: List<Call> = emptyList(),
    /** Set for a scheduled run: the task it ran. */
    val taskId: String? = null,
    /** An unattended host already reported this one as not resumed (crash loop). */
    val noticed: Boolean = false,
    /** How many times this turn was resumed and stopped again. At [MAX_RESUMES] it is only listed. */
    val resumes: Int = 0,
) {
    @Serializable
    data class Call(val id: String, val name: String, val args: String)

    /** The process died less than [CRASH_LOOP_MS] after it started: never resume it by itself. */
    // ponytail: updatedAt stands in for the time of death (no heartbeat); a process that lived on after its last update looks younger, which errs toward not resuming.
    val crashLoop: Boolean get() = updatedAt - processStartedAt < CRASH_LOOP_MS

    /** False once it was resumed [MAX_RESUMES] times: something in it keeps stopping SoPhi, so it is only listed. */
    val resumable: Boolean get() = resumes < MAX_RESUMES

    /** The message a resume sends as a new, logged user turn. Tool calls are never re-run for the model. */
    fun continuation(): String = buildString {
        append(RESUME_PREFIX).append(" SoPhi stopped (the app closed or crashed) while working on this request, ")
        append("before it finished. What it did in that turn is not in the conversation above.\n\n")
        append("<interrupted_request>\n").append(request).append("\n</interrupted_request>\n")
        if (finished.isNotEmpty()) {
            append("\nTool calls that finished before it stopped (their results are lost):\n")
            finished.forEach { append("- ").append(it.line()).append('\n') }
        }
        if (inFlight.isNotEmpty()) {
            append("\nIt was in the middle of these tool calls; each may or may not have completed:\n")
            inFlight.forEach { append("- ").append(it.line()).append('\n') }
            append("Do not simply repeat them: first check whether they took effect (read the file, look at the state), ")
            append("then go on.\n")
        }
        append("\nCheck what is already done, then continue the request from where it stopped.")
    }

    private fun Call.line() = "$name(${if (args.length > MAX_ARGS) args.take(MAX_ARGS) + "…" else args})"

    companion object {
        const val CRASH_LOOP_MS = 60_000L
        const val MAX_RESUMES = 3
        /** Starts every [continuation]: a turn whose request starts with it resumes the marker left in its session. */
        const val RESUME_PREFIX = "[Resuming after an interruption]"
        /** What a listing or a refused resume says about a turn that is no longer [resumable]. */
        const val NOT_RESUMABLE_NOTE = "resumed $MAX_RESUMES times and stopped each time, so it is not resumed again"
        const val MAX_FINISHED = 20
        const val MAX_ARGS = 300
    }
}

/** A turn whose process is gone. */
data class InterruptedTurn(val sessionId: String, val marker: TurnMarker)

/** This process, as a [TurnMarker] names it. */
object ThisProcess {
    val pid: Long = ProcessHandle.current().pid()
    val startedAt: Long = ProcessHandle.current().info().startInstant().map { it.toEpochMilli() }
        .orElseGet { java.lang.management.ManagementFactory.getRuntimeMXBean().startTime }
}

/**
 * True when process [pid] is running and is the one that started at [startedAt] (not a later process
 * that reuses the pid). Same on macOS, Linux and Windows: [ProcessHandle] covers all three.
 */
fun processAlive(pid: Long, startedAt: Long): Boolean {
    val handle = ProcessHandle.of(pid).orElse(null) ?: return false
    if (!handle.isAlive) return false
    // No start time on record for it: take it as alive, so a turn still running elsewhere is never resumed.
    val start = handle.info().startInstant().map { it.toEpochMilli() }.orElse(null) ?: return true
    return abs(start - startedAt) < SAME_PROCESS_TOLERANCE_MS
}

// The marker's start may come from the JVM's own clock when the OS gave none, a second or so after the OS's.
private const val SAME_PROCESS_TOLERANCE_MS = 10_000L

/** Turns left running by a process that is gone, oldest first. */
fun SessionManager.interruptedTurns(alive: (pid: Long, startedAt: Long) -> Boolean = ::processAlive): List<InterruptedTurn> =
    turnMarkers().filter { (_, m) -> !alive(m.pid, m.processStartedAt) }
        .map { (id, m) -> InterruptedTurn(id, m) }
        .sortedBy { it.marker.startedAt }

/**
 * Claims [sessionId]'s interrupted turn for this process, so no other process resumes it too: under
 * [SessionManager.withTurnLock] it rereads the marker and, when its process is gone and [accept] takes it,
 * rewrites it with this process as the owner (others now see it running). Returns the marker as it was,
 * or null when there is none, it is running somewhere, or [accept] says no.
 */
fun SessionManager.claimInterrupted(
    sessionId: String,
    alive: (pid: Long, startedAt: Long) -> Boolean = ::processAlive,
    accept: (TurnMarker) -> Boolean = { true },
): TurnMarker? = withTurnLock {
    val m = turnMarker(sessionId) ?: return@withTurnLock null
    if (alive(m.pid, m.processStartedAt) || !accept(m)) return@withTurnLock null
    markTurn(sessionId, m.copy(pid = ThisProcess.pid, processStartedAt = ThisProcess.startedAt))
    m
}

/**
 * Runs [block] as a turn of [sessionId] with a [TurnMarker] on disk: written now, updated by the tool
 * events [block] passes to its `track` function, deleted when [block] ends in any way. A failing write
 * never fails the turn.
 */
suspend fun <T> trackTurn(
    manager: SessionManager,
    sessionId: String,
    request: String,
    taskId: String? = null,
    block: suspend (track: (TurnEvent) -> Unit) -> T,
): T {
    val now = System.currentTimeMillis()
    // A resume carries the turn it resumes: its request (not the continuation, which would nest), the calls
    // that may have run, and the count that stops a turn that keeps crashing.
    val prior = if (request.startsWith(TurnMarker.RESUME_PREFIX)) runCatching { manager.turnMarker(sessionId) }.getOrNull() else null
    var marker = TurnMarker(prior?.request ?: request, now, now, ThisProcess.pid, ThisProcess.startedAt,
        inFlight = prior?.inFlight.orEmpty(), finished = prior?.finished.orEmpty(),
        taskId = taskId ?: prior?.taskId, resumes = prior?.let { it.resumes + 1 } ?: 0)
    val lock = Any()
    fun write() = runCatching { manager.markTurn(sessionId, marker) }
    write()
    val track: (TurnEvent) -> Unit = { event ->
        synchronized(lock) { // parallel calls of one round report from several coroutines
            val next = when (event) {
                is TurnEvent.ToolCallStarted ->
                    marker.copy(inFlight = marker.inFlight + TurnMarker.Call(event.callId, event.name, event.argsJson.take(TurnMarker.MAX_ARGS)))
                is TurnEvent.ToolCallFinished -> {
                    val call = marker.inFlight.firstOrNull { it.id == event.callId && it.name == event.name }
                        ?: TurnMarker.Call(event.callId, event.name, event.argsJson.take(TurnMarker.MAX_ARGS))
                    marker.copy(inFlight = marker.inFlight - call, finished = (marker.finished + call).takeLast(TurnMarker.MAX_FINISHED))
                }
                else -> null
            }
            if (next != null) { marker = next.copy(updatedAt = System.currentTimeMillis()); write() }
        }
    }
    return try {
        block(track)
    } finally {
        runCatching { manager.markTurn(sessionId, null) }
    }
}
