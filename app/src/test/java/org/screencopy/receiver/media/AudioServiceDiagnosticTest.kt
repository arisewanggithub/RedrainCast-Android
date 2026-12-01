package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class AudioServiceDiagnosticTest {
    @Test fun aggregatesNativeEventsWithoutDependingOnSilenceAndPreservesRateLimitedCounts() {
        val monitor = AudioServiceDiagnostic(48000).apply { start(0, 7) }
        monitor.observe(9, 0, 0, 0, false)
        assertNull(monitor.report(1_000_000_000, 0))
        monitor.observe(12, 0, 0, 2, false)
        val first = checkNotNull(monitor.report(5_000_000_000, 0))
        fields(first, "window_us=5000000", "native_underruns=5", "native_underruns_total=5",
            "inserted_silence_frames=0", "empty_observations=2", "empty_with_pending_input=1")
        val second = checkNotNull(monitor.report(10_000_000_000, 0))
        fields(second, "native_underruns=0", "native_underruns_total=5", "empty_observations=0")
    }

    @Test fun timingKeepsCpuPairedWithLongestOperationAndRetainsPreRefillEvidence() {
        val monitor = AudioServiceDiagnostic(48000).apply { start(0, 0) }
        monitor.duration("step", 40_000_000, 2_000_000)
        monitor.duration("step", 2_000_000, 1_000_000)
        monitor.duration("input", 20_000_000, 100_000)
        monitor.duration("decode", 12_000_000, 10_000_000)
        monitor.beforeRefill(1_000_000, 15000, 960, 100)
        monitor.beforeRefill(41_000_000, 0, 480, 200)
        monitor.beforeRefill(42_000_000, 30000, 0, 300)
        val report = checkNotNull(monitor.report(5_000_000_000, 0))
        fields(report, "steps=2", "slow_steps_ge_5ms=1", "max_step_wall_us=40000",
            "max_step_cpu_us=2000", "max_step_noncpu_us=38000", "max_input_wall_us=20000",
            "max_decode_cpu_us=10000", "max_refill_gap_us=40000", "gap_previous_pre_padding_us=15000",
            "gap_pcm_frames=480", "gap_last_arrival_age_us=200", "min_padding_us=0",
            "min_padding_pcm_frames=480")
    }

    @Test fun countsAcceptedSilenceFramesSeparatelyFromEpisodesDiscardsAndZeroWrites() {
        val monitor = AudioServiceDiagnostic(48000).apply { start(0, 0) }
        monitor.wrote(96, false)
        monitor.wrote(144, false)
        monitor.wrote(0, true)
        monitor.wrote(240, true)
        monitor.wrote(240, false)
        val first = checkNotNull(monitor.report(5_000_000_000, 480))
        fields(first, "inserted_silence_frames=480", "silence_episodes=2",
            "discarded_pcm_frames=480", "zero_writes=1", "sample_rate=48000")
        monitor.wrote(240, false)
        val second = checkNotNull(monitor.report(10_000_000_000, 720))
        fields(second, "inserted_silence_frames=240", "silence_episodes=0", "discarded_pcm_frames=240")
    }

    @Test fun resetsDoNotSubtractLifetimeEventsAndShortFinalWindowIsEmitted() {
        val monitor = AudioServiceDiagnostic(48000).apply { start(0, 5) }
        monitor.observe(8, 1, 0, 0, false)
        monitor.observe(0, 1, 0, 0, false)
        monitor.observe(2, 1, 0, 0, false)
        val report = checkNotNull(monitor.report(1_000_000_000, 0, final = true))
        fields(report, "native_underruns=5", "native_underruns_total=5", "counter_resets=1",
            "window_us=1000000", "final=true")
    }

    @Test fun cumulativeConsumersDoNotResetLocalWindowsAndRespectAttachAndStop() {
        val local = AudioServiceDiagnostic(48000).apply { start(0, 0) }
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(4)
        val secondReader = AudioSummaryReader(4)
        source.nativeRead(10, 0)
        source.publish(0, 1, 0)
        assertNull(reader.accept(source.latest()!!))
        local.wrote(10, false)
        source.wrote(10, false)
        val attachRequest = source.request()!!
        source.publish(4, 1, attachRequest)
        val baseline = reader.accept(source.latest()!!)!!
        secondReader.accept(source.latest()!!)
        assertEquals(AudioSummaryReadKind.BASELINE, baseline.kind)
        assertNull(baseline.nativeUnderruns)
        source.nativeRead(12, 5)
        source.wrote(5, false)
        source.publish(5, 1, attachRequest)
        local.wrote(5, false)
        val first = reader.accept(source.latest()!!)!!
        assertEquals(5L, first.silenceFrames)
        assertNull(first.nativeUnderruns)
        assertNull(reader.accept(source.latest()!!))
        fields(local.report(5_000_000_000, 0)!!, "inserted_silence_frames=15")
        assertEquals(5L, secondReader.accept(source.latest()!!)!!.silenceFrames)
        source.nativeRead(13, 6)
        source.wrote(7, true)
        source.publish(6, 1, attachRequest)
        source.publish(6, 1, attachRequest)
        source.discarded(3)
        source.publish(7, 1, attachRequest)
        val wider = reader.accept(source.latest()!!)!!
        assertEquals(2L, wider.missedSamples)
        assertEquals(5L, wider.fromNs)
        assertEquals(3L, wider.discardedFrames)
        assertEquals(1L, wider.nativeUnderruns)
        assertEquals(5L, wider.nativeFromNs)
        assertEquals(6L, wider.nativeToNs)
        val stopRequest = source.request()!!
        assertEquals(true to true, reader.unknownTail(7, stopRequest))
        source.publish(7, 1, stopRequest)
        reader.accept(source.latest()!!)
        assertEquals(false to true, reader.unknownTail(7, stopRequest))
        local.wrote(2, false)
        fields(local.report(7_000_000_000, 0, true)!!, "inserted_silence_frames=2")
    }

    @Test fun nativeResetAndProducerReplacementRebaselineAndVirtualNativeIsUnavailable() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(0)
        source.nativeRead(0, 1)
        source.publish(1, 1, 0)
        val initial = reader.accept(source.latest()!!)!!
        assertEquals(0L, initial.sample.nativeUnderruns)
        source.nativeRead(2, 2)
        source.publish(2, 1, 0)
        val beforeReset = source.latest()!!
        assertEquals(2L, reader.accept(beforeReset)!!.nativeUnderruns)
        source.nativeRead(0, 3)
        assertTrue(source.due(3, 0))
        source.publish(3, 1, 0)
        val reset = reader.accept(source.latest()!!)!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, reset.kind)
        assertEquals(1L, reset.sample.nativeCounterResets)
        assertNull(reset.nativeUnderruns)
        assertNull(reader.accept(beforeReset))
        val replacement = AudioCumulativeObservation(false, 48000)
        replacement.nativeRead(0, 4)
        val fence = replacement.request()!!
        replacement.publish(4, 2, fence)
        val virtual = reader.accept(replacement.latest()!!)!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, virtual.kind)
        assertEquals(AudioSummaryOutputMode.VIRTUAL_DISCARD, virtual.sample.outputMode)
        assertNull(virtual.sample.nativeUnderruns)
        assertEquals(false to true, reader.unknownTail(4, fence))
    }

    @Test fun cumulativeOverflowStartsNewEpochWithoutSpanningNativeRead() {
        val source = AudioCumulativeObservation(true, 48000)
        val field = AudioCumulativeObservation::class.java.getDeclaredField("silenceFrames")
        field.isAccessible = true
        field.setLong(source, Long.MAX_VALUE)
        source.nativeRead(4, 1)
        source.publish(1, 1, 0)
        val reader = AudioSummaryReader(0)
        reader.accept(source.latest()!!)
        source.wrote(1, false)
        source.publish(2, 1, 0)
        val result = reader.accept(source.latest()!!)!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, result.kind)
        assertEquals(1L, result.sample.silenceFrames)
        assertNull(result.sample.nativeReadAtNs)
        assertNull(result.nativeUnderruns)
    }

    @Test fun nativeReadClockRegressionForcesDiscontinuity() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(0)
        source.nativeRead(1, 2)
        source.publish(2, 1, 0)
        reader.accept(source.latest()!!)
        source.nativeRead(3, 1)
        source.publish(3, 1, 0)
        val result = reader.accept(source.latest()!!)!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, result.kind)
        assertNull(result.nativeUnderruns)
    }

    @Test fun timestampDistanceOverflowForcesPublicationAndLeavesCoverageUnknown() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(Long.MIN_VALUE)
        source.nativeRead(1, Long.MIN_VALUE)
        source.publish(Long.MIN_VALUE, 1, 0)
        val baseline = source.latest()!!
        assertNotNull(reader.accept(baseline))
        source.nativeRead(2, Long.MAX_VALUE - 1)
        assertTrue(source.due(Long.MAX_VALUE, 0))
        source.publish(Long.MAX_VALUE, 1, 0)
        val next = source.latest()!!
        assertTrue(next.epoch > baseline.epoch)
        assertNull(reader.accept(next))
        assertEquals(true to true, reader.unknownTail(Long.MAX_VALUE, 1))

        val dueSource = AudioCumulativeObservation(false, 48000)
        dueSource.publish(Long.MIN_VALUE, 1, 0)
        assertTrue(dueSource.due(Long.MAX_VALUE, 0))
        dueSource.publish(Long.MAX_VALUE, 1, 0)
        assertEquals(1L, dueSource.latest()!!.epoch)
    }

    @Test fun stopAcrossSignedClockWrapCannotClaimCoveredTail() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(Long.MAX_VALUE - 2)
        val request = source.request()!!
        source.nativeRead(1, Long.MAX_VALUE - 1)
        source.publish(Long.MAX_VALUE, 1, request)
        reader.accept(source.latest()!!)
        assertEquals(false to false, reader.unknownTail(Long.MAX_VALUE - 1, request))
        assertEquals(true to true, reader.unknownTail(Long.MIN_VALUE, request))
    }

    @Test fun nativeReadBeforePublicationClockOrAfterSnapshotIsDiscontinuous() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(0)
        source.publish(20, 1, 0)
        reader.accept(source.latest()!!)
        source.nativeRead(1, 19)
        source.publish(21, 1, 0)
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, reader.accept(source.latest()!!)!!.kind)
        source.nativeRead(2, 30)
        source.publish(29, 1, 0)
        val futureRead = reader.accept(source.latest()!!)!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, futureRead.kind)
        assertNull(futureRead.sample.nativeReadAtNs)
        assertNull(futureRead.nativeUnderruns)
    }

    @Test fun rejectedRegressionRequiresRebaselineAndNativeTimeRegressionIsDiscontinuous() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(10)
        val request = source.request()!!
        source.nativeRead(1, 14)
        source.publish(15, 1, request)
        val first = source.latest()!!
        reader.accept(first)
        assertNull(reader.accept(first.copy(sampleId = 2, observedAtNs = 9)))
        assertEquals(true to true, reader.unknownTail(15, request))
        val rebaseline = reader.accept(first.copy(sampleId = 3, observedAtNs = 16))!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, rebaseline.kind)
        assertNull(rebaseline.silenceFrames)
        val nativeRegression = reader.accept(first.copy(sampleId = 4, observedAtNs = 17,
            nativeReadAtNs = 13, nativeUnderruns = 1))!!
        assertEquals(AudioSummaryReadKind.DISCONTINUITY, nativeRegression.kind)
        assertNull(nativeRegression.nativeUnderruns)
    }

    @Test fun representableNegativeToPositiveTimestampsStillProduceDeltas() {
        val source = AudioCumulativeObservation(true, 48000)
        val reader = AudioSummaryReader(-3)
        source.nativeRead(1, -3)
        source.publish(-3, 1, 0)
        reader.accept(source.latest()!!)
        source.wrote(2, false)
        source.nativeRead(2, 4)
        source.publish(5, 1, 0)
        val result = reader.accept(source.latest()!!)!!
        assertEquals(AudioSummaryReadKind.DELTA, result.kind)
        assertEquals(2L, result.silenceFrames)
        assertEquals(1L, result.nativeUnderruns)
    }

    private fun fields(message: String, vararg fields: String) {
        val tokens = message.split(' ').toSet()
        fields.forEach { assertTrue("$it missing from $message", it in tokens) }
    }
}
