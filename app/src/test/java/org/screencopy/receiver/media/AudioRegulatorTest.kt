package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class AudioRegulatorTest {
    @Test fun qualifiedFrameInUnmappableSourceSpanInvalidatesButMissingTimestampDoesNot() {
        val timeline = AudioPresentationTimeline(48000, trackPlayedSource = true)
        timeline.write(true, 2, 480, originalSourceStartUnits = 48_000_000_000L) { 960 }
        // Resampler output spanning more than one input can be real PCM without a single original anchor.
        timeline.write(true, 2, 480, originalSourceStartUnits = null) { 960 }
        val now = 1_000_000_000L
        val timing = AudioOutputTiming(48000, 5760, 960, 481, 481, 0, AudioClockSource.TIMESTAMP,
            timestampAtNs = now, qualifiedTimestampFrames = 481)
        val boundary = timeline.observeSource(timing.copy(qualifiedTimestampFrames = 480), now)
        assertEquals(PlayedSourcePoint(1_010_000, now), boundary.point)
        val unmapped = timeline.observeSource(timing, now)
        assertNull(unmapped.point)
        assertTrue(unmapped.unmapped)
        assertFalse(timeline.observeSource(timing.copy(qualifiedTimestampFrames = null), now).unmapped)
    }

    private val rate = 48000
    @Test fun pcmPeakTracksRealOffersAndRollsOverWithCurrentOccupancy() {
        var epoch = 1L
        val fifo = AudioRegulator(rate, 2, statisticsEpoch = { epoch })
        fun sample() = fifo.pcmBufferPeak.sample(epoch)
        packet(fifo, 2400)
        assertEquals(PcmBufferPeak.Window(1, 2400, 2400), sample())
        packet(fifo, 960)
        fifo.consumed(1920)
        assertEquals(PcmBufferPeak.Window(1, 1440, 3360), sample())
        fifo.consumed(960)
        assertEquals(PcmBufferPeak.Window(1, 480, 1440), sample())
        assertEquals(PcmBufferPeak.Window(1, 480, 480), sample())

        epoch = 0
        packet(fifo, 960)
        fifo.consumed(960)
        epoch = 3
        fifo.consumed(240)
        assertEquals(PcmBufferPeak.Window(3, 240, 480), sample())
        fifo.clear()
        assertEquals(PcmBufferPeak.Window(3, 0, 0), sample())
        val replacement = AudioRegulator(rate, 2, statisticsEpoch = { epoch })
        assertEquals(PcmBufferPeak.Window(3, 0, 0), replacement.pcmBufferPeak.sample(epoch))
    }

    @Test fun pcmPeakIncludesIncreaseEvenWhenImmediatelyTrimmed() {
        val fifo = AudioRegulator(rate, 2, statisticsEpoch = { 1L })
        packet(fifo, 960)
        packet(fifo, 4800)
        assertEquals(2880, fifo.bufferedFrames)
        assertEquals(PcmBufferPeak.Window(1, 2880, 5760), fifo.pcmBufferPeak.sample(1))
    }

    @Test fun preservedRecoveryOutputIsOrderedAndHasAHardConvertedFrameBound() {
        val fifo = AudioRegulator(rate, 2)
        val batchBound = maxConvertedPcmFrames(rate)
        fifo.offer(ShortArray(2399 * 2) { 1 }, TrimmedAudio(0, 2399, 0), preserve = true)
        fifo.offer(ShortArray(batchBound * 2) { 2 }, TrimmedAudio(0, batchBound, 50_000), preserve = true)
        assertEquals(2399 + batchBound, fifo.bufferedFrames)
        assertEquals(0L, fifo.diagnostic().droppedFrames)
        assertThrows(IllegalStateException::class.java) {
            fifo.offer(ShortArray(4), TrimmedAudio(0, 2, 200_000), preserve = true)
        }
        assertEquals(2399 + batchBound, fifo.bufferedFrames)
        assertEquals(1.toShort(), checkNotNull(fifo.peek(2399)).samples[0])
        fifo.consumed(2399)
        assertEquals(2.toShort(), checkNotNull(fifo.peek(batchBound)).samples[0])
        fifo.consumed(batchBound)
        assertEquals(0, fifo.bufferedFrames)
    }

    private fun packet(fifo: AudioRegulator, frames: Int, pts: Long = 0): AudioCompensation? {
        fifo.offer(ShortArray(frames * 2) { 7 }, TrimmedAudio(0, frames, pts), observe = false)
        return fifo.converted(frames, frames)
    }

    @Test fun fiftyMsTargetAndStartupOverflowKeepNewestDecodedSamplesAndPts() {
        val fifo = AudioRegulator(rate, 2)
        packet(fifo, 960, 1_000_000)
        assertNull(fifo.peek(240))
        packet(fifo, 4800, 1_020_000)
        assertTrue(fifo.started)
        assertEquals(2880, fifo.bufferedFrames)
        val first = checkNotNull(fifo.peek(240))
        assertEquals(1_060_000L, first.ptsUs)
        assertEquals(2880L, fifo.diagnostic().droppedFrames)
    }

    @Test fun recurring200To250msGapsRecoverWithin115msWithoutDiscardOnUnderrun() {
        for (gapMs in listOf(200, 219, 225, 250)) {
            val fifo = AudioRegulator(rate, 2)
            packet(fifo, 2400)
            repeat(20) { cycle ->
                while (fifo.bufferedFrames > 0) fifo.consumed(minOf(240, fifo.bufferedFrames))
                val previousDrops = fifo.diagnostic().droppedFrames
                repeat(gapMs / 5) {
                    fifo.insertedSilence(240)
                }
                assertEquals("Underrun is not an instruction to discard delayed audio", previousDrops, fifo.diagnostic().droppedFrames)
                repeat((gapMs + 19) / 20) { index ->
                    packet(fifo, 960, (cycle * 300_000L) + index * 20_000)
                    assertTrue(fifo.bufferedFrames <= 5520)
                }
                repeat(20) {
                    fifo.consumed(minOf(240, fifo.bufferedFrames))
                    packet(fifo, 240)?.let {
                        assertTrue(kotlin.math.abs(it.samples) <= rate * 4 / 50)
                    }
                }
                assertTrue(fifo.bufferedFrames <= 5520)
            }
            val result = fifo.diagnostic()
            assertTrue(result.recoveries >= 20)
            assertTrue(result.silenceFrames >= rate * gapMs / 1000L * 19)
            assertTrue(result.droppedFrames > 0)
            fifo.clear()
            assertEquals(0, fifo.bufferedFrames)
        }
    }

    @Test fun smoothedFourSecondCompensationIsBoundedAndNeverAcceleratesBelowTarget() {
        val fifo = AudioRegulator(rate, 2)
        packet(fifo, 2400)
        fifo.insertedSilence(48000)
        var correction: AudioCompensation? = null
        repeat(50) {
            fifo.consumed(960)
            packet(fifo, 960)?.let { correction = it }
        }
        assertEquals(AudioCompensation(-3840, 192000), correction)
        fifo.consumed(2160)
        repeat(50) { fifo.converted(960, 960)?.let { correction = it } }
        assertEquals(AudioCompensation(0, 0), correction)
        assertEquals(240, fifo.bufferedFrames)
    }

    @Test fun compensationUsesDecodedOccupancyNotCaptureTimestampPhase() {
        val first = AudioRegulator(rate, 2)
        val second = AudioRegulator(rate, 2)
        packet(first, 2400, 1_000_000)
        packet(second, 2400, 2_000_000)
        repeat(100) {
            first.consumed(240); second.consumed(240)
            assertEquals(packet(first, 240, 1_000_000 + it * 5000L),
                packet(second, 240, 2_000_000 - it * 1000L))
        }
    }

    @Test fun occupancyAverageFollowsDecodedProductionNotEmptyOutputPolling() {
        val fifo = AudioRegulator(rate, 2)
        packet(fifo, 2400)
        fifo.consumed(2400)
        val before = fifo.diagnostic().averageFrames
        repeat(200) { fifo.diagnostic() }
        assertEquals("Consumer polling must not repeatedly bias the average toward empty",
            before, fifo.diagnostic().averageFrames, 0.0)
        packet(fifo, 960)
        assertEquals(before + (960 - before) / 128, fifo.diagnostic().averageFrames, 0.0)
    }

    @Test fun insertedSilenceNeverAdvancesPresentedSourceSamples() {
        val timeline = AudioPresentationTimeline(rate)
        timeline.submitted(480, true)
        timeline.submitted(10560, false)
        timeline.submitted(480, true)
        assertEquals(10_000L, timeline.presentedUs(480))
        assertEquals(10_000L, timeline.presentedUs(480 + 5000))
        assertEquals(10_000L, timeline.presentedUs(11040))
        assertEquals(20_000L, timeline.presentedUs(11520))
        timeline.clear()
    }

    @Test fun playedSourceUsesNativeFrameRatherThanExtrapolatedHeadAndIgnoresPadding() {
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        val nativeNs = 900_000_000L
        val source = 2_000_000L
        timeline.write(true, 2, 480, originalSourceStartUnits = source * rate) { 960 }
        timeline.write(false, 2, 480) { 960 }
        val timing = AudioOutputTiming(rate, 4000, 960, 960, 960, 0, AudioClockSource.TIMESTAMP,
            timestampAtNs = nativeNs, qualifiedTimestampFrames = 240)
        timeline.presentedUs(timing.presentedFrames)
        val observation = timeline.observeSource(timing, nativeNs)
        assertEquals(PlayedSourcePoint(source + 5_000, nativeNs), observation.point)
        assertEquals(AudioPresentationTimeline.Coverage(source * rate, (source + 5_000) * rate) to true,
            observation.coverage)
        timeline.disableDiscardMapping()
        val boundary = timeline.observeSource(timing.copy(qualifiedTimestampFrames = 480), nativeNs)
        assertEquals(PlayedSourcePoint(source + 10_000, nativeNs), boundary.point)
        assertFalse(boundary.unmapped)
        assertNull(boundary.coverage)
        val paddingTiming = timing.copy(qualifiedTimestampFrames = 481)
        val padding = timeline.observeSource(paddingTiming, nativeNs)
        assertNull(padding.point)
        assertTrue(padding.unmapped)
        assertFalse(timeline.observeSource(paddingTiming, nativeNs + 100_000_001).unmapped)
        assertFalse(timeline.observeSource(paddingTiming.copy(timestampAtNs = null), nativeNs).unmapped)
        assertFalse(timeline.observeSource(paddingTiming.copy(qualifiedTimestampFrames = null), nativeNs).unmapped)
    }

    @Test fun playedSourceRegionToleranceIsStrictlyLessThanOneMicrosecondInEitherDirection() {
        val now = 1_000_000_000L
        val start = 2_000_000L * rate
        for (difference in listOf(-rate.toLong(), 1L - rate, rate - 1L, rate.toLong())) {
            val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
            timeline.write(true, 2, 480, originalSourceStartUnits = start) { 960 }
            timeline.write(true, 2, 480, originalSourceStartUnits = start + 480_000_000L + difference) { 960 }
            fun region(frame: Long) = checkNotNull(timeline.observeSource(
                AudioOutputTiming(rate, 4000, 960, frame, frame, 0, AudioClockSource.TIMESTAMP,
                    timestampAtNs = now, qualifiedTimestampFrames = frame), now).point).region
            assertEquals("difference=$difference", difference > -rate && difference < rate, region(240) == region(720))
        }
    }

    @Test fun playedSourceRegionsFenceSkippedPaddingGapsAndTimelineReset() {
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        val now = 1_000_000_000L
        val source = 2_000_000L
        fun write(startUs: Long) =
            timeline.write(true, 2, 480, originalSourceStartUnits = startUs * rate) { 960 }
        fun point(frame: Long): PlayedSourcePoint = checkNotNull(timeline.observeSource(
            AudioOutputTiming(rate, 4000, 4000, frame, frame, 0, AudioClockSource.TIMESTAMP,
                timestampAtNs = now, qualifiedTimestampFrames = frame), now).point)
        write(source)
        write(source + 10_000)
        timeline.write(false, 2, 480) { 960 }
        write(source + 20_000)
        write(source + 40_000)
        val first = point(240)
        assertEquals(first.region, point(720).region)
        val afterPadding = point(1680)
        assertNotEquals(first.region, afterPadding.region)
        val afterGap = point(2160)
        assertNotEquals(afterPadding.region, afterGap.region)
        timeline.clear()
        write(source + 50_000)
        assertNotEquals(afterGap.region, point(240).region)
    }

    @Test fun sourceProofSurvivesDiscardMappingLossAndGapsButNotSilenceOrStaleTiming() {
        val timeline = AudioPresentationTimeline(rate)
        fun timing(frame: Long, source: AudioClockSource = AudioClockSource.TIMESTAMP,
                   qualified: Long? = frame, virtual: Boolean = false) =
            AudioOutputTiming(rate, 4000, 960, frame, frame, 0, source,
                qualifiedTimestampFrames = qualified, virtualDiscard = virtual)
        timeline.write(false, 2, 480) { 960 }
        timeline.disableDiscardMapping()
        timeline.write(true, 2, 480, originalSourceStartUnits = 2_000_000L * rate) { 960 }
        assertNull(timeline.discardCoverage(timing(960)))
        assertNull(timeline.presentedSourceProof(timing(480)))
        assertNull(timeline.presentedSourceProof(timing(481, AudioClockSource.HEAD_STALE, null)))
        assertNull(timeline.presentedSourceProof(timing(481, qualified = null)))
        assertNull(timeline.presentedSourceProof(timing(481, virtual = true)))
        assertNull(timeline.presentedSourceProof(timing(481).copy(timestampAgeUs = 100_001)))
        assertNull(timeline.presentedSourceProof(timing(481).copy(timestampAtNs = 1),
            observedAtNs = 100_000_002))
        assertEquals(2_000_000L, timeline.presentedSourceProof(timing(481)))
        assertNull(timeline.presentedSourceProof(timing(960)))
    }

    @Test fun permanentPlayedSourceDisqualificationDoesNotRebuildHistoryOrDiscardProof() {
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        val source = 2_000_000L
        val now = 1_000_000_000L
        fun timing(frame: Long) = AudioOutputTiming(rate, 4000, 960, frame, frame, 0,
            AudioClockSource.TIMESTAMP, timestampAtNs = now, qualifiedTimestampFrames = frame)
        timeline.write(true, 2, 480, originalSourceStartUnits = source * rate) { 960 }
        assertNotNull(timeline.observeSource(timing(480), now).point)

        timeline.discardCoverage(timing(480), disablePlayedSource = true)
        assertNull(timeline.observeSource(timing(480), now).point)
        timeline.write(true, 2, 480, originalSourceStartUnits = (source + 10_000) * rate) { 960 }

        val observation = timeline.observeSource(timing(960), now)
        assertNull(observation.point)
        assertEquals(AudioPresentationTimeline.Coverage(source * rate, (source + 20_000) * rate) to true,
            observation.coverage)
        assertEquals(source, timeline.presentedSourceProof(timing(960), now))
    }

    @Test fun laterSourceGapDoesNotPreventIndependentPresentedProof() {
        val timeline = AudioPresentationTimeline(rate)
        timeline.write(true, 2, 480, originalSourceStartUnits = 1_000_000L * rate) { 960 }
        timeline.disableDiscardMapping()
        timeline.write(true, 2, 480, originalSourceStartUnits = 3_000_000L * rate) { 960 }
        val timing = AudioOutputTiming(rate, 1000, 960, 960, 960, 0, AudioClockSource.TIMESTAMP,
            qualifiedTimestampFrames = 960)
        assertEquals(1_000_000L, timeline.presentedSourceProof(timing))
        assertNull(timeline.discardCoverage(timing))
    }
}
