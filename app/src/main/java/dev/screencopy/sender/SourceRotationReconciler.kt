package dev.screencopy.sender

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Event-only metadata reconciliation; all mutable window state belongs to the scheduler. */
internal class SourceRotationReconciler(
    private val current: () -> Boolean,
    private val read: () -> CaptureDisplay,
    private val published: (CaptureDisplay, Int?, Int?) -> Unit,
    private val failed: (Exception) -> Unit,
    private val timedOut: () -> Unit,
    private val clockNanos: () -> Long = System::nanoTime,
    scheduler: Scheduler? = null
) : Closeable {
    private val scheduler = scheduler ?: BackgroundScheduler()

    internal interface Scheduler : Closeable {
        /** Actions must run serially, never inline. */
        fun schedule(delayMillis: Long, action: () -> Unit): Closeable
    }

    private class BackgroundScheduler : Scheduler {
        private val executor = ScheduledThreadPoolExecutor(1) { action ->
            Thread(action, "capture-source-rotation").apply { isDaemon = true }
        }.apply {
            removeOnCancelPolicy = true
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }

        override fun schedule(delayMillis: Long, action: () -> Unit): Closeable {
            val future = executor.schedule(action, delayMillis, TimeUnit.MILLISECONDS)
            return Closeable { future.cancel(false) }
        }

        override fun close() { executor.shutdown() }
    }

    private class State(val version: Any, val pending: CaptureDisplay? = null, val closed: Boolean = false)
    private val state = AtomicReference(State(Any()))
    private var scheduled: Closeable? = null
    private var began: Long? = null
    private var unchangedSince: Long? = null
    private var previous: CaptureDisplay? = null
    private var recovery = false

    fun event(width: Int? = null, height: Int? = null) {
        val version = Any()
        while (true) {
            val before = state.get()
            if (before.closed) return
            // Supersession and invalidation of unclaimed metadata have one linearization point.
            if (state.compareAndSet(before, State(version))) break
        }
        if (!valid(version)) return
        schedule(version, 0) {
            scheduled?.close()
            scheduled = null
            val now = clockNanos()
            if (!valid(version)) return@schedule
            val start = began
            if (start == null || now - start >= TimeUnit.SECONDS.toNanos(10)) {
                if (start != null) timedOut()
                began = now
                recovery = false
            }
            unchangedSince = null
            check(version, width, height, event = true)
        }
    }

    private fun valid(version: Any) = state.get().let { !it.closed && it.version === version } && current()

    private fun schedule(version: Any, delay: Long, action: () -> Unit): Closeable? {
        return try {
            scheduler.schedule(delay) {
                if (valid(version)) {
                    try { action() } catch (error: Exception) {
                        if (valid(version)) {
                            began = null
                            failed(error)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (valid(version)) failed(error)
            null
        }
    }

    private fun check(version: Any, width: Int?, height: Int?, event: Boolean) {
        if (expired(version)) return
        val source = try { read() } catch (_: DisplayRotationChangingException) {
            if (!valid(version)) return
            // An incoherent snapshot is expected during rotation, but cannot count as stability.
            unchangedSince = null
            if (!expired(version))
                scheduled = schedule(version, 100) { check(version, width, height, event) }
            return
        }
        // A newer callback or retirement may arrive while the display service is answering.
        if (!valid(version)) return
        if (expired(version)) return
        val now = clockNanos()
        val old = previous
        if (unchangedSince == null || old == null || old.width != source.width ||
            old.height != source.height || old.rotation != source.rotation)
            unchangedSince = now
        if (event || old != source) {
            if (!offer(version, source)) return
            published(source, width, height)
        }
        previous = source
        if (!valid(version)) return
        // Stability describes metadata only, not the VirtualDisplay or buffer contents.
        if (expired(version)) return
        if (now - checkNotNull(unchangedSince) >= TimeUnit.SECONDS.toNanos(1)) {
            began = null
        } else {
            scheduled = schedule(version, 100) { check(version, null, null, event = false) }
        }
    }

    private fun expired(version: Any): Boolean {
        val start = began ?: return true
        val now = clockNanos()
        if (!valid(version)) return true
        if (now - start < TimeUnit.SECONDS.toNanos(10)) return false
        began = null
        unchangedSince = null
        timedOut()
        if (!valid(version)) return true
        while (true) {
            val before = state.get()
            if (before.closed || before.version !== version) return true
            // Terminal recovery failure and a fresh event must have one winner.
            if (state.compareAndSet(before, State(version, closed = recovery))) break
        }
        if (recovery) {
            scheduler.close()
            if (current()) failed(IOException("TIMEOUT: capture display metadata did not stabilize after bounded retry"))
        } else {
            recovery = true
            scheduled = schedule(version, 1000) {
                began = clockNanos()
                unchangedSince = null
                check(version, null, null, event = true)
            }
        }
        return true
    }

    private fun offer(version: Any, source: CaptureDisplay): Boolean {
        while (true) {
            val before = state.get()
            if (before.closed || before.version !== version || !current()) return false
            // An event/close between the read and this CAS rejects the old publication.
            if (state.compareAndSet(before, State(version, source))) return true
        }
    }

    fun claim(): CaptureDisplay? {
        while (true) {
            val before = state.get()
            val source = before.pending ?: return null
            if (before.closed || !current()) return null
            // Events before this CAS invalidate the snapshot. Events after it cannot revoke
            // the already-in-flight resize without blocking the capture worker.
            if (state.compareAndSet(before, State(before.version))) return source
        }
    }

    override fun close() {
        while (true) {
            val before = state.get()
            if (before.closed) return
            if (state.compareAndSet(before, State(before.version, closed = true))) {
                scheduler.close()
                return
            }
        }
    }
}
