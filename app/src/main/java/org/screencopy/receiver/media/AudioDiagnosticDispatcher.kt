package org.screencopy.receiver.media

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

internal fun interface AudioDiagnosticSnapshot {
    fun lines(): List<String>
}

/**
 * One process-wide daemon and a bounded atomic queue. Admission never waits for the consumer.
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
    private val queue = AtomicReference<List<Item>>(emptyList())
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
        repeat(4) {
            val previous = queue.get()
            if (previous.size >= capacity) {
                dropped.incrementAndGet()
                return false
            }
            if (queue.compareAndSet(previous, previous + item)) {
                LockSupport.unpark(worker)
                return true
            }
        }
        dropped.incrementAndGet()
        return false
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
            val item = take()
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

    private fun take(): Item? {
        while (true) {
            val previous = queue.get()
            if (previous.isEmpty()) return null
            if (queue.compareAndSet(previous, previous.drop(1))) return previous[0]
        }
    }
}

internal object AudioDiagnosticReports {
    val dispatcher = AudioDiagnosticDispatcher(16)
}
