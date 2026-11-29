package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class PacketBudgetTest {
    @Test fun reorderedDuplicateExtremaSurviveRemovalAndClear() {
        val budget = PacketBudget(100, 100)
        listOf(50L, 10, 90, 10, 90, 50).forEach { budget.add(AccessUnit(it, ByteArray(1))) }
        budget.remove()
        budget.remove()
        assertEquals(110L, checkNotNull(budget.pressure(AccessUnit(120, ByteArray(1)))).spanUs)
        budget.remove()
        assertEquals(110L, checkNotNull(budget.pressure(AccessUnit(120, ByteArray(1)))).spanUs)
        budget.remove()
        assertNull(budget.pressure(AccessUnit(120, ByteArray(1))))
        budget.clear()
        assertNull(budget.pressure(AccessUnit(500, ByteArray(1))))
        budget.add(AccessUnit(500, ByteArray(1)))
        assertEquals(101L, checkNotNull(budget.pressure(AccessUnit(399, ByteArray(1)))).spanUs)
    }

    @Test fun pressureMatchesReorderedQueueThroughRepeatedAdmissionsAndRemovals() {
        val random = java.util.Random(23)
        val budget = PacketBudget(70, 60)
        val queued = ArrayDeque<AccessUnit>()
        repeat(3000) {
            if (queued.isNotEmpty() && random.nextBoolean()) {
                queued.removeFirst()
                budget.remove()
            } else {
                val packet = AccessUnit(random.nextInt(140).toLong(), ByteArray(1 + random.nextInt(9)))
                val retained = random.nextInt(5)
                val pts = queued.map { it.ptsUs } + packet.ptsUs
                val span = pts.max() - pts.min()
                val bytes = queued.sumOf { it.bytes.size }
                val limit = when {
                    queued.size >= 8 -> QueueLimit.PACKETS
                    bytes + retained + packet.bytes.size > 70 -> QueueLimit.BYTES
                    span > 60 -> QueueLimit.PTS
                    else -> null
                }
                val pressure = budget.pressure(packet, 2, 8, 3, retained)
                assertEquals(limit, pressure?.limit)
                if (pressure == null) {
                    budget.add(packet)
                    queued.addLast(packet)
                } else {
                    assertEquals(span, pressure.spanUs)
                    assertEquals(bytes + retained, pressure.queuedBytes)
                    assertEquals(queued.size, pressure.queuedPackets)
                }
            }
        }
    }

    @Test fun reorderedDependencyCountsInRawSpanUntilDequeued() {
        val budget = PacketBudget(100, 250_000)
        budget.add(AccessUnit(1_370_000, byteArrayOf(1)))
        budget.add(AccessUnit(1_390_000, byteArrayOf(2)))
        assertEquals(390_000L, budget.pressure(AccessUnit(1_000_000, byteArrayOf(3)))?.spanUs)
        budget.remove()
        assertEquals(390_000L, budget.pressure(AccessUnit(1_000_000, byteArrayOf(3)))?.spanUs)
        budget.remove()
        budget.add(AccessUnit(1_000_000, byteArrayOf(3)))
    }

    @Test fun bytesAreBoundedBeforeQueueing() {
        val budget = PacketBudget(10, 250_000)
        budget.add(AccessUnit(0, ByteArray(10)))
        assertThrows(PlaybackException::class.java) { budget.add(AccessUnit(1, ByteArray(1))) }
        budget.remove()
        budget.add(AccessUnit(2, ByteArray(10)))
    }

    @Test fun durationIsBoundedAtExactThreshold() {
        val budget = PacketBudget(100, 250_000)
        budget.add(AccessUnit(100, ByteArray(1)))
        budget.add(AccessUnit(250_100, ByteArray(1)))
        assertThrows(PlaybackException::class.java) { budget.add(AccessUnit(250_101, ByteArray(1))) }
    }

    @Test fun negativeTimestampIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            PacketBudget(10, 10).add(AccessUnit(-1, byteArrayOf(1)))
        }

    }

    @Test fun presentationReorderingDoesNotBreakDecodeOrder() {
        val budget = PacketBudget(10, 250_000)
        budget.add(AccessUnit(0, byteArrayOf(1)))
        budget.add(AccessUnit(66_666, byteArrayOf(2)))
        budget.add(AccessUnit(33_333, byteArrayOf(3)))
        repeat(3) { budget.remove() }
    }

    @Test fun actualVideoBudgetIsEightMiBAnd250Milliseconds() {
        val budget = PacketBudget(8 * 1024 * 1024, 250_000)
        budget.add(AccessUnit(0, ByteArray(4 * 1024 * 1024)))
        budget.add(AccessUnit(250_000, ByteArray(4 * 1024 * 1024)))
        assertThrows(PlaybackException::class.java) { budget.add(AccessUnit(250_000, byteArrayOf(1))) }
        budget.remove()
        budget.add(AccessUnit(500_000, byteArrayOf(1)))
        assertThrows(PlaybackException::class.java) { budget.add(AccessUnit(500_001, byteArrayOf(1))) }
    }
}
