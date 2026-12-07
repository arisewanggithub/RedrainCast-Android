package dev.redrain.cast.diagnostics

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class LiveQueueSnapshot(
    val requestId: Long,
    val session: Long,
    val generation: Int,
    val observedAtNs: Long,
    val entries: Int,
    val bytes: Int?,
    val oldestAtNs: Long?,
    val maxEntries: Int,
    val maxBytes: Int
)

/** Requests and publication never acquire a media lock. */
internal class LiveQueueSource(initialRequestId: Long = 0) {
    init { require(initialRequestId >= 0) }
    private val requested = AtomicLong(initialRequestId)
    private data class Published(val snapshot: LiveQueueSnapshot, val sequence: Long)
    private val published = AtomicReference<Published?>()

    fun request(): Long? {
        while (true) {
            val current = requested.get()
            if (current == Long.MAX_VALUE) return null
            if (requested.compareAndSet(current, current + 1)) return current + 1
        }
    }

    fun latest(): LiveQueueSnapshot? = published.get()?.snapshot
    /** Capture before reading the observation clock or any queue state. */
    fun beginSample(): Long? {
        val request = requested.get()
        return request.takeIf { it > (published.get()?.snapshot?.requestId ?: 0L) }
    }

    fun publish(request: Long, session: Long, generation: Int, at: Long, entries: Int, bytes: Int?,
                oldestAt: Long?, maxEntries: Int, maxBytes: Int, sequence: Long = 0) {
        val candidate = Published(LiveQueueSnapshot(request, session, generation, at, entries, bytes,
            oldestAt, maxEntries, maxBytes), sequence)
        while (true) {
            val old = published.get()
            if (old != null && (request < old.snapshot.requestId ||
                    request == old.snapshot.requestId && sequence <= old.sequence)) return
            if (published.compareAndSet(old, candidate)) return
        }
    }
}
