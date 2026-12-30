package org.screencopy.receiver.net

import org.screencopy.receiver.protocol.Message
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal class TrackControlPublication(
    val message: Message,
    val current: () -> Boolean,
    val admitted: () -> Unit,
    val written: () -> Unit = {},
    val writeCompleted: ((Long) -> Unit)? = null,
    val traceFrame: Long = 0,
    val guardWriteClaim: ((() -> Boolean) -> Boolean)? = null
) {
    private val ownership = AtomicInteger()
    private val writeUncertainty = AtomicBoolean()
    val cancelled: Boolean get() = ownership.get() == 2
    private val enqueueEvidence = AtomicInteger()

    fun claimWrite(): Boolean {
        fun claim() = ownership.compareAndSet(0, 1)
        return guardWriteClaim?.invoke(::claim) ?: claim()
    }
    fun finishedWrite() { ownership.compareAndSet(1, 3) }

    // Diagnostic reporting is consumer/retirement work, never track-producer work.
    fun report(observed: (Message, ControlWriter.Boundary, Int, Int, Long) -> Unit,
               packets: Int = -1, bytes: Int = -1, oldest: Long = -1) {
        if (!enqueueEvidence.compareAndSet(0, 1)) return
        ControlWriter.observeReadyBoundary(message, ControlWriter.Boundary.ENQUEUED)
        enqueueEvidence.set(2)
        try { observed(message, ControlWriter.Boundary.ENQUEUED, packets, bytes, oldest) }
        catch (_: Exception) { }
    }

    fun cancel(observed: (Message, ControlWriter.Boundary, Int, Int, Long) -> Unit,
               uncertain: () -> Unit) {
        if (!ownership.compareAndSet(0, 2)) {
            if (ownership.get() == 1 && writeUncertainty.compareAndSet(false, true)) uncertain()
            return
        }
        if (enqueueEvidence.compareAndSet(0, 1)) {
            ControlWriter.observeReadyBoundary(message, ControlWriter.Boundary.ENQUEUED)
            enqueueEvidence.set(2)
            observe(observed, ControlWriter.Boundary.ENQUEUED)
        } else if (enqueueEvidence.get() != 2) {
            uncertain()
        }
        ControlWriter.observeReadyBoundary(message, ControlWriter.Boundary.CANCELLED)
        observe(observed, ControlWriter.Boundary.CANCELLED)
    }

    private fun observe(observed: (Message, ControlWriter.Boundary, Int, Int, Long) -> Unit,
                        boundary: ControlWriter.Boundary) {
        try { observed(message, boundary, -1, -1, -1) }
        catch (_: Exception) { /* Optional observations cannot veto an ownership fence. */ }
    }
}

/**
 * One serialized track owner writes tail; the control consumer writes head. Retirement only
 * snapshots/cancels entries, never consumes them. Volatile indices publish slot ownership.
 */
internal class TrackControlQueue {
    companion object {
        const val CAPACITY = 16
        const val MAX_PAYLOAD = 8192
        const val MAX_BYTES = CAPACITY * (40 + MAX_PAYLOAD)
    }

    private val slots = arrayOfNulls<TrackControlPublication>(CAPACITY)
    @Volatile private var head = 0
    @Volatile private var tail = 0
    @Volatile private var consumedBytes = 0
    private var publishedBytes = 0

    fun packets(): Int = tail - head
    fun bytes(): Int = publishedBytes - consumedBytes

    fun offer(publication: TrackControlPublication): Boolean {
        val next = tail
        if (next - head == CAPACITY) return false
        slots[next and (CAPACITY - 1)] = publication
        publishedBytes += 40 + publication.message.payload.size
        tail = next + 1
        return true
    }

    fun poll(): TrackControlPublication? {
        val next = head
        if (next == tail) return null
        val index = next and (CAPACITY - 1)
        val publication = checkNotNull(slots[index])
        slots[index] = null
        consumedBytes += 40 + publication.message.payload.size
        head = next + 1
        return publication
    }

    fun peek(): TrackControlPublication? {
        val next = head
        return if (next == tail) null else slots[next and (CAPACITY - 1)]
    }

    fun cancelPending(observed: (Message, ControlWriter.Boundary, Int, Int, Long) -> Unit,
                      uncertain: () -> Unit) {
        val first = head
        val count = (tail - first).coerceIn(0, CAPACITY)
        repeat(count) { offset ->
            slots[(first + offset) and (CAPACITY - 1)]?.cancel(observed, uncertain)
        }
    }
}
