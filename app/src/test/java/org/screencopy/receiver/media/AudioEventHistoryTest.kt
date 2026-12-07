package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class AudioEventHistoryTest {
    @Test fun boundedHistoryIncludesOrderedPacketAndPreRefillEvidence() {
        val history = AudioEventHistory()
        history.start(3)
        repeat(600) { history.record(it * 1000L, "receive", it.toLong(), 3840) }
        history.record(600000, "dequeue", 599, 0)
        history.refill(601000, 0, 960)
        val lines = history.dump(602000, 4)
        assertTrue(lines.first().contains("native_delta=1"))
        assertTrue(lines.first().contains("entries=512"))
        assertTrue(lines.first().contains("overwritten=90"))
        assertTrue(lines.last().contains("-2,dequeue,599,0;-1,refill,0,960"))
        assertEquals(65, lines.size)
        assertTrue(lines.all { it.length < 2000 })
    }

    @Test fun throttledUnderrunsAreRetainedAndNoEventProducesNoLog() {
        val history = AudioEventHistory()
        history.start(0)
        assertTrue(history.dump(0, 0).isEmpty())
        assertTrue(history.dump(1000, 1).first().contains("native_delta=1"))
        assertTrue(history.dump(500000000, 3).isEmpty())
        assertTrue(history.dump(1000001000, 3).first().contains("native_delta=2"))
        assertTrue(history.dump(2000001000, 3).isEmpty())
    }

    @Test fun concurrentRecordsProduceConsistentOrderedDumpSnapshots() {
        val history = AudioEventHistory()
        history.start(0)
        val start = CountDownLatch(1)
        val done = CountDownLatch(1)
        val writer = Thread {
            try {
                start.await()
                repeat(2000) { history.record(it * 1000L, "receive", it.toLong(), 1) }
            } finally { done.countDown() }
        }
        writer.start()
        try {
            start.countDown()
            repeat(40) { index ->
                val lines = history.dump((index + 1) * 1_000_000_000L, index + 1)
                if (lines.isEmpty()) return@repeat
                val count = Regex("entries=(\\d+)").find(lines.first())!!.groupValues[1].toInt()
                val entries = lines.drop(1).flatMap { it.substringAfter(" data=").split(";") }
                assertEquals(count, entries.size)
                val ids = entries.map { it.split(",")[2].toLong() }
                assertEquals(ids.sorted(), ids)
                assertEquals(ids.size, ids.toSet().size)
            }
            assertTrue(done.await(3, TimeUnit.SECONDS))
        } finally {
            start.countDown()
            writer.join(3000)
        }
    }

    @Test fun stalledQueueProducerCannotBlockHistoryOrPublishOlderQueueEvent() {
        val history = AudioEventHistory()
        history.start(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        history.beforeRecordPublicationForTest = {
            if (first.compareAndSet(true, false)) { entered.countDown(); release.await() }
        }
        val producer = Thread { history.recordQueue(1, 1, "admit", 1, 1) }
        producer.start()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val done = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val other = Thread {
                try {
                    history.recordQueue(2, 2, "dequeue", 2, 0)
                    repeat(511) { history.record(3 + it.toLong(), "receive", it.toLong(), 1) }
                    val lines = history.dump(1000, 1)
                    assertTrue(lines.first().contains("native_delta=1"))
                    assertTrue(lines.first().contains("entries=512"))
                } catch (error: Throwable) { failure.set(error) }
                finally { done.countDown() }
            }
            other.start()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            other.join()
            assertNull(failure.get())
        } finally {
            release.countDown()
            producer.join(3000)
        }
        history.beforeRecordPublicationForTest = null
        val lines = history.dump(1_000_001_000, 2)
        assertTrue(lines.first().contains("native_delta=1"))
        assertTrue(lines.first().contains("dropped=1"))
        assertTrue(lines.any { it.contains("dequeue,2,0") })
        assertFalse(lines.any { it.contains("admit,1,1") })
    }
}
