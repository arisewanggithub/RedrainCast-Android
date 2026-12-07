package org.screencopy.receiver.net

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.TrackWorker
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReceiverV4NativeAttemptsTest {
    @Test fun failedWorkerOwnedReleaseCannotCertifyNativeRetirement() {
        val failed = CountDownLatch(1)
        val slots = ReceiverV4NativeAttempts()
        val ownerClosed = AtomicInteger()
        val attempt = checkNotNull(slots.tryAcquire(1, AutoCloseable { ownerClosed.incrementAndGet() }))
        val worker = object : TrackWorker("failed-v4-retirement", 1, { _, _ -> failed.countDown() }, 1) {
            override fun step() { retireAtWorkerBoundary() }
            override fun release() { throw IllegalStateException("native cleanup failed") }
        }
        worker.start()
        assertTrue(failed.await(3, TimeUnit.SECONDS))
        assertThrows(IllegalStateException::class.java) { attempt.finish { worker.close() } }
        assertNotNull(attempt.cleanupFailure())
        assertNull(slots.tryAcquire(1, AutoCloseable {}))
        assertEquals(0, ownerClosed.get())
    }

    @Test fun sessionAndPresentationWaitForAllNativeOwners() {
        val closed = mutableListOf<String>()
        val lifetime = ReceiverV4Lifetime(AutoCloseable { closed.add("session") })
        val first = checkNotNull(lifetime.retain())
        val second = checkNotNull(lifetime.retain())
        lifetime.defer(AutoCloseable { closed.add("presentation") })
        lifetime.close()
        assertNull(lifetime.retain())
        first.close()
        assertTrue(closed.isEmpty())
        second.close()
        assertEquals(listOf("presentation", "session"), closed)
        first.close()
        assertEquals(2, closed.size)
    }

    @Test fun failedPresentationRetirementKeepsSessionOwnership() {
        val closed = AtomicInteger()
        val lifetime = ReceiverV4Lifetime(AutoCloseable { closed.incrementAndGet() })
        lifetime.defer(AutoCloseable { throw IllegalStateException("presentation") })
        assertThrows(IllegalStateException::class.java) { lifetime.close() }
        assertEquals(0, closed.get())
    }

    @Test(timeout = 10_000) fun blockedNativeRetirementQuarantinesOnlyItsOwnTrack() {
        val slots = ReceiverV4NativeAttempts()
        val closed = AtomicInteger()
        val video = checkNotNull(slots.tryAcquire(1, AutoCloseable { closed.incrementAndGet() }))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val cleanup = CompletableFuture.supplyAsync {
                video.finish {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(video.current())
            assertFalse(video.await(0))
            assertFalse(video.finish {})
            assertFalse(video.await(0))
            assertNull(slots.tryAcquire(1, AutoCloseable {}))
            val audio = checkNotNull(slots.tryAcquire(2, AutoCloseable { closed.incrementAndGet() }))
            assertTrue(audio.current())
            assertTrue(audio.finish {})
            assertEquals(1, closed.get())
            release.countDown()
            assertTrue(cleanup.get(2, TimeUnit.SECONDS))
            assertTrue(video.await(0))
            assertEquals(2, closed.get())
            val replacement = checkNotNull(slots.tryAcquire(1, AutoCloseable {}))
            assertTrue(replacement.finish {})
        } finally { release.countDown() }
    }

    @Test(timeout = 10_000) fun retiredConstructorCannotReleaseSlotUntilOwnerCleanupFinishes() {
        val slots = ReceiverV4NativeAttempts()
        val closed = AtomicInteger()
        val attempt = checkNotNull(slots.tryAcquire(1, AutoCloseable { closed.incrementAndGet() }))
        val constructing = CountDownLatch(1)
        val complete = CountDownLatch(1)
        try {
            val worker = CompletableFuture.supplyAsync {
                constructing.countDown()
                check(complete.await(3, TimeUnit.SECONDS))
                assertFalse(attempt.current())
                attempt.finish {}
            }
            assertTrue(constructing.await(2, TimeUnit.SECONDS))
            attempt.retire()
            assertNull(slots.tryAcquire(1, AutoCloseable {}))
            assertEquals(0, closed.get())
            complete.countDown()
            assertTrue(worker.get(2, TimeUnit.SECONDS))
            assertEquals(1, closed.get())
        } finally { complete.countDown() }
    }

    @Test fun failedNativeCleanupPermanentlyQuarantinesTheSlotAndLease() {
        val slots = ReceiverV4NativeAttempts()
        val closed = AtomicInteger()
        val attempt = checkNotNull(slots.tryAcquire(2, AutoCloseable { closed.incrementAndGet() }))
        val failure = IllegalStateException("cleanup")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            attempt.finish { throw failure }
        })
        assertSame(failure, attempt.cleanupFailure())
        assertTrue(attempt.settled())
        assertFalse(attempt.await(0))
        assertFalse(attempt.finish {})
        assertEquals(0, closed.get())
        assertNull(slots.tryAcquire(2, AutoCloseable {}))
        val other = checkNotNull(slots.tryAcquire(1, AutoCloseable {}))
        assertTrue(other.finish {})
    }

    @Test(timeout = 10_000) fun cleanupIsNotSuccessfulUntilRetainedOwnerCloseReturns() {
        val slots = ReceiverV4NativeAttempts()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempt = checkNotNull(slots.tryAcquire(1, AutoCloseable {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }))
        try {
            val completion = CompletableFuture.supplyAsync { attempt.finish {} }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(attempt.await(0))
            release.countDown()
            assertTrue(completion.get(2, TimeUnit.SECONDS))
            assertTrue(attempt.await(0))
        } finally { release.countDown() }
    }

    @Test fun failedRetainedOwnerCloseIsNotSuccessful() {
        val slots = ReceiverV4NativeAttempts()
        val attempt = checkNotNull(slots.tryAcquire(1, AutoCloseable { throw IllegalStateException("owner") }))
        assertThrows(IllegalStateException::class.java) { attempt.finish {} }
        assertFalse(attempt.await(0))
        assertNotNull(attempt.cleanupFailure())
        assertNull(slots.tryAcquire(1, AutoCloseable {}))
    }

    @Test fun cancelledOrInterruptedCleanupDoesNotCertifyRetirement() {
        for (error in listOf(java.util.concurrent.CancellationException("cancelled"), InterruptedException("interrupted"))) {
            val slots = ReceiverV4NativeAttempts()
            val attempt = checkNotNull(slots.tryAcquire(1, AutoCloseable {}))
            assertSame(error, assertThrows(error.javaClass) { attempt.finish { throw error } })
            assertFalse(attempt.await(0))
            assertSame(error, attempt.cleanupFailure())
            assertNull(slots.tryAcquire(1, AutoCloseable {}))
        }
    }
}
