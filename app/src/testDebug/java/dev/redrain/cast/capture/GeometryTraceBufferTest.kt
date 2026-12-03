package dev.redrain.cast.capture

import org.junit.Assert.*
import org.junit.Test

class GeometryTraceBufferTest {
    @Test fun delayedOlderPublicationCannotReplaceANewerLap() {
        val buffer = GeometryTraceBuffer(3)
        buffer.publish(3, 300, "recent".toByteArray())
        buffer.publish(0, 100, "late-old".toByteArray())
        buffer.publish(4, 250, "newest-sequence".toByteArray())
        val events = buffer.snapshot(2, 5)
        assertEquals(listOf(3, 4), events.map { it.sequence })
        assertEquals(listOf(300L, 250L), events.map { it.monotonicNs })
        assertEquals("recent", events.first().bytes.toString(Charsets.UTF_8))
        assertEquals(1, buffer.supersededPublications.get())
    }

    @Test fun snapshotRejectsOldLapAndOversizedEventWithoutGrowingStorage() {
        val buffer = GeometryTraceBuffer(2)
        buffer.publish(0, 1, byteArrayOf(1))
        buffer.publish(1, 2, byteArrayOf(2))
        buffer.publish(2, 3, byteArrayOf(3))
        buffer.publish(3, 4, ByteArray(GeometryTraceBuffer.MAX_EVENT_BYTES + 1))
        assertEquals(listOf(2), buffer.snapshot(2, 4).map { it.sequence })
        assertEquals(1, buffer.overwrittenEntries.get())
        assertEquals(1, buffer.oversizedEvents.get())
    }
}
