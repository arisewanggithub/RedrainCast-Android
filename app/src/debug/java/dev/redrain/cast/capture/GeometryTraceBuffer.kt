package dev.redrain.cast.capture

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

internal class GeometryTraceBuffer(val capacity: Int) {
    internal data class Entry(val sequence: Int, val monotonicNs: Long, val bytes: ByteArray)

    private val entries = AtomicReferenceArray<Entry?>(capacity)
    val overwrittenEntries = AtomicInteger()
    val supersededPublications = AtomicInteger()
    val contentionDrops = AtomicInteger()
    val oversizedEvents = AtomicInteger()

    fun publish(sequence: Int, monotonicNs: Long, bytes: ByteArray) {
        if (bytes.size > MAX_EVENT_BYTES) {
            oversizedEvents.incrementAndGet()
            return
        }
        val index = sequence % capacity
        val entry = Entry(sequence, monotonicNs, bytes)
        // A producer can finish after a later lap; never replace the newer reservation.
        repeat(4) {
            val before = entries.get(index)
            if (before != null && before.sequence >= sequence) {
                supersededPublications.incrementAndGet()
                return
            }
            if (entries.compareAndSet(index, before, entry)) {
                if (before != null) overwrittenEntries.incrementAndGet()
                return
            }
        }
        contentionDrops.incrementAndGet()
    }

    fun snapshot(first: Int, until: Int): List<Entry> = buildList {
        for (sequence in first until until) {
            entries.get(sequence % capacity)?.takeIf { it.sequence == sequence }?.let(::add)
        }
    }

    companion object {
        const val MAX_EVENT_BYTES = 4096
    }
}
