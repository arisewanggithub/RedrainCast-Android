package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class AudioAdaptiveJitterBufferTest {
    @Test fun copiedPcmChargeSurvivesPartialTrimAndConsumptionUntilTheFinalSpanOrClear() {
        val fifo = AudioRegulator(48_000, 1)
        fifo.startAfterPreroll()
        val samples = ShortArray(6000)
        val charge = AudioPcmCharge(samples.size * Short.SIZE_BYTES)
        fifo.stageBatch(samples, listOf(MappedPcm(0, 200, 0, 200_000_000, 0),
            MappedPcm(200, 5800, 4166, 5_800_000_000, 200_000_000)), active = false, charge = charge)
        fifo.finishRefill(0, active = false)
        assertEquals(480L, fifo.discardedFrames)
        assertTrue(charge.retained)
        fifo.consumed(5519)
        assertTrue(charge.retained)
        fifo.consumed(1)
        assertFalse(charge.retained)
        val next = AudioPcmCharge(200)
        fifo.stageBatch(ShortArray(100), listOf(MappedPcm(0, 100, 125_000, 100_000_000,
            6_000_000_000)), active = false, charge = next)
        assertTrue(next.retained)
        fifo.clear()
        assertFalse(next.retained)
    }

    private fun ceiling(rate: Int, ms: Int): Long {
        val target = rate.toLong() * ms / 1000
        return target + target / 10 + rate.toLong() * 60 / 1000
    }

    private fun reserve(rate: Int, ms: Int) = (rate.toLong() * ms + 999) / 1000

    private class Driver(val rate: Int) {
        val controller = AudioAdaptiveBufferController(rate)
        var now = 0L
        var head = 0L
        var submitted = rate.toLong()

        fun observation(active: Boolean = true, virtual: Boolean = false, at: Long? = now) {
            controller.observeHead(now, AudioOutputTiming(rate, rate, submitted, head, head,
                null, AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = at, virtualDiscard = virtual), active)
        }

        fun batch(q: Long = 0, output: Boolean = true, active: Boolean = true) =
            controller.acceptedBatch(now, active, q, output)

        fun tick(q: Long = 0, output: Boolean = true, advance: Boolean = true) {
            now += 100_000_000L
            submitted += 480
            if (advance) head += 480
            observation()
            batch(q, output)
        }

        fun start() {
            observation()
            batch(output = false)
            tick()
        }

        fun mature() { repeat(301) { tick(output = false) } }
    }

    @Test fun liveReserveDistinguishesRegularTwelveMillisecondPollsFromStalledPublication() {
        for (stalled in listOf(false, true)) {
            val d = Driver(48_000)
            fun poll(advanceFrames: Long) {
                d.now += 12_000_000
                d.head += advanceFrames
                d.observation()
            }
            fun hasReserve(queuedFrames: Long, acceptedFrames: Int): Boolean {
                val timing = AudioOutputTiming(d.rate, 960, d.head + queuedFrames, d.head, d.head,
                    null, AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = d.now)
                return AudioCatchUpPadding(timing, acceptedFrames, silenceEnd = 0)
                    .hasReserve(d.now, checkNotNull(d.controller.catchUpHeadMarginFrames()))
            }
            d.observation()
            poll(576)
            assertTrue(hasReserve(384, 576))
            poll(if (stalled) 0 else 576)
            assertEquals(!stalled, if (stalled) hasReserve(960, 0) else hasReserve(384, 576))
            poll(if (stalled) 1152 else 576)
            assertEquals(!stalled, hasReserve(384, 576))
            poll(576)
            assertTrue(hasReserve(384, 576))
        }
    }

    @Test fun nominalProgressCannotEraseHeadDebtAndPartialRepaymentKeepsTheReserveBlocked() {
        val d = Driver(48_000)
        fun poll(advanceFrames: Long) {
            d.now += 20_000_000
            d.head += advanceFrames
            d.observation()
        }
        fun assertReserve(margin: Long, qualified: Boolean) {
            assertEquals(margin, d.controller.catchUpHeadMarginFrames())
            val timing = AudioOutputTiming(d.rate, 1920, d.head + 1200, d.head, d.head,
                null, AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = d.now)
            assertEquals(qualified, AudioCatchUpPadding(timing, 0, 0).hasReserve(d.now, margin))
        }
        d.observation()
        poll(960)
        poll(0)
        repeat(2) {
            poll(960)
            assertReserve(960, qualified = false)
        }
        poll(1080)
        assertReserve(840, qualified = false)
        poll(959)
        assertReserve(840, qualified = false)
        poll(1800)
        assertReserve(840, qualified = false) // Debt is paid, but the burst still matters.
        poll(960)
        assertReserve(0, qualified = true)

        poll(0)
        assertReserve(960, qualified = false)
        d.observation(active = false)
        assertNull(d.controller.catchUpHeadMarginFrames())
        d.observation()
        poll(960)
        assertReserve(0, qualified = true)

        poll(0)
        d.submitted = d.head
        d.observation()
        assertEquals(0L, d.controller.catchUpHeadMarginFrames())
    }

    @Test fun aSlightlySlowButContinuouslyAdvancingHeadDoesNotAccumulateStallDebt() {
        val d = Driver(48_000)
        d.observation()
        repeat(36_000) { poll ->
            d.now += 20_000_000
            d.head += if (poll % 10 == 9) 959L else 960L
            d.submitted = d.head + 3921
            d.observation()
            assertTrue(d.controller.headProgressIsRecent(d.now))
            assertEquals(0L, d.controller.catchUpHeadMarginFrames())
        }
        val timing = AudioOutputTiming(d.rate, 3921, d.submitted, d.head, d.head, null,
            AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = d.now)
        assertTrue(AudioCatchUpPadding(timing, 0, 0)
            .hasReserve(d.now, checkNotNull(d.controller.catchUpHeadMarginFrames())))
    }

    @Test fun fractionalStallsFullyRepaidEachCycleDoNotAccumulateDebt() {
        val d = Driver(48_000)
        fun poll(elapsedNs: Long, advanced: Long) {
            d.now += elapsedNs
            d.head += advanced
            d.submitted = d.head + 3921
            d.observation()
        }
        d.observation()
        poll(20_000_000, 960)
        repeat(8_000) {
            poll(4_990_000, 0)
            assertEquals(240L, d.controller.catchUpHeadMarginFrames())
            poll(15_010_000, 960)
            assertEquals(240L, d.controller.catchUpHeadMarginFrames())
        }
        poll(20_000_000, 960)
        assertEquals(0L, d.controller.catchUpHeadMarginFrames())

        poll(4_995_000, 0) // 239.76 frames of debt.
        poll(15_010_000, 960) // Repays 239.52 frames, not 240.
        poll(20_000_000, 960) // Clears the burst allowance, not the 0.24-frame residual.
        assertEquals(1L, d.controller.catchUpHeadMarginFrames())
    }

    @Test fun exactPressureAndDecreaseBoundariesUseFrameRounding() {
        for (rate in listOf(44_100, 48_000, 96_000)) {
            val d = Driver(rate)
            d.start()
            d.batch(ceiling(rate, 50) - reserve(rate, 25))
            assertEquals(50, d.controller.diagnostic().targetMs)
            d.batch(ceiling(rate, 50) - reserve(rate, 25) + 1)
            assertEquals(50, d.controller.diagnostic().targetMs)
            d.now += 39_999_999
            d.observation()
            d.batch(ceiling(rate, 50) - reserve(rate, 25) + 1)
            assertEquals(50, d.controller.diagnostic().targetMs)
            d.now++
            d.observation()
            d.batch(ceiling(rate, 50) - reserve(rate, 25) + 1)
            assertEquals(100, d.controller.diagnostic().targetMs)
            d.mature()
            val candidateLimit = ceiling(rate, 75) - reserve(rate, 30)
            d.tick(candidateLimit + 1)
            assertEquals(100, d.controller.diagnostic().targetMs)
            d.tick(candidateLimit)
            assertEquals(75, d.controller.diagnostic().targetMs)
        }
    }

    @Test fun pressureRestoresMarginAndCapPressureRestartsCooldown() {
        val d = Driver(48_000)
        d.start()
        d.batch(7_200)
        assertEquals(200, d.controller.diagnostic().targetMs)
        d.batch(29_280)
        assertEquals(500, d.controller.diagnostic().targetMs)
        assertEquals(610, d.controller.diagnostic().limitMs)
        d.mature()
        d.tick(29_280 - reserve(d.rate, 25) + 1)
        assertEquals(500, d.controller.diagnostic().targetMs)
        d.tick(0)
        repeat(298) { d.tick(output = false) }
        d.tick(0)
        assertEquals(500, d.controller.diagnostic().targetMs)
        d.tick(0)
        assertEquals(400, d.controller.diagnostic().targetMs)
    }

    @Test fun highTargetDecreaseClampsAt150AndThenUses25MillisecondSteps() {
        val d = Driver(48_000)
        d.start()
        d.batch(7_200)
        assertEquals(200, d.controller.diagnostic().targetMs)
        d.mature()
        val floorLimit = ceiling(d.rate, 150) - reserve(d.rate, 30)
        d.tick(floorLimit + 1)
        assertEquals(175, d.controller.diagnostic().targetMs)
        d.tick(0)
        assertEquals(175, d.controller.diagnostic().targetMs)
        d.mature()
        d.tick(floorLimit)
        assertEquals(150, d.controller.diagnostic().targetMs)
        d.mature()
        d.tick(0)
        assertEquals(125, d.controller.diagnostic().targetMs)
    }

    @Test fun highTargetWaitsOrUsesLargestDecreaseWith30MillisecondsOfHeadroom() {
        val d = Driver(48_000)
        d.start()
        d.batch(29_280)
        d.mature()
        d.tick(ceiling(d.rate, 475) - reserve(d.rate, 30) + 1)
        assertEquals(500, d.controller.diagnostic().targetMs)
        val limit400 = ceiling(d.rate, 400) - reserve(d.rate, 30)
        d.tick(limit400 + 1)
        assertEquals(425, d.controller.diagnostic().targetMs)
    }

    @Test fun hardCeilingEqualityAndOverflowUseFrameDomainBoundaries() {
        for (rate in listOf(44_100, 48_000, 96_000)) {
            val d = Driver(rate)
            d.start()
            d.batch(ceiling(rate, 50))
            assertEquals(50, d.controller.diagnostic().targetMs)
            d.batch(ceiling(rate, 50) + 1)
            assertEquals(100, d.controller.diagnostic().targetMs)
        }
    }

    @Test fun conversionSamplesFifoBeforeRefillForCompensationAverage() {
        val fifo = AudioRegulator(48_000, 1)
        fifo.startAfterPreroll()
        fifo.stageBatch(ShortArray(5760), listOf(MappedPcm(0, 5760, 0, 5_760_000_000, 0)), false)
        fifo.converted(5760, 5760)
        fifo.consumed(3921)
        fifo.finishRefill(0, false)
        assertEquals(1839, fifo.bufferedFrames)
        assertEquals(2400.0 + (5760 - 2400) / 128.0, fifo.diagnostic().averageFrames, 0.0)
    }

    @Test fun frozenHeadStaleObservationAndVirtualOutputCannotAdapt() {
        val d = Driver(48_000)
        d.start()
        repeat(3) { d.tick(advance = false) }
        d.batch(8_000)
        assertEquals(50, d.controller.diagnostic().targetMs)
        d.now += 1
        d.observation(at = d.now - 100_000_001)
        d.batch(8_000)
        assertEquals(50, d.controller.diagnostic().targetMs)
        d.observation(virtual = true)
        d.batch(8_000)
        assertEquals(50, d.controller.diagnostic().targetMs)
        d.observation()
        d.tick(8_200)
        assertEquals(200, d.controller.diagnostic().targetMs)
    }

    @Test fun nativeProgressFreshnessIncludesTheExact250MillisecondBoundary() {
        for ((lastStepNs, expected) in listOf(50_000_000L to 100, 51_000_000L to 50)) {
            val d = Driver(48_000)
            d.start()
            d.tick(output = false, advance = false)
            d.tick(output = false, advance = false)
            d.now += lastStepNs
            d.observation()
            d.batch(6_000)
            assertEquals(expected, d.controller.diagnostic().targetMs)
        }
    }

    @Test fun resumedHeadCannotRestoreCooldownAfterProgressGraceExpired() {
        for ((lastStepNs, expected) in listOf(50_000_000L to 75, 100_000_000L to 100)) {
            val d = Driver(48_000)
            d.start()
            d.batch(6_000)
            repeat(299) { d.tick(output = false) }
            repeat(2) { d.tick(output = false, advance = false) }
            d.now += lastStepNs
            d.head += 480
            d.observation()
            d.batch(480)
            assertEquals(expected, d.controller.diagnostic().targetMs)
            if (expected == 100) {
                repeat(299) { d.tick(output = false) }
                d.tick(480)
                assertEquals(75, d.controller.diagnostic().targetMs)
            }
        }
    }

    @Test fun inactiveSourceExpiresBeforeZeroOutputRefresh() {
        val d = Driver(48_000)
        d.start()
        d.batch(6_000)
        assertEquals(100, d.controller.diagnostic().targetMs)
        d.mature()
        repeat(3) {
            d.now += 100_000_000
            d.head += 480
            d.observation()
        }
        d.batch(output = false)
        d.tick(0)
        assertEquals(100, d.controller.diagnostic().targetMs)
        d.mature()
        d.tick(0)
        assertEquals(75, d.controller.diagnostic().targetMs)
    }

    @Test fun sourceActivityGraceIncludesTheExact250MillisecondBoundary() {
        for ((lastStepNs, expected) in listOf(50_000_000L to 75, 51_000_000L to 100)) {
            val d = Driver(48_000)
            d.start()
            d.batch(6_000)
            d.mature()
            for (step in listOf(100_000_000L, 100_000_000L, lastStepNs)) {
                d.now += step
                d.head += 480
                d.observation()
            }
            d.batch()
            assertEquals(expected, d.controller.diagnostic().targetMs)
        }
    }

    @Test fun coarseProgressQualifiesButObservationGapAndHeadRegressionResetHistory() {
        val d = Driver(48_000)
        d.start()
        d.tick(advance = false)
        d.tick(advance = false)
        d.batch(6_000)
        assertEquals(100, d.controller.diagnostic().targetMs)
        d.now += 100_000_001
        d.head += 480
        d.observation()
        d.batch(8_000)
        assertEquals(100, d.controller.diagnostic().targetMs)
        d.observation()
        d.tick(8_200)
        assertEquals(200, d.controller.diagnostic().targetMs)
        d.mature()
        d.head--
        d.observation()
        d.batch(0)
        assertEquals(200, d.controller.diagnostic().targetMs)
        d.controller.clear()
        assertEquals(50, d.controller.diagnostic().targetMs)
    }

    @Test fun clippingAndInactivePlaybackInvalidateMatureCooldown() {
        val d = Driver(48_000)
        d.start()
        d.batch(6_000)
        d.mature()
        d.controller.clipped()
        d.tick()
        assertEquals(100, d.controller.diagnostic().targetMs)
        d.mature()
        d.observation(active = false)
        d.batch()
        assertEquals(100, d.controller.diagnostic().targetMs)
    }

    @Test fun jitterAndStressAreDiagnosticOnly() {
        val c = AudioAdaptiveBufferController(48_000, allowPtsReordering = true)
        c.observeArrival(0, 0)
        repeat(10) {
            val now = (it + 1) * 600_000_000L
            c.observeArrival(now, (it + 1) * 20_000L)
            c.evidence(now, true)
        }
        assertTrue(c.diagnostic().arrival.jitterUs > 0)
        assertTrue(c.diagnostic().stressEpisodes > 0)
        assertEquals(50, c.diagnostic().targetMs)
        c.observeArrival(6_010_000_000, 20_000)
        assertTrue(c.diagnostic().arrival.available)
    }

    @Test fun arrivalDiagnosticsAgeOutAndRebaselineAfterDiscontinuity() {
        val e = AudioPtsArrivalJitterEstimator()
        assertFalse(e.diagnostic().available)
        assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.BASELINE, e.observe(1_000_000_000, 1_000_000))
        assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.SAMPLE, e.observe(1_070_000_000, 1_020_000))
        assertEquals(25_000L, e.diagnostic().jitterUs)
        e.ageOut(3_070_000_001)
        assertFalse(e.diagnostic().available)
        assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.DISCONTINUITY, e.observe(3_080_000_000, 1_020_000))
        assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.BASELINE, e.observe(3_100_000_000, 2_000_000))
        assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.SAMPLE, e.observe(3_120_000_000, 2_020_000))
        assertEquals(0L, e.diagnostic().jitterUs)
    }

    @Test fun diagnosticLogDistinguishesUnavailableAndMeasuredZeroJitter() {
        val fifo = AudioRegulator(48_000, 2)
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=false"))
        fifo.observeArrival(1_000_000_000, 1_000_000)
        fifo.observeArrival(1_020_000_000, 1_020_000)
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=true"))
        fifo.clear()
        assertTrue(fifo.diagnostic().logMessage().contains("arrival_jitter_us=0 arrival_jitter_available=false"))
    }

    @Test fun opusReorderingPreservesJitterAndRebasesTheNextPair() {
        val estimator = AudioPtsArrivalJitterEstimator(allowPtsReordering = true)
        estimator.observe(1_000_000_000, 1_000_000)
        repeat(3) { index ->
            estimator.observe(1_000_000_000 + (index + 1) * 220_000_000L,
                1_000_000 + (index + 1) * 20_000L)
        }
        val before = estimator.diagnostic()
        estimator.observe(1_670_000_000, 1_040_000)
        estimator.observe(1_680_000_000, 1_040_000)
        estimator.observe(1_690_000_000, 700_000)
        assertEquals(before, estimator.diagnostic())
        estimator.observe(1_710_000_000, 720_000)
        assertEquals(4, estimator.diagnostic().samples)
        assertEquals(0, estimator.diagnostic().ignored)
    }

    @Test fun invalidTimelineSamplesDiscardRecentJitterBeforeRebaselining() {
        val invalidSamples = listOf(
            -1L to 1_080_000L, 1_680_000_000L to -1L,
            1_660_000_000L to 1_080_000L, 1_650_000_000L to 1_080_000L,
            1_680_000_000L to 1_060_000L, 1_680_000_000L to 1_040_000L,
            1_680_000_000L to 1_560_001L, 3_660_001_000L to 1_080_000L
        )
        for ((arrival, pts) in invalidSamples) {
            val estimator = AudioPtsArrivalJitterEstimator()
            estimator.observe(1_000_000_000, 1_000_000)
            repeat(3) { index ->
                estimator.observe(1_000_000_000 + (index + 1) * 220_000_000L,
                    1_000_000 + (index + 1) * 20_000L)
            }
            assertTrue(estimator.diagnostic().available)
            assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.DISCONTINUITY, estimator.observe(arrival, pts))
            assertEquals(0L, estimator.diagnostic().jitterUs)
            assertEquals(0L, estimator.diagnostic().peakUs)
            assertFalse(estimator.diagnostic().available)
            assertEquals(3, estimator.diagnostic().samples)
            assertEquals(1, estimator.diagnostic().ignored)
            assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.BASELINE, estimator.observe(4_000_000_000, 2_000_000))
            assertEquals(AudioPtsArrivalJitterEstimator.ObservationResult.SAMPLE, estimator.observe(4_020_000_000, 2_020_000))
            assertEquals(0L, estimator.diagnostic().jitterUs)
        }
    }

    @Test fun refillAndSilenceStressCannotChangeTarget() {
        val fifo = AudioRegulator(48_000, 2)
        fifo.startAfterPreroll()
        repeat(8) {
            val now = it * 600_000_000L
            fifo.observeArrival(now, it * 20_000L)
            fifo.observeRefill(now, 0, 0, q1Busy = true)
            fifo.observeUnderrun(now)
            fifo.insertedSilence(240, now)
        }
        assertEquals(2_400, fifo.targetFrames)
        assertTrue(fifo.diagnostic().stressEpisodes > 0)
        assertTrue(fifo.diagnostic().silenceFrames > 0)
    }

    @Test fun completeMappedBatchAdaptsBeforeAnyTrimAndPreservesMapping() {
        val rate = 48_000
        val fifo = AudioRegulator(rate, 1)
        fifo.startAfterPreroll()
        fun head(now: Long, frames: Long) = fifo.observeHead(now,
            AudioOutputTiming(rate, rate, 10_000, frames, frames, null,
                AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = now), true)
        head(0, 0)
        fifo.offerBatch(ShortArray(0), emptyList(), 0, true, false)
        head(100_000_000, 480)
        val samples = ShortArray(7_200) { it.toShort() }
        val spans = listOf(MappedPcm(0, 3_600, 1_000_000, 1_800_000_000, 48_000_000_000),
            MappedPcm(3_600, 3_600, 1_037_500, 3_600_000_000, 49_800_000_000))
        fifo.offerBatch(samples, spans, 100_000_000, true, false)
        assertEquals(9_600, fifo.targetFrames)
        assertEquals(7_200, fifo.bufferedFrames)
        assertEquals(0L, fifo.discardedFrames)
        val more = ShortArray(5_000) { 9 }
        fifo.offerBatch(more, listOf(MappedPcm(0, 5_000, 2_000_000, 5_000_000_000, 96_000_000_000)),
            100_000_000, true, false)
        assertEquals(12_200, fifo.bufferedFrames)
        assertEquals(0L, fifo.discardedFrames)
        assertEquals(0, checkNotNull(fifo.peek(1)).offset)
        assertEquals(48_000_000_000L, fifo.originalSourceStartUnits())
        assertEquals(500_000L, fifo.sourceUnits(1))
        fifo.clear()
        assertEquals(2_400, fifo.targetFrames)
        assertEquals(0, fifo.bufferedFrames)
    }

    @Test fun stagedMappedSpansKeepFractionalSourcesAcrossWritesAndCapTrim() {
        val fifo = AudioRegulator(48_000, 1)
        fifo.startAfterPreroll()
        fun head(now: Long, frames: Long) = fifo.observeHead(now,
            AudioOutputTiming(48_000, 48_000, 20_000, frames, frames, null,
                AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = now), true)
        head(0, 0)
        fifo.offerBatch(ShortArray(0), emptyList(), 0, true, false)
        head(100_000_000, 480)
        val samples = ShortArray(6000) { it.toShort() }
        fifo.stageBatch(samples, listOf(
            MappedPcm(0, 3000, 1_000_000, 1_500_000_000, 48_000_000_000),
            MappedPcm(3000, 3000, 1_031_250, 3_000_000_000, 49_500_000_000)), true)
        assertEquals(500_000_000L, fifo.sourceUnits(1000))
        fifo.consumed(1000)
        fifo.finishRefill(100_000_000, true)
        assertEquals(5000, fifo.bufferedFrames)
        assertEquals(48_500_000_000L, fifo.originalSourceStartUnits())
        repeat(7) { index ->
            fifo.stageBatch(ShortArray(4000), listOf(
                MappedPcm(0, 4000, 2_000_000L + index * 100_000L, 4_000_000_000, null)), true)
            fifo.finishRefill(100_000_000, true)
        }
        assertEquals(24_000, fifo.targetFrames)
        assertEquals(29_280, fifo.bufferedFrames)
        assertEquals(3_720L, fifo.discardedFrames)
        assertEquals(4_720, checkNotNull(fifo.peek(1)).offset)
        assertEquals(51_220_000_000L, fifo.originalSourceStartUnits())
        assertEquals(1_000_000L, fifo.sourceUnits(1))
    }

    @Test fun decreaseTestsTheWholeMultiSpanBatchNotOnlyTheFirstSpan() {
        val fifo = AudioRegulator(48_000, 1)
        fifo.startAfterPreroll()
        fun head(now: Long, frames: Long) = fifo.observeHead(now,
            AudioOutputTiming(48_000, 48_000, 500_000, frames, frames, null,
                AudioClockSource.HEAD_UNAVAILABLE, positionAtNs = now), true)
        head(0, 0)
        fifo.offerBatch(ShortArray(0), emptyList(), 0, true, false)
        head(100_000_000, 480)
        fifo.offerBatch(ShortArray(6000), listOf(MappedPcm(0, 6000, 0, 6_000_000_000, 0)),
            100_000_000, true, false)
        assertEquals(4_800, fifo.targetFrames)
        fifo.consumed(6000)
        repeat(301) { index ->
            val now = (index + 2) * 100_000_000L
            head(now, (index + 2) * 480L)
            fifo.offerBatch(ShortArray(0), emptyList(), now, true, false)
        }
        val now = 30_300_000_000L
        head(now, 145_440)
        val spans = listOf(MappedPcm(0, 1000, 0, 1_000_000_000, 0),
            MappedPcm(1000, 4401, 20_833, 4_401_000_000, 1_000_000_000))
        fifo.offerBatch(ShortArray(5401), spans, now, true, false)
        assertEquals(4_800, fifo.targetFrames)
        assertEquals(5401, fifo.bufferedFrames)
        assertEquals(0L, fifo.discardedFrames)
    }
}
