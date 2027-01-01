package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class PlaybackClockTest {
    @Test fun audioClockUsesItsOwnMonotonicAnchorAndNeverNeedsVideo() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get) {}
        assertNull(clock.currentUs())

        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(100_000)
        assertEquals(1_000_000L, clock.currentUs())
        now.addAndGet(25_000_000)
        clock.observeAudio(source, 25_000, now.get())
        assertEquals(1_025_000L, clock.currentUs())
        assertEquals(1_025_000L, clock.cachedPlayedAudioObservation()?.ptsUs)
        assertNull(clock.cachedPlayedAudioCoverage(source))
    }

    @Test fun audioRecoveryAndDetachPreserveOnlyTheAudioTimeline() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get) {}
        val first = clock.anchorObservedAudio(2_000_000, 48_000)
        clock.audioWritten(200_000)
        now.addAndGet(30_000_000)
        clock.observeAudio(first, 30_000, now.get())
        val beforeRecovery = checkNotNull(clock.currentUs())

        clock.beginAudioRecovery()
        clock.detachObservedAudio(first)
        assertEquals(beforeRecovery, clock.currentUs())
        now.addAndGet(10_000_000)
        assertEquals(beforeRecovery + 10_000, clock.currentUs())

        clock.endAudioRecovery()
        val resumed = clock.anchorObservedAudio(beforeRecovery + 10_000, 48_000)
        clock.audioWritten(40_000)
        now.addAndGet(5_000_000)
        clock.observeAudio(resumed, 5_000, now.get())
        assertEquals(beforeRecovery + 15_000, clock.currentUs())
        clock.detachObservedAudio(first)
        assertNotNull(clock.currentUs())
        assertNotNull(resumed)
    }

    @Test fun proofOnlyRecoveryRechecksDeadlineAtReadyAdmission() {
        val startedAt = 1_000_000_000L
        val deadline = startedAt + 10_000_000_000L
        for (crossesDeadline in listOf(false, true)) {
            val now = AtomicLong(startedAt)
            val clock = PlaybackClock(now::get) {}
            val retiring = clock.anchorObservedAudio(1_000_000, 48_000)
            clock.submittedStretchedAudio(retiring)
            clock.beginAudioRecovery()
            clock.detachObservedAudio(retiring)
            val readyAt = deadline - 1
            now.set(readyAt)
            val packetPts = checkNotNull(clock.currentUs())
            val admission = {
                clock.awaitAudioStartObserved(packetPts, observed = { decision ->
                    if (crossesDeadline && decision.delayUs == 0L) now.set(deadline)
                }, waitForFuture = false, startedAtNs = startedAt,
                    enforceRecoveryDeadline = clock.recoveryRequiresExactCoverage()) { true }
            }
            if (crossesDeadline) {
                val failure = assertThrows(PlaybackException::class.java) { admission() }
                assertTrue(checkNotNull(failure.message).contains("no usable source audio"))
            } else assertEquals(PlaybackClock.AudioStartResult.READY, admission())
        }
    }

    @Test fun audioStartDelayRemainsBoundedByItsPresentationTimeline() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get) {}
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(240_000)
        assertEquals(0L, clock.audioStartDelayUs(1_000_000))
        now.addAndGet(20_000_000)
        clock.observeAudio(source, 20_000, now.get())
        assertEquals(1_020_000L, clock.currentUs())
        clock.detachObservedAudio(source)
        assertEquals(1_020_000L, clock.currentUs())
    }
}
