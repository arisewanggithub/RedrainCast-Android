package org.screencopy.receiver.net

import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock

/** Routine reports may be dropped and outlive their session; subscribers must not own media resources. */
internal class ReceiverDiagnosticDispatcher(private val capacity: Int = 64) {
    private data class Item(val line: String, val subscriber: (String) -> Unit, val evictable: Boolean = true)
    private val lock = ReentrantLock()
    private val queue = ArrayDeque<Item>()
    @Volatile private var stopped = false
    init { require(capacity > 0) }
    private val worker = Thread(::consume, "receiver-diagnostic-reports").apply { isDaemon = true; start() }

    fun publish(line: String, subscriber: (String) -> Unit): Boolean = offer(Item(line.take(4096), subscriber))

    fun publishAdmission(action: () -> Unit): Boolean = offer(Item("", { action() }, evictable = false))

    private fun offer(item: Item): Boolean {
        if (stopped || !lock.tryLock()) return false
        try {
            if (stopped || queue.size == capacity) return false
            queue.addLast(item)
        } finally { lock.unlock() }
        LockSupport.unpark(worker)
        return true
    }

    fun publishStartup(line: String, subscriber: (String) -> Unit): Boolean {
        lock.lock()
        try {
            if (stopped) return false
            if (queue.size == capacity) {
                val evict = queue.indexOfFirst { it.evictable }
                if (evict < 0) return false
                queue.removeAt(evict)
            }
            queue.addLast(Item(line.take(4096), subscriber))
        } finally { lock.unlock() }
        LockSupport.unpark(worker)
        return true
    }

    private fun consume() {
        while (!stopped) {
            val item = lock.run {
                lock()
                try { queue.removeFirstOrNull() } finally { unlock() }
            }
            if (item == null) {
                LockSupport.park()
                continue
            }
            try { item.subscriber(item.line) } catch (_: Exception) { }
        }
    }

    fun shutdownForTest() {
        stopped = true
        LockSupport.unpark(worker)
        worker.join(3000)
        check(!worker.isAlive)
    }
}

internal object ReceiverDiagnosticReports {
    val dispatcher = ReceiverDiagnosticDispatcher()
}
