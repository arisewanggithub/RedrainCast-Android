package dev.screencopy.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DiscoverySnapshotPublisherTest {
    @Test(timeout = 10_000) fun endpointSnapshotCapturedBeforeNetworkLossCannotPublishAfterRetirement() {
        val stateLock = Any()
        var visible = listOf("receiver")
        val oldSnapshotCaptured = CountDownLatch(1)
        val allowOldPublication = CountDownLatch(1)
        val retirementStarted = CountDownLatch(1)
        val retirementFinished = CountDownLatch(1)
        val published = CopyOnWriteArrayList<List<String>>()
        val failure = AtomicReference<Throwable?>()
        val publisher = DiscoverySnapshotPublisher(
            minimumIntervalNs = 0,
            snapshot = { now ->
                val value = synchronized(stateLock) { visible }
                if (now == 1L) {
                    oldSnapshotCaptured.countDown()
                    check(allowOldPublication.await(3, TimeUnit.SECONDS))
                }
                value
            },
            update = { published.add(it) }
        )

        val oldWorker = Thread({
            try { publisher.publish(1, force = true) }
            catch (error: Throwable) { failure.compareAndSet(null, error) }
        }, "discovery-old-snapshot")
        oldWorker.start()
        assertTrue(oldSnapshotCaptured.await(3, TimeUnit.SECONDS))

        synchronized(stateLock) { visible = emptyList() }
        val networkRetirement = Thread({
            try {
                retirementStarted.countDown()
                publisher.publish(2, force = true)
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
            } finally {
                retirementFinished.countDown()
            }
        }, "discovery-network-retirement")
        networkRetirement.start()
        assertTrue(retirementStarted.await(3, TimeUnit.SECONDS))
        assertFalse(retirementFinished.await(100, TimeUnit.MILLISECONDS))

        allowOldPublication.countDown()
        oldWorker.join(3_000)
        networkRetirement.join(3_000)

        assertFalse(oldWorker.isAlive)
        assertFalse(networkRetirement.isAlive)
        failure.get()?.let { throw AssertionError("Snapshot publication failed", it) }
        assertEquals(listOf(listOf("receiver"), emptyList<String>()), published.toList())
    }
}
