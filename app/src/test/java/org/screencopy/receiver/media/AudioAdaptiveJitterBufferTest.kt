package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AudioPtsArrivalJitterEstimator.ObservationResult

class AudioAdaptiveJitterBufferTest {
    private val rate = 48_000

    @Test fun regulationLogDistinguishesUnavailableAndMeasuredZeroJitter() {
        val fifo = AudioRegulator(rate, 2)
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=false"))
        fifo.observeArrival(1_000_000_000, 1_000_000)
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=false"))
        fifo.observeArrival(1_020_000_000, 1_020_000)
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=true"))
        fifo.clear()
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=false"))
    }

    @Test fun jitterIsUnavailableUntilAValidPairAndAfterItsRecentWindowExpires() {
        val estimator = AudioPtsArrivalJitterEstimator()
        assertFalse(estimator.diagnostic().available)
        assertEquals(ObservationResult.BASELINE, estimator.observe(1_000_000_000, 1_000_000))
        assertFalse(estimator.diagnostic().available)
        assertEquals(ObservationResult.SAMPLE, estimator.observe(1_020_000_000, 1_020_000))
        assertTrue(estimator.diagnostic().available)
        assertEquals(0L, estimator.diagnostic().jitterUs)
        estimator.ageOut(3_020_000_000)
        assertTrue(estimator.diagnostic().available)
        estimator.ageOut(3_020_000_001)
        assertFalse(estimator.diagnostic().available)
        assertEquals(1, estimator.diagnostic().samples)
        assertEquals(ObservationResult.DISCONTINUITY, estimator.observe(3_040_000_000, 1_020_000))
        assertFalse(estimator.diagnostic().available)
        assertEquals(ObservationResult.BASELINE, estimator.observe(3_060_000_000, 2_000_000))
        assertFalse(estimator.diagnostic().available)
        assertEquals(ObservationResult.SAMPLE, estimator.observe(3_080_000_000, 2_020_000))
        assertTrue(estimator.diagnostic().available)
        assertEquals(0L, estimator.diagnostic().jitterUs)
    }

    @Test fun validOpusReorderingPreservesJitterAndStressAndRebasesTheNextPair() {
        val controller = AudioAdaptiveBufferController(rate, allowPtsReordering = true)
        controller.observeArrival(1_000_000_000, 1_000_000)
        repeat(3) { index ->
            controller.observeArrival(1_000_000_000 + (index + 1) * 220_000_000L,
                1_000_000 + (index + 1) * 20_000L)
        }
        controller.evidence(1_660_000_000, stress = true)
        controller.evidence(2_160_000_000, stress = true)
        val before = controller.diagnostic()
        assertTrue(before.arrival.available)
        assertTrue(before.arrival.jitterUs > 0)
        assertEquals(2, before.stressEpisodes)
        controller.observeArrival(2_170_000_000, 1_040_000)
        controller.observeArrival(2_180_000_000, 1_040_000)
        controller.observeArrival(2_190_000_000, 700_000)
        assertEquals(before, controller.diagnostic())
        controller.observeArrival(2_210_000_000, 720_000)
        assertEquals(4, controller.diagnostic().arrival.samples)
        assertEquals(0, controller.diagnostic().arrival.ignored)
        assertTrue(controller.diagnostic().arrival.available)
        controller.observeArrival(2_410_000_000, 740_000)
        controller.observeArrival(2_610_000_000, 760_000)
        controller.evidence(2_660_000_000, stress = true)
        assertEquals(3, controller.diagnostic().stressEpisodes)
        assertEquals(75, controller.diagnostic().targetMs)
        controller.observeArrival(2_600_000_000, 780_000)
        assertEquals(0, controller.diagnostic().stressEpisodes)
        assertFalse(controller.diagnostic().arrival.available)
        assertEquals(1, controller.diagnostic().arrival.ignored)
    }

    @Test fun estimatorUsesMonotonicArrivalAndPtsAndIgnoresInvalidGaps() {
        val estimator = AudioPtsArrivalJitterEstimator()
        estimator.observe(1_000_000_000, 1_000_000)
        assertEquals(ObservationResult.SAMPLE, estimator.observe(1_070_000_000, 1_020_000))
        assertEquals(25_000, estimator.diagnostic().jitterUs)
        assertEquals(ObservationResult.DISCONTINUITY, estimator.observe(1_060_000_000, 1_040_000))
        assertEquals(ObservationResult.BASELINE, estimator.observe(11_000_000_000, 1_030_000))
        assertEquals(ObservationResult.DISCONTINUITY, estimator.observe(11_000_000_000, 1_900_000))
        assertEquals(ObservationResult.BASELINE, estimator.observe(1_150_000_000, 1_050_000))
        assertEquals(ObservationResult.SAMPLE, estimator.observe(1_175_000_000, 1_070_000))
        val diagnostic = estimator.diagnostic()
        assertEquals(2, diagnostic.samples)
        assertEquals(2, diagnostic.ignored)
    }

    @Test fun invalidTimelineSamplesDiscardRecentJitterBeforeRebaselining() {
        val invalidSamples = listOf(
            -1L to 1_080_000L,
            1_680_000_000L to -1L,
            1_660_000_000L to 1_080_000L,
            1_650_000_000L to 1_080_000L,
            1_680_000_000L to 1_060_000L,
            1_680_000_000L to 1_040_000L,
            1_680_000_000L to 1_560_001L,
            3_660_001_000L to 1_080_000L
        )
        for ((arrival, pts) in invalidSamples) {
            val estimator = AudioPtsArrivalJitterEstimator()
            estimator.observe(1_000_000_000, 1_000_000)
            repeat(3) { index ->
                estimator.observe(1_000_000_000 + (index + 1) * 220_000_000L,
                    1_000_000 + (index + 1) * 20_000L)
            }
            assertNotNull(estimator.correlatedJitterUs(1_660_000_000))
            assertEquals(ObservationResult.DISCONTINUITY, estimator.observe(arrival, pts))
            assertEquals(0L, estimator.diagnostic().jitterUs)
            assertEquals(0L, estimator.diagnostic().peakUs)
            assertNull(estimator.correlatedJitterUs(1_700_000_000))
            assertEquals(3, estimator.diagnostic().samples)
            assertEquals(1, estimator.diagnostic().ignored)
            assertEquals(ObservationResult.BASELINE, estimator.observe(4_000_000_000, 2_000_000))
            assertEquals(ObservationResult.SAMPLE, estimator.observe(4_020_000_000, 2_020_000))
            assertEquals(0L, estimator.diagnostic().jitterUs)
        }
    }

    @Test fun validBaselinePreservesStressFromTheNewTimeline() {
        val controller = AudioAdaptiveBufferController(rate)
        controller.observeArrival(1_000_000_000, 1_000_000)
        controller.evidence(1_010_000_000, stress = true)
        controller.observeArrival(1_020_000_000, -1)
        assertEquals(0, controller.diagnostic().stressEpisodes)
        controller.evidence(1_030_000_000, stress = true)
        controller.observeArrival(1_040_000_000, 2_000_000)
        assertEquals(1, controller.diagnostic().stressEpisodes)
        controller.evidence(1_050_000_000, stress = true)
        assertEquals("The new timeline keeps its own episode debounce", 1,
            controller.diagnostic().stressEpisodes)
    }

    @Test fun timelineDiscontinuityRequiresFreshJitterAndFreshStressEpisodes() {
        val controller = AudioAdaptiveBufferController(rate)
        controller.observeArrival(1_000_000_000, 1_000_000)
        repeat(3) { index ->
            controller.observeArrival(1_000_000_000 + (index + 1) * 220_000_000L,
                1_000_000 + (index + 1) * 20_000L)
        }
        controller.evidence(1_660_000_000, stress = true)
        controller.evidence(2_160_000_000, stress = true)
        assertEquals(2, controller.diagnostic().stressEpisodes)
        controller.observeArrival(2_170_000_000, 1_040_000)
        assertEquals(0, controller.diagnostic().stressEpisodes)
        assertEquals(0L, controller.diagnostic().arrival.jitterUs)
        controller.observeArrival(2_180_000_000, 2_000_000)
        repeat(3) { index ->
            controller.observeArrival(2_180_000_000 + (index + 1) * 220_000_000L,
                2_000_000 + (index + 1) * 20_000L)
        }
        controller.evidence(2_840_000_000, stress = true)
        assertEquals(50, controller.diagnostic().targetMs)
        assertEquals(1, controller.diagnostic().stressEpisodes)
        controller.evidence(3_340_000_000, stress = true)
        assertEquals(50, controller.diagnostic().targetMs)
        controller.observeArrival(3_440_000_000, 2_080_000)
        controller.evidence(3_840_000_000, stress = true)
        assertEquals(75, controller.diagnostic().targetMs)
    }

    @Test fun overlappingStressEpisodesUseTheLatestTwoSecondWindow() {
        val controller = AudioAdaptiveBufferController(rate)
        controller.observeArrival(0, 0)
        controller.evidence(0, stress = true)
        for (index in 1..4) {
            controller.observeArrival(index * 600_000_000L, index * 20_000L)
            if (index == 1) controller.evidence(1_100_000_000, stress = true)
        }
        controller.evidence(2_200_000_000, stress = true)
        assertEquals(50, controller.diagnostic().targetMs)
        controller.evidence(2_400_000_000, stress = true)
        assertEquals(50, controller.diagnostic().targetMs)
        controller.observeArrival(2_700_000_000, 100_000)
        controller.evidence(2_700_000_000, stress = true)
        assertEquals(75, controller.diagnostic().targetMs)
        assertEquals(3, controller.diagnostic().stressEpisodes)
        controller.evidence(2_700_000_000, stress = true)
        assertEquals(75, controller.diagnostic().targetMs)
    }

    @Test fun stressWindowAgesOutWithoutResettingOverlappingEvidence() {
        val controller = AudioAdaptiveBufferController(rate)
        controller.observeArrival(0, 0)
        controller.evidence(0, stress = true)
        controller.observeArrival(300_000_000, 10_000)
        controller.observeArrival(600_000_000, 20_000)
        controller.evidence(600_000_000, stress = true)
        controller.observeArrival(900_000_000, 30_000)
        controller.observeArrival(1_200_000_000, 40_000)
        controller.evidence(1_200_000_000, stress = true)
        assertEquals(75, controller.diagnostic().targetMs)
        controller.observeArrival(1_800_000_000, 60_000)
        controller.evidence(1_800_000_000, stress = true)
        assertEquals(100, controller.diagnostic().targetMs)
        controller.evidence(4_000_000_000, stress = false)
        assertEquals(0, controller.diagnostic().stressEpisodes)
    }

    @Test fun localStallsDoNotReuseHistoricalJitterAndRecentEvidenceIsBounded() {
        val controller = AudioAdaptiveBufferController(rate)
        controller.observeArrival(1_000_000_000, 1_000_000)
        repeat(4) { index ->
            controller.observeArrival(1_000_000_000 + (index + 1) * 220_000_000L,
                1_000_000 + (index + 1) * 20_000L)
        }
        repeat(3) { episode ->
            controller.evidence(4_000_000_000L + episode * 600_000_000L, stress = true)
        }
        assertEquals(50, controller.diagnostic().targetMs)
        assertEquals(0, controller.diagnostic().arrival.peakUs)

        var arrival = 4_000_000_000L
        var pts = 2_000_000L
        controller.observeArrival(arrival, pts)
        repeat(16) { episode ->
            arrival += 600_000_000
            pts += 20_000
            controller.observeArrival(arrival, pts)
            controller.evidence(arrival + 1_000_000, stress = true)
        }
        assertEquals(150, controller.diagnostic().targetMs)
        assertEquals(10800, controller.limitFrames)
        assertTrue(controller.limitFrames in controller.targetFrames + 1..rate * 230 / 1000)

        repeat(240) {
            controller.observeArrival(arrival, pts)
            arrival += 20_000_000
            pts += 20_000
        }
        repeat(2) { controller.evidence(arrival + (it + 1) * 16_000_000_000L, stress = false) }
        assertEquals(100, controller.diagnostic().targetMs)
    }

    @Test fun adaptiveOverflowKeepsNewestFramesAtItsDynamicLimit() {
        val fifo = adaptiveRegulatorAtMaximum()
        fifo.startAfterPreroll()
        fifo.offer(ShortArray(12_000 * 2) { (it / 2).toShort() },
            TrimmedAudio(0, 12_000, 1_000_000), sourceUnits = 12_000 * 500_000L,
            originalStartUnits = 48_000_000_000L)
        assertEquals(fifo.diagnostic().limitFrames, fifo.bufferedFrames)
        assertEquals(1200L, fifo.diagnostic().droppedFrames)
        val first = checkNotNull(fifo.peek(37))
        assertEquals(1200.toShort(), first.samples[first.offset])
        assertEquals(1_012_500L, first.ptsUs)
        assertEquals(18_500_000L, fifo.sourceUnits(37))
        assertEquals(48_600_000_000L, fifo.originalSourceStartUnits())
        fifo.consumed(fifo.bufferedFrames)
        assertEquals(0, fifo.bufferedFrames)
    }

    @Test fun bufferedPcmDuringRefillStallsIsNotNetworkStarvation() {
        val fifo = AudioRegulator(rate, 2)
        fifo.startAfterPreroll()
        fifo.offer(ShortArray(960 * 2), TrimmedAudio(0, 960, 1_000_000))
        fifo.observeArrival(1_000_000_000, 1_000_000)
        repeat(5) { index ->
            val now = 1_000_000_000 + (index + 1) * 600_000_000L
            fifo.observeArrival(now, 1_000_000 + (index + 1) * 20_000L)
            fifo.observeRefill(now, 0, fifo.bufferedFrames, q1Busy = true)
            fifo.observeUnderrun(now)
        }
        assertTrue(fifo.diagnostic().arrivalJitterUs > 0)
        assertEquals(2400, fifo.targetFrames)
        assertEquals(0, fifo.diagnostic().stressEpisodes)
    }

    @Test fun audioRegulatorsHaveIndependentAdaptiveTargetsAndNoCrossTrackState() {
        val audio = adaptiveRegulatorAtMaximum()
        val independentTrack = AudioRegulator(rate, 2)
        assertEquals(rate * 150 / 1000, audio.targetFrames)
        assertEquals(rate * 50 / 1000, independentTrack.targetFrames)
    }

    @Test fun clearResetsAverageAfterAdaptiveTarget() {
        val fifo = adaptiveRegulatorAtMaximum()
        fifo.startAfterPreroll()
        fifo.insertedSilence(rate / 10, 20_000_000_000)
        fifo.clear()
        assertEquals(rate * 50 / 1000, fifo.targetFrames)
        assertEquals(rate * 50.0 / 1000, fifo.diagnostic().averageFrames, 0.0)
    }

    @Test fun timelineResetClearsOldStressButPreservesTargetDecayHysteresis() {
        var latestChange = Long.MIN_VALUE
        val fifo = adaptiveRegulatorAtMaximum { latestChange = it }
        assertTrue(latestChange > 0)
        fifo.observeArrival(10_000_000_000, -1)
        fifo.observeArrival(10_020_000_000, 2_000_000)
        assertEquals(7200, fifo.targetFrames)
        fifo.observeRefill(latestChange + 15_000_000_000 - 1, 480, 3600, q1Busy = false)
        assertEquals("The learned target retains its change-time hysteresis", 7200, fifo.targetFrames)
        fifo.observeRefill(latestChange + 15_000_000_000, 480, 3600, q1Busy = false)
        assertEquals("Incompatible old stress must not postpone healthy decay", 6000, fifo.targetFrames)
    }

    private fun adaptiveRegulatorAtMaximum(onTargetChange: (Long) -> Unit = {}): AudioRegulator {
        val fifo = AudioRegulator(rate, 2)
        var arrival = 0L
        var pts = 0L
        fifo.observeArrival(arrival, pts)
        repeat(16) {
            arrival += 600_000_000L
            pts += 20_000
            val before = fifo.targetFrames
            fifo.observeArrival(arrival, pts)
            fifo.insertedSilence(240, arrival)
            fifo.observeUnderrun(arrival)
            fifo.observeRefill(arrival + 1_000_000, 0, 0, q1Busy = true)
            if (fifo.targetFrames != before) onTargetChange(arrival)
        }
        assertEquals(rate * 150 / 1000, fifo.targetFrames)
        return fifo
    }
}
