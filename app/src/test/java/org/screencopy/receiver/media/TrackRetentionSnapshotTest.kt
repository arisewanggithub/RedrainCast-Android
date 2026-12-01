package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TrackRetentionSnapshotTest {
    private class Worker : TrackWorker("retention-test", 1024, { _, detail -> error(detail) }) {
        override fun step() {}
        override fun release() { clearInputRetention() }
        fun retain(bytes: Int) { check(reserveInputBytes(bytes)); retainDecodedInput(bytes) }
        fun releaseRetained(bytes: Int) = releaseDecodedInput(bytes)
        fun take() = next()
        fun snapshot() = retentionSnapshot().let {
            listOf(it.decodedBytes, it.decodedPackets, it.encodedBytes, it.encodedPackets)
        }
    }

    @Test fun diagnosticReadersDoNotWaitForCoreMonitorAndObserveCommittedRetentionPair() {
        val worker = Worker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val monitor = TrackWorker::class.java.getDeclaredField("monitor").apply { isAccessible = true }.get(worker)
        worker.tryOffer(AccessUnit(0, byteArrayOf(1, 2, 3, 4)))
        worker.tryOffer(AccessUnit(1000, byteArrayOf(1, 2, 3, 4)))
        worker.retain(8)
        val holder = CompletableFuture.runAsync {
            synchronized(monitor) { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
        }
        try {
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val snapshot = CompletableFuture.supplyAsync { worker.snapshot() to worker.queuedPackets() }
                .get(1, TimeUnit.SECONDS)
            assertEquals(listOf(8, 1, 8, 2), snapshot.first)
            assertEquals(2, snapshot.second)
            release.countDown()
            holder.get(1, TimeUnit.SECONDS)
            worker.take()
            worker.releaseRetained(8)
            assertEquals(listOf(0, 0, 4, 1), worker.snapshot())
            worker.close()
            assertEquals(listOf(0, 0, 0, 0), worker.snapshot())
        } finally { release.countDown(); holder.get(2, TimeUnit.SECONDS); worker.close() }
    }
}
