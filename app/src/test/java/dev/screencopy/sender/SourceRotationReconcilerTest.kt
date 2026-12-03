package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.util.PriorityQueue

class SourceRotationReconcilerTest {
    internal class Scheduler : SourceRotationReconciler.Scheduler {
        class Job(val at: Long, val order: Long, val action: () -> Unit) {
            var cancelled = false
        }
        var now = 0L
        private var order = 0L
        val jobs = PriorityQueue(compareBy<Job> { it.at }.thenBy { it.order })
        override fun schedule(delayMillis: Long, action: () -> Unit): Closeable {
            val job = Job(now + delayMillis, order++, action)
            jobs.add(job)
            return Closeable { job.cancelled = true }
        }
        fun advanceTo(time: Long) {
            while (jobs.peek()?.at?.let { it <= time } == true) {
                val job = jobs.remove()
                now = job.at
                if (!job.cancelled) job.action()
            }
            now = time
        }
        override fun close() { jobs.forEach { it.cancelled = true } }
    }

    private class Fixture {
        val scheduler = Scheduler()
        val portrait = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        var source = portrait
        var current = true
        var reads = 0
        var timeouts = 0
        var duringRead: (() -> Unit)? = null
        var duringClock: (() -> Unit)? = null
        var duringCurrent: (() -> Unit)? = null
        var duringTimeout: (() -> Unit)? = null
        var readFailure: Exception? = null
        val published = mutableListOf<CaptureDisplay>()
        val callbackSizes = mutableListOf<Pair<Int?, Int?>>()
        val failures = mutableListOf<Exception>()
        val reconciler = SourceRotationReconciler(
            current = {
                duringCurrent?.also { duringCurrent = null }?.invoke()
                current
            },
            read = {
                reads++
                val snapshot = source
                duringRead?.also { duringRead = null }?.invoke()
                readFailure?.let { throw it }
                snapshot
            },
            published = { source, width, height ->
                published += source
                callbackSizes += width to height
            },
            failed = { failures += it },
            timedOut = { timeouts++; duringTimeout?.invoke() },
            clockNanos = {
                duringClock?.also { duringClock = null }?.invoke()
                scheduler.now * 1_000_000
            },
            scheduler = scheduler
        )
        fun event(width: Int? = null, height: Int? = null) {
            reconciler.event(width, height)
            scheduler.advanceTo(scheduler.now)
        }
    }

    @Test fun staleCallbackSnapshotIsCorrectedWithoutAnotherEventAndThenGoesIdle() {
        val f = Fixture()
        f.event(1920, 1080)
        assertEquals(listOf(f.portrait), f.published)
        assertEquals(listOf(1920 to 1080), f.callbackSizes)
        f.scheduler.advanceTo(200)
        f.source = f.portrait.copy(width = 1920, height = 1080, rotation = 1)
        f.scheduler.advanceTo(300)
        assertEquals(listOf(f.portrait, f.source), f.published)
        assertEquals(null to null, f.callbackSizes.last())
        f.scheduler.advanceTo(1299)
        assertTrue(f.scheduler.jobs.isNotEmpty())
        f.scheduler.advanceTo(1300)
        val reads = f.reads
        f.scheduler.advanceTo(20_000)
        assertEquals(reads, f.reads)
        assertTrue(f.scheduler.jobs.isEmpty())
        assertEquals(0, f.timeouts)
        assertTrue(f.failures.isEmpty())
    }

    @Test fun supersedingEventFencesAnInFlightReadAndResetsTheContinuousStableInterval() {
        val f = Fixture()
        f.duringRead = {
            f.source = f.portrait.copy(rotation = 2)
            f.reconciler.event()
        }
        f.event()
        assertEquals(listOf(f.source), f.published)
        val staleCheck = f.scheduler.jobs.single().action
        f.scheduler.advanceTo(900)
        f.source = f.portrait.copy(rotation = 3, width = 1920, height = 1080)
        f.event()
        val reads = f.reads
        staleCheck() // Even a task already dequeued when cancelled cannot read or publish.
        assertEquals(reads, f.reads)
        assertEquals(f.source, f.published.last())
        f.scheduler.advanceTo(1899)
        assertTrue(f.scheduler.jobs.any { !it.cancelled })
        f.scheduler.advanceTo(1900)
        assertFalse(f.scheduler.jobs.any { !it.cancelled })
    }

    @Test fun retirementAndClosePreventQueuedChecksOrCallbacksFromRevivingCapture() {
        val f = Fixture()
        f.event()
        val queued = f.scheduler.jobs.single().action
        f.current = false
        assertNull(f.reconciler.claim())
        queued()
        f.reconciler.event()
        assertEquals(1, f.reads)
        f.reconciler.close()
        f.current = true
        assertNull(f.reconciler.claim())
        queued()
        f.event()
        assertEquals(1, f.reads)

        val inFlight = Fixture()
        inFlight.duringRead = { inFlight.reconciler.close() }
        inFlight.event()
        assertTrue(inFlight.published.isEmpty())
        assertTrue(inFlight.scheduler.jobs.isEmpty())
    }

    @Test fun eventBetweenReadValidationAndPublicationRejectsTheOlderSnapshot() {
        val f = Fixture()
        val corrected = f.portrait.copy(width = 1920, height = 1080, rotation = 1)
        f.duringRead = {
            // Arm after read validation; current() then interleaves an event between
            // the publication's state read and its CAS.
            f.duringClock = {
                f.duringCurrent = {
                    f.source = corrected
                    f.reconciler.event()
                }
            }
        }
        f.event()
        assertEquals(listOf(corrected), f.published)
        assertEquals(corrected, f.reconciler.claim())
        assertNull(f.reconciler.claim())
        assertTrue(f.failures.isEmpty())
    }

    @Test fun newerEventInvalidatesPendingMetadataBeforeItsReadIsScheduled() {
        val f = Fixture()
        f.event()
        f.source = f.portrait.copy(rotation = 2)
        f.reconciler.event()
        assertNull(f.reconciler.claim())
        f.scheduler.advanceTo(0)
        assertEquals(f.source, f.reconciler.claim())
        assertNull(f.reconciler.claim())
    }

    @Test fun eventBetweenClaimReadAndCasCannotHandTheWorkerSupersededMetadata() {
        val f = Fixture()
        f.event()
        f.duringCurrent = {
            f.source = f.portrait.copy(rotation = 2)
            f.reconciler.event()
        }
        assertNull(f.reconciler.claim())
        f.scheduler.advanceTo(0)
        assertEquals(f.source, f.reconciler.claim())
        assertNull(f.reconciler.claim())
    }

    @Test fun eventAfterClaimDoesNotRevokeTheAlreadyInFlightTransition() {
        val f = Fixture()
        f.event()
        val inFlight = f.reconciler.claim()
        f.source = f.portrait.copy(rotation = 2)
        f.reconciler.event()
        assertEquals(f.portrait, inFlight)
        assertNull(f.reconciler.claim())
        f.scheduler.advanceTo(0)
        assertEquals(f.source, f.reconciler.claim())
        assertNull(f.reconciler.claim())
    }

    @Test fun evenAnUnchangedNewEventRequiresAnotherContinuousSecondOfStability() {
        val f = Fixture()
        f.event()
        f.scheduler.advanceTo(900)
        f.event()
        f.scheduler.advanceTo(1899)
        assertTrue(f.scheduler.jobs.any { !it.cancelled })
        f.scheduler.advanceTo(1900)
        assertFalse(f.scheduler.jobs.any { !it.cancelled })
        assertEquals(0, f.timeouts)
    }

    @Test fun finalStateStabilizingAfterDeadlineIsObservedWithoutAnotherCallback() {
        val f = Fixture()
        f.event()
        for (time in 100L..10_000L step 100) {
            f.source = f.source.copy(rotation = (checkNotNull(f.source.rotation) + 1) % 4)
            f.scheduler.advanceTo(time)
            if (time % 500 == 0L && time < 10_000) f.event()
        }
        assertEquals(1, f.timeouts)
        val reads = f.reads
        f.scheduler.advanceTo(20_000)
        assertTrue(f.reads > reads)
        assertEquals(f.source, f.published.last())
        assertTrue(f.scheduler.jobs.isEmpty())
        f.event()
        f.scheduler.advanceTo(21_000)
        assertEquals(1, f.timeouts)
        assertTrue(f.scheduler.jobs.isEmpty())
    }

    @Test fun transientUnstableReadsRecoverAndThenRequireAFullSecondOfStableSnapshots() {
        val f = Fixture()
        f.readFailure = DisplayRotationChangingException()
        f.event(1920, 1080)
        f.scheduler.advanceTo(100)
        assertEquals(2, f.reads)
        assertTrue(f.published.isEmpty())
        assertTrue(f.failures.isEmpty())
        f.readFailure = null
        f.source = f.portrait.copy(width = 1920, height = 1080, rotation = 1)
        f.scheduler.advanceTo(200)
        assertEquals(listOf(f.source), f.published)
        assertEquals(listOf(1920 to 1080), f.callbackSizes)
        f.scheduler.advanceTo(1199)
        assertTrue(f.scheduler.jobs.isNotEmpty())
        f.scheduler.advanceTo(1200)
        assertTrue(f.scheduler.jobs.isEmpty())
        assertTrue(f.failures.isEmpty())
        assertEquals(0, f.timeouts)
    }

    @Test fun transientReadBreaksAnOtherwiseUnchangedStabilityInterval() {
        val f = Fixture()
        f.event()
        f.scheduler.advanceTo(800)
        f.readFailure = DisplayRotationChangingException()
        f.scheduler.advanceTo(1000)
        f.readFailure = null
        f.scheduler.advanceTo(1100)
        f.scheduler.advanceTo(2099)
        assertTrue(f.scheduler.jobs.isNotEmpty())
        f.scheduler.advanceTo(2100)
        assertTrue(f.scheduler.jobs.isEmpty())
        assertEquals(listOf(f.portrait), f.published)
        assertTrue(f.failures.isEmpty())
        assertEquals(0, f.timeouts)
    }

    @Test fun continuedInstabilityGetsOneBoundedRetryThenReportsRecoveryFailureAndStops() {
        val f = Fixture()
        f.readFailure = DisplayRotationChangingException()
        f.event()
        f.scheduler.advanceTo(9999)
        assertEquals(100, f.reads)
        assertEquals(0, f.timeouts)
        f.scheduler.advanceTo(10_000)
        assertEquals(1, f.timeouts)
        assertTrue(f.scheduler.jobs.any { !it.cancelled })
        assertTrue(f.failures.isEmpty())
        assertTrue(f.published.isEmpty())
        f.scheduler.advanceTo(21_000)
        assertEquals(200, f.reads)
        assertEquals(2, f.timeouts)
        assertEquals("TIMEOUT", SessionOutcome.errorCode(f.failures.single()))
        assertFalse(f.scheduler.jobs.any { !it.cancelled })
        f.scheduler.advanceTo(100_000)
        assertEquals(200, f.reads)
        f.event()
        assertEquals(200, f.reads)
    }

    @Test fun readCompletingAfterDeadlineCannotPublishAndTimesOutOnlyOnce() {
        val f = Fixture()
        f.readFailure = DisplayRotationChangingException()
        f.event()
        f.scheduler.advanceTo(9800)
        f.readFailure = null
        f.source = f.portrait.copy(width = 1920, height = 1080, rotation = 1)
        f.duringRead = {
            assertEquals(9900L, f.scheduler.now)
            f.scheduler.now = 10_001
        }
        f.scheduler.advanceTo(10_100)
        assertTrue(f.published.isEmpty())
        assertEquals(1, f.timeouts)
        assertTrue(f.failures.isEmpty())
        assertTrue(f.scheduler.jobs.any { !it.cancelled })
        assertEquals(100, f.reads)
        f.scheduler.advanceTo(20_000)
        assertEquals(1, f.timeouts)
        assertTrue(f.reads > 100)
        assertEquals(f.source, f.published.last())
        assertFalse(f.scheduler.jobs.any { !it.cancelled })
    }

    @Test fun eventAtOrAfterDeadlineAlwaysStartsAFreshWindowAndRetainsLatestMetadata() {
        for (at in listOf(10_000L, 10_001L)) {
            val f = Fixture()
            f.event()
            // Hold the scheduler, as a display read/callback backlog can do in production.
            f.scheduler.now = at
            f.source = f.portrait.copy(rotation = 1, width = 1920, height = 1080)
            f.event(1920, 1080)
            assertEquals(1, f.timeouts)
            assertEquals(f.source, f.reconciler.claim())
            assertEquals(1920 to 1080, f.callbackSizes.last())
            f.scheduler.advanceTo(at + 1000)
            assertFalse(f.scheduler.jobs.any { !it.cancelled })
            assertTrue(f.failures.isEmpty())
        }
    }

    @Test fun eventDuringRecoveryBackoffSupersedesOldRetryAndCloseCancelsRecovery() {
        val f = Fixture()
        f.readFailure = DisplayRotationChangingException()
        f.event()
        f.scheduler.advanceTo(10_000)
        val oldRetry = f.scheduler.jobs.single().action
        f.readFailure = null
        f.source = f.portrait.copy(rotation = 2)
        f.event()
        val reads = f.reads
        oldRetry()
        assertEquals(reads, f.reads)
        assertEquals(f.source, f.reconciler.claim())
        f.scheduler.advanceTo(11_000)
        assertTrue(f.failures.isEmpty())
        assertEquals(1, f.timeouts)

        val closed = Fixture()
        closed.readFailure = DisplayRotationChangingException()
        closed.event()
        closed.scheduler.advanceTo(10_000)
        closed.reconciler.close()
        closed.scheduler.advanceTo(100_000)
        assertEquals(100, closed.reads)
        assertTrue(closed.failures.isEmpty())
    }

    @Test fun acceptedEventAtRecoveryDeadlineSupersedesTerminalFailureBeforeItsAtomicClaim() {
        val f = Fixture()
        f.readFailure = DisplayRotationChangingException()
        f.event()
        f.scheduler.advanceTo(20_900)
        f.duringTimeout = {
            if (f.timeouts == 2) {
                f.duringCurrent = {
                    f.readFailure = null
                    f.source = f.portrait.copy(rotation = 2)
                    f.reconciler.event()
                }
            }
        }
        f.scheduler.advanceTo(21_000)
        assertEquals(f.source, f.reconciler.claim())
        assertTrue(f.failures.isEmpty())
        f.scheduler.advanceTo(22_000)
        assertFalse(f.scheduler.jobs.any { !it.cancelled })
    }

    @Test fun readAndSchedulingFailuresAreSurfacedAndDoNotKeepChecking() {
        val f = Fixture()
        f.readFailure = IOException("display unavailable")
        f.event()
        assertSame(f.readFailure, f.failures.single())
        f.scheduler.advanceTo(20_000)
        assertEquals(1, f.reads)
        assertTrue(f.scheduler.jobs.isEmpty())

        val rejected = IOException("scheduler unavailable")
        val failures = mutableListOf<Exception>()
        val reconciler = SourceRotationReconciler(
            current = { true }, read = { throw AssertionError("Must not read") },
            published = { _, _, _ -> fail("Must not publish") }, failed = { failures += it },
            timedOut = { fail("Must not time out") },
            scheduler = object : SourceRotationReconciler.Scheduler {
                override fun schedule(delayMillis: Long, action: () -> Unit): Closeable = throw rejected
                override fun close() = Unit
            }
        )
        reconciler.event()
        assertSame(rejected, failures.single())
        reconciler.close()
    }
}
