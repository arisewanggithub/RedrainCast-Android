package org.screencopy.receiver.net

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReceiverV4NativeAttemptsTest {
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
            assertNull(slots.tryAcquire(1, AutoCloseable {}))
            val audio = checkNotNull(slots.tryAcquire(2, AutoCloseable { closed.incrementAndGet() }))
            assertTrue(audio.current())
            assertTrue(audio.finish {})
            assertEquals(1, closed.get())
            release.countDown()
            assertTrue(cleanup.get(2, TimeUnit.SECONDS))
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
        assertFalse(attempt.finish {})
        assertEquals(0, closed.get())
        assertNull(slots.tryAcquire(2, AutoCloseable {}))
        val other = checkNotNull(slots.tryAcquire(1, AutoCloseable {}))
        assertTrue(other.finish {})
    }
}
