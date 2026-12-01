package dev.redrain.cast.diagnostics

import java.util.concurrent.atomic.AtomicLong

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

/** Requests never acquire a media lock. Only the queue owner publishes while already holding it. */
internal class LiveQueueSource(initialRequestId: Long = 0) {
    init { require(initialRequestId >= 0) }
    private val requested = AtomicLong(initialRequestId)
    @Volatile private var published: LiveQueueSnapshot? = null

    fun request(): Long? {
        while (true) {
            val current = requested.get()
            if (current == Long.MAX_VALUE) return null
            if (requested.compareAndSet(current, current + 1)) return current + 1
        }
    }

    fun latest(): LiveQueueSnapshot? = published
    /** Capture before reading the observation clock or any queue state. */
    fun beginSample(): Long? {
        val request = requested.get()
        return request.takeIf { it > (published?.requestId ?: 0L) }
    }

    fun publish(request: Long, session: Long, generation: Int, at: Long, entries: Int, bytes: Int?,
                oldestAt: Long?, maxEntries: Int, maxBytes: Int) {
        if (request <= (published?.requestId ?: 0L)) return
        published = LiveQueueSnapshot(request, session, generation, at, entries, bytes,
            oldestAt, maxEntries, maxBytes)
    }
}
