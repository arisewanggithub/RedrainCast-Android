package org.screencopy.receiver.net

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock

internal class ControlObserverMetrics {
    private val open = AtomicBoolean(true)
    private val dropped = AtomicLong()
    private val pending = AtomicLong()
    private val uncertain = AtomicLong()

    data class Snapshot(val dropped: Long, val pending: Long, val uncertain: Long)

    fun begin(): Boolean {
        pending.incrementAndGet()
        if (open.get()) return true
        reject()
        return false
    }

    fun reject() {
        dropped.incrementAndGet()
        pending.decrementAndGet()
    }

    fun complete() { pending.decrementAndGet() }
    fun uncertain(count: Long = 1) { uncertain.addAndGet(count) }
    fun snapshot() = Snapshot(dropped.get(), pending.get(), uncertain.get())
    fun seal(): Snapshot {
        open.set(false)
        return snapshot()
    }
}

/** Optional subscriber notifications are bounded and may be dropped; they never own retirement. */
internal object ControlRetirementObserver {
    private val lock = ReentrantLock()
    private val queue = ArrayDeque<() -> Unit>()
    private val worker = Thread({
        while (true) {
            val action = lock.run {
                lock()
                try { queue.removeFirstOrNull() } finally { unlock() }
            }
            if (action == null) LockSupport.park()
            else try { action() } catch (_: Exception) { }
        }
    }, "receiver-control-retirement-observer").apply { isDaemon = true; start() }

    fun offer(metrics: ControlObserverMetrics, action: () -> Unit) {
        if (!metrics.begin()) return
        if (!lock.tryLock()) { metrics.reject(); return }
        try {
            if (queue.size == 64) { metrics.reject(); return }
            queue.addLast {
                try { action() } finally { metrics.complete() }
            }
        } finally { lock.unlock() }
        LockSupport.unpark(worker)
    }
}
