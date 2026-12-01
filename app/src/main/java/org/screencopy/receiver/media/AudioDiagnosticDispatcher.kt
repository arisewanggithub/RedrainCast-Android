package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock

internal fun interface AudioDiagnosticSnapshot {
    fun lines(): List<String>
}

/**
 * One process-wide daemon and a fixed queue. Admission never waits for the queue lock.
 * Accepted snapshots retain their callback and order across player retirement; callbacks
 * must therefore use only process-lifetime resources. Reports and typed diagnostic callbacks
 * are routine and may be dropped. Failure telemetry is independent of this dispatcher.
 */
internal class AudioDiagnosticDispatcher(
    private val capacity: Int,
    private val beforeFirstParkForTest: () -> Unit = {},
    private val error: (Exception) -> Unit = {
        System.err.println("Audio diagnostic callback failed: ${it.javaClass.name}")
    }
) {
    private sealed interface Item {
        data class Snapshot(val snapshot: AudioDiagnosticSnapshot, val callback: (String) -> Unit) : Item
        data class Action(val callback: () -> Unit) : Item
    }
    private val lock = ReentrantLock()
    private val queue = ArrayDeque<Item>()
    private val dropped = AtomicLong()
    private val failed = AtomicLong()
    @Volatile private var stopForTest = false
    init { require(capacity > 0) }
    private val worker = Thread(::consume, "audio-diagnostic-reports").apply {
        isDaemon = true
        start()
    }

    fun publish(snapshot: AudioDiagnosticSnapshot, callback: (String) -> Unit): Boolean =
        admit(Item.Snapshot(snapshot, callback))

    fun publishAction(callback: () -> Unit): Boolean = admit(Item.Action(callback))

    private fun admit(item: Item): Boolean {
        if (!lock.tryLock()) { dropped.incrementAndGet(); return false }
        try {
            if (queue.size == capacity) { dropped.incrementAndGet(); return false }
            queue.addLast(item)
        } finally { lock.unlock() }
        LockSupport.unpark(worker)
        return true
    }

    fun dropped(): Long = dropped.get()
    fun failed(): Long = failed.get()

    internal fun shutdownForTest() {
        stopForTest = true
        LockSupport.unpark(worker)
        worker.join(3000)
        check(!worker.isAlive)
    }

    private fun consume() {
        var firstPark = true
        while (true) {
            val item = lock.run {
                lock()
                try { queue.removeFirstOrNull() } finally { unlock() }
            }
            if (item == null) {
                if (stopForTest) return
                if (firstPark) {
                    firstPark = false
                    beforeFirstParkForTest()
                    continue
                }
                LockSupport.park()
                continue
            }
            try {
                when (item) {
                    is Item.Action -> item.callback()
                    is Item.Snapshot -> {
                        val lines = item.snapshot.lines()
                        val lost = dropped.get()
                        val failures = failed.get()
                        lines.forEachIndexed { index, line ->
                            item.callback(if (index == 0)
                                "$line dispatcher_dropped_total=$lost dispatcher_failed_total=$failures" else line)
                        }
                    }
                }
            } catch (failure: Exception) {
                failed.incrementAndGet()
                error(failure)
            }
        }
    }
}

internal object AudioDiagnosticReports {
    val dispatcher = AudioDiagnosticDispatcher(16)
}
