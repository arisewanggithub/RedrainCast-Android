package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class VideoSchedulingTimelineTest {
    @Test fun outOfOrderAudioRecoveryTransitionsCannotRetireANewerEpoch() {
        val clock = PlaybackClock({ 1_000_000_000 }) {}
        val video = clock.videoTimeline(audioLed = true)
        val first = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(first, 0, 1_000_000_000)
        clock.beginAudioRecovery(4)
        clock.detachObservedAudio(first)
        val second = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.endAudioRecovery(4)
        clock.observeAudio(second, 0, 1_000_000_000)
        val current = video.schedule(1_000_000)
        clock.beginAudioRecovery(3)
        clock.endAudioRecovery(3)
        assertTrue(video.isCurrent(current.audioEpoch))
        clock.beginAudioRecovery(5)
        clock.endAudioRecovery(4)
        assertNull(video.schedule(1_000_000).positionUs)
    }

    @Test fun refreshClaimsAreCoalescedAndRetiredEpochsCannotClearNewLoss() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get) {}
        val video = clock.videoTimeline(audioLed = true)
        assertNull(video.claimRefresh())
        val first = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(first, 0, now.get())
        assertNull(video.claimRefresh())
        video.submitted(video.schedule(1_000_000).audioEpoch)
        clock.beginAudioRecovery()
        assertTrue(video.holdOutput())
        video.discardedWhileHeld()
        assertNull(video.claimRefresh())
        clock.detachObservedAudio(first)
        val second = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.endAudioRecovery()
        clock.observeAudio(second, 0, now.get())
        val stale = checkNotNull(video.claimRefresh())
        assertNull(video.claimRefresh())
        clock.beginAudioRecovery()
        clock.detachObservedAudio(second)
        val third = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.endAudioRecovery()
        clock.observeAudio(third, 0, now.get())
        video.finishRefresh(stale, requested = true)
        assertNull(video.claimRefresh())
        video.recoveryCompleted()
        now.addAndGet(100_000_000)
        val current = checkNotNull(video.claimRefresh())
        assertNotEquals(stale.epoch, current.epoch)
        video.finishRefresh(stale, requested = true)
        assertNull(video.claimRefresh())
        video.finishRefresh(current, requested = true)
        assertTrue(video.holdOutput())
        video.recoveryCompleted()
        assertFalse(video.holdOutput())
        assertNull(video.claimRefresh())
    }

    @Test fun initialAudioUnavailabilityOnlyRequestsRefreshAfterVideoWasDiscarded() {
        val clock = PlaybackClock({ 1_000_000_000 }) {}
        val video = clock.videoTimeline(audioLed = true)
        assertTrue(video.holdOutput())
        assertNull(video.claimRefresh())
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(source, 0, 1_000_000_000)
        assertFalse(video.holdOutput())
        assertNull(video.claimRefresh())

        val startup = PlaybackClock({ 1_000_000_000 }) {}
        val held = startup.videoTimeline(audioLed = true)
        assertTrue(held.holdOutput())
        held.discardedWhileHeld()
        val attached = startup.anchorObservedAudio(1_000_000, 48000)
        startup.audioWritten(100_000)
        startup.observeAudio(attached, 0, 1_000_000_000)
        val refresh = checkNotNull(held.claimRefresh())
        assertTrue(held.holdOutput())
        held.finishRefresh(refresh, requested = true)
        assertTrue(held.holdOutput())
        held.discardedWhileHeld()
        held.recoveryCompleted()
        assertFalse(held.holdOutput())
        assertNull(held.claimRefresh())
    }

    @Test fun discardedAheadPicturesCannotRepeatedlyResetBeforeRefreshedPictureIsSubmitted() {
        val clock = PlaybackClock({ 1_000_000_000 }) {}
        val video = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(source, 0, 1_000_000_000)
        video.refreshAfterDiscard()
        val claim = checkNotNull(video.claimRefresh())
        video.finishRefresh(claim, requested = true)
        video.refreshAfterDiscard()
        video.recoveryCompleted()
        video.refreshAfterDiscard()
        assertNull(video.claimRefresh())
        video.submitted(video.schedule(1_000_000).audioEpoch)
        video.refreshAfterDiscard()
        assertNotNull(video.claimRefresh())
    }

    @Test fun refreshTransitionsDoNotAcquireVideoSchedulingMonitor() {
        val clock = PlaybackClock({ 1_000_000_000 }) {}
        val video = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(source, 0, 1_000_000_000)
        video.refreshAfterDiscard()
        val claim = checkNotNull(video.claimRefresh())
        val pool = Executors.newSingleThreadExecutor()
        try {
            synchronized(video) {
                pool.submit {
                    video.finishRefresh(claim, requested = true)
                    video.recoveryCompleted()
                }.get(2, TimeUnit.SECONDS)
            }
            assertFalse(video.holdOutput())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun audioPredictionPreservesSourceSpansSilenceSlewAndValidity() {
        val now = AtomicLong()
        val clock = PlaybackClock(now::get) {}
        val video = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        val presentation = AudioPresentationTimeline(48000)
        presentation.write(true, 1, 960, sourceUnits = { it * 1_040_000L }) { 960 }
        presentation.submitted(480, false)
        presentation.submitted(960, true)
        clock.audioPacket(0, 1_000_000)
        clock.audioPacket(10_000, 1_011_000)
        clock.audioWritten(40_800)
        clock.observeAudio(source, presentation.presentedUs(0), now.get(),
            AudioOutputTiming(48000, 2400, 2400, 2400, 0, 0, AudioClockSource.TIMESTAMP, 0,
                timestampAtNs = 0, timestampEstimateFrames = 0),
            presentedSourceAtFrame = presentation.projection())

        now.set(20_000_000)
        assertEquals(1_021_016L, video.schedule(1_100_000).sourcePositionUs)
        now.set(25_000_000)
        assertEquals(1_021_016L, video.schedule(1_100_000).sourcePositionUs)
        now.set(40_000_000)
        assertEquals(1_031_216L, video.schedule(1_100_000).sourcePositionUs)
        assertEquals(0L, source.appliedOffsetUs())
        now.set(101_000_000)
        val expired = video.schedule(1_100_000)
        assertEquals(1_000_000L, expired.sourcePositionUs)
        assertEquals(1_031_216L, expired.positionUs)
    }

    @Test fun retirementAndReplacementFenceOldObservationsAndVideoHasItsOwnGuard() {
        val now = AtomicLong()
        val clock = PlaybackClock(now::get) {}
        val video = clock.videoTimeline(audioLed = true)
        assertNull(video.schedule(1_000_000).positionUs)
        val first = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(first, 20_000, now.get())
        val old = video.schedule(1_100_000)
        assertEquals(1_020_000L, old.positionUs)
        assertTrue(video.isCurrent(old.audioEpoch))
        clock.beginAudioRecovery()
        assertFalse(video.isCurrent(old.audioEpoch))
        assertNull(video.schedule(1_100_000).positionUs)
        clock.detachObservedAudio(first)
        val next = clock.anchorObservedAudio(1_020_000, 48000)
        clock.audioWritten(100_000)
        clock.endAudioRecovery()
        clock.observeAudio(first, 100_000, 1)
        assertNull(video.schedule(1_100_000).positionUs)
        clock.observeAudio(next, 0, now.get())
        val replacement = video.schedule(1_100_000)
        assertNotEquals(old.audioEpoch, replacement.audioEpoch)
        assertEquals(1_020_000L, replacement.positionUs)
        assertFalse(video.isCurrent(old.audioEpoch))
    }

    @Test fun predictionStopsAtConsumedFramesAndDoesNotInventExpiredProgress() {
        val now = AtomicLong()
        val clock = PlaybackClock(now::get) {}
        val video = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        val presentation = AudioPresentationTimeline(48000).apply { submitted(4800, true) }
        clock.audioWritten(100_000)
        clock.observeAudio(source, 0, 0,
            AudioOutputTiming(48000, 4800, 4800, 960, 0, 0, AudioClockSource.TIMESTAMP, 0,
                timestampAtNs = 0, timestampEstimateFrames = 0),
            presentedSourceAtFrame = presentation.projection())
        now.set(30_000_000)
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
        now.set(101_000_000)
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
        val laterReader = clock.videoTimeline(audioLed = true)
        assertEquals(1_000_000L, laterReader.schedule(1_100_000).positionUs)
    }

    @Test fun unqualifiedTimingAndOlderObservationDoNotRefreshPrediction() {
        val now = AtomicLong()
        val clock = PlaybackClock(now::get) {}
        val video = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        val presentation = AudioPresentationTimeline(48000).apply { submitted(4800, true) }
        clock.audioWritten(100_000)
        clock.observeAudio(source, 20_000, 10,
            AudioOutputTiming(48000, 4800, 4800, 4800, 960, null, AudioClockSource.HEAD_STALE, 10),
            presentedSourceAtFrame = presentation.projection())
        now.set(50_000_000)
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
        clock.observeAudio(source, 80_000, 9)
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
    }

    @Test fun independentVideoUsesItsOwnMonotonicTimeline() {
        val now = AtomicLong()
        val clock = PlaybackClock(now::get) {}
        val video = clock.videoTimeline(audioLed = false)
        video.anchorVideo(1_000_000)
        now.set(10_000_000)
        assertEquals(1_010_000L, video.schedule(1_100_000).positionUs)
        val audio = clock.anchorObservedAudio(2_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(audio, 100_000, now.get())
        now.set(20_000_000)
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
        clock.beginAudioRecovery()
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
        now.set(0)
        assertEquals(1_020_000L, video.schedule(1_100_000).positionUs)
    }

    @Test fun videoReadsDoNotAcquireTheAudioClockMonitor() {
        val clock = PlaybackClock({ 0L }) {}
        val video = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(source, 10_000, 0)
        val pool = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val holder = pool.submit {
                synchronized(clock) {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val result = video.schedule(1_100_000)
            assertEquals(1_010_000L, result.positionUs)
            assertTrue(video.isCurrent(result.audioEpoch))
            release.countDown()
            holder.get(2, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
