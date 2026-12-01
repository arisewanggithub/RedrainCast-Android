package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LiveQueueSourceTest {
    @Test fun concurrentRequestAfterSampleStartIsNotAcknowledgedByOldData() {
        val source = LiveQueueSource()
        val first = checkNotNull(source.request())
        val samplingStarted = CyclicBarrier(2)
        val requestCompleted = CyclicBarrier(2)
        val owner = Executors.newSingleThreadExecutor()
        try {
            val publication = owner.submit {
                val request = checkNotNull(source.beginSample())
                val observedAt = 100L
                val entries = 2
                samplingStarted.await(3, TimeUnit.SECONDS)
                requestCompleted.await(3, TimeUnit.SECONDS)
                source.publish(request, 73, 3, observedAt, entries, 20, null, 48, 1000)
            }
            samplingStarted.await(3, TimeUnit.SECONDS)
            val stopRequest = checkNotNull(source.request())
            requestCompleted.await(3, TimeUnit.SECONDS)
            publication.get(3, TimeUnit.SECONDS)
            val old = checkNotNull(source.latest())
            assertEquals(first, old.requestId)
            assertTrue(old.requestId < stopRequest)
            assertEquals(100L, old.observedAtNs)
            val pending = checkNotNull(source.beginSample())
            assertEquals(stopRequest, pending)
            source.publish(pending, 73, 3, 101, 1, 10, null, 48, 1000)
            assertEquals(stopRequest, source.latest()?.requestId)
            assertNull(source.beginSample())
        } finally { owner.shutdownNow() }
    }
}
