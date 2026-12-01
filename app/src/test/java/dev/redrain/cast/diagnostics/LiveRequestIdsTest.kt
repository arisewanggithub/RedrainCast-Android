package dev.redrain.cast.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class LiveRequestIdsTest {
    @Test fun canonicalPositiveIdsDoNotPermitReplayOrWrap() {
        val ids = LiveRequestIds()
        for (invalid in listOf("", "0", "00", "01", "-1", "+1", "1.0", "1e2",
            "9223372036854775808", "１２")) {
            assertEquals(LiveRequestIds.Result.INVALID, ids.consume(invalid))
        }
        assertEquals(LiveRequestIds.Result.ACCEPTED, ids.consume("1"))
        assertEquals(LiveRequestIds.Result.STALE, ids.consume("1"))
        for (id in 2..5000) assertEquals(LiveRequestIds.Result.ACCEPTED, ids.consume(id.toString()))
        assertEquals(LiveRequestIds.Result.STALE, ids.consume("4999"))
        assertEquals(LiveRequestIds.Result.ACCEPTED_LAST, ids.consume(Long.MAX_VALUE.toString()))
        assertEquals(LiveRequestIds.Result.EXHAUSTED, ids.consume("1"))
    }

    @Test fun concurrentDuplicateIdsAreConsumedOnce() {
        val ids = LiveRequestIds()
        val start = CountDownLatch(1)
        val accepted = AtomicInteger()
        val threads = List(16) {
            Thread {
                start.await()
                if (ids.consume("1") == LiveRequestIds.Result.ACCEPTED) accepted.incrementAndGet()
            }.also { it.start() }
        }
        start.countDown()
        threads.forEach { it.join() }
        assertEquals(1, accepted.get())
        assertEquals(LiveRequestIds.Result.STALE, ids.consume("1"))
    }
}
