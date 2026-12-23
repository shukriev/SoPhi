package dev.sophi.flows

import dev.sophi.schedule.store.RunLog
import dev.sophi.schedule.store.TaskStore
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * `<root>/tasks.json`: the one timer or watch task of each approved flow, shared by every host on this SoPhi home
 * (the app and the CLI alike). Give it to [FlowScheduler] and to the [dev.sophi.schedule.engine.ScheduleEngine]
 * that [FlowScheduler.tickTimers] ticks.
 */
fun flowTimerStore(root: Path = Approvals.DEFAULT_ROOT): TaskStore = TaskStore(root.resolve("tasks.json"))

/**
 * `<root>/timer-runs.jsonl`: the run log for the ScheduleEngine on [flowTimerStore]. Shared too (only the lease holder
 * writes it), so a watch's last page (kept beside it) survives the app and the CLI handing the timers over.
 */
fun flowTimerLog(root: Path = Approvals.DEFAULT_ROOT): RunLog = RunLog(root.resolve("timer-runs.jsonl"))

/**
 * Who runs flow timers on this SoPhi home: an OS file lock on `<root>/timers.lock`. Only the holder ticks them
 * ([FlowScheduler.tickTimers]), so a timer fires once however many hosts are running. The OS frees the lock when
 * the process ends, crash included, on macOS, Linux and Windows alike.
 *
 * The app takes priority by keeping the lease while it is open (it closes it when it quits); the CLI takes it for
 * one round and closes it after, so an app that opens gets it at its next round.
 */
class FlowTimerLease(root: Path = Approvals.DEFAULT_ROOT) : AutoCloseable {
    private companion object {
        // One JVM holds a file's lock once: a second channel's tryLock throws, and closing it can drop the first lock.
        val heldHere: MutableSet<Path> = ConcurrentHashMap.newKeySet()
    }
    private val file = root.toAbsolutePath().normalize().resolve("timers.lock")
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    /** Whether this lease holds the lock now. */
    val held: Boolean @Synchronized get() = lock?.isValid == true

    /** Takes the lease if nobody holds it; true when this lease holds it (already did, or now does). Never blocks. */
    @Synchronized
    fun tryAcquire(): Boolean {
        if (held) return true
        if (!heldHere.add(file)) return false
        val ch = try {
            Files.createDirectories(file.parent)
            FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } catch (e: IOException) { heldHere.remove(file); return false }
        // Windows throws where macOS and Linux return null: either way someone else has it.
        val l = try { ch.tryLock() } catch (e: IOException) { null } catch (e: OverlappingFileLockException) { null }
        if (l == null) { runCatching { ch.close() }; heldHere.remove(file); return false }
        channel = ch; lock = l
        return true
    }

    /** Gives the lease up; a no-op when not held. The lease can be taken again with [tryAcquire]. */
    @Synchronized
    override fun close() {
        val ch = channel ?: return
        runCatching { lock?.release() }
        runCatching { ch.close() }
        lock = null; channel = null
        heldHere.remove(file)
    }
}
