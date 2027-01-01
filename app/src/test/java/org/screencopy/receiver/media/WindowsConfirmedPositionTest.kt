package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test

class WindowsConfirmedPositionTest {
    private val baseNs = 1_000_000_000L
    private val basePts = 1_000_000L
    private val audio = Any()
    private val video = Any()
    private fun presentation(android: Boolean = false) =
        AudioLedPresentation(estimated = true, windowsEstimated = !android, androidEstimated = android).apply {
        install(1, video)
        install(2, audio)
    }
    private fun point(us: Long, stampUs: Long = us, region: Long = 0) =
        PlayedSourcePoint(basePts + us, baseNs + stampUs * 1000, region)
    private fun clock(nowUs: Long) = VideoSchedulingClock(0, baseNs + nowUs * 1000, 0, basePts)
    private fun decision(p: AudioLedPresentation, ptsUs: Long, nowUs: Long) =
        p.schedule(basePts + ptsUs, clock(nowUs), false, false)

    @Test fun quantizedRawPacketMappingFormsNativeBracketsButARealGapStillFencesThem() {
        val rate = 48000
        val frames = 256
        for (android in listOf(false, true)) for (gapUs in listOf(0L, 1000L)) {
            val resampled = ResampledAudioTimeline(rate)
            val native = AudioPresentationTimeline(rate, trackPlayedSource = true)
            repeat(80) { packet ->
                val ptsUs = basePts + packet * frames * 1_000_000L / rate + if (packet >= 16) gapUs else 0
                resampled.offer(frames, ptsUs)
                for (span in resampled.output(frames, 0)) {
                    native.write(true, 2, span.frames, sourceUnits = { span.sourceUnits },
                        originalSourceStartUnits = span.originalStartUnits) { span.frames * 2 }
                }
            }
            val p = presentation(android)
            val points = mutableListOf<PlayedSourcePoint>()
            for (tick in 1..8) {
                val nowUs = tick * 40_000L
                val atNs = clock(nowUs).readAtNs
                val frame = tick * 1920L
                val observation = native.observeSource(
                    AudioOutputTiming(rate, 24000, 20480, frame, frame, 0, AudioClockSource.TIMESTAMP,
                        timestampAtNs = atNs, qualifiedTimestampFrames = frame), atNs)
                val point = checkNotNull(observation.point)
                points.add(point)
                p.publish(audio, point)
                val waiting = tick < 3 || gapUs != 0L && tick in 3..4
                if (waiting) assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 0, nowUs).mode)
                else {
                    val delayed = points[tick - 3]
                    val d = p.schedule(delayed.ptsUs, clock(nowUs), false, false)
                    assertEquals(AudioLedPresentation.Mode.AUDIO, d.mode)
                    assertEquals(0L, d.delayUs)
                    assertEquals(atNs, p.admit(video, delayed.ptsUs, d.mode, false, false,
                        clock(nowUs), { true }) { atNs })
                }
            }
            assertEquals(basePts + 39_999, points.first().ptsUs)
            assertEquals(basePts + 119_999 + gapUs, points[2].ptsUs)
            assertEquals(points[0].region, points[1].region)
            if (gapUs == 0L) assertTrue(points.all { it.region == points.first().region })
            else assertNotEquals(points[1].region, points[2].region)
        }
    }

    @Test fun regularAndIrregularRawCadenceInterpolateOnlyConfirmedBrackets() {
        for (android in listOf(false, true)) for (cadence in listOf(listOf(0L, 40_000, 80_000, 120_000),
            listOf(0L, 31_000, 77_000, 115_000, 171_000))) {
            val p = presentation(android)
            var published = 0
            for (nowUs in 0L..220_000L step 1000) {
                while (published < cadence.size && cadence[published] <= nowUs) {
                    p.publish(audio, point(cadence[published++]))
                }
                val target = nowUs - 80_000
                val d = decision(p, target, nowUs)
                if (target >= cadence.first() && target <= cadence.last()) {
                    assertEquals("$cadence at $nowUs", AudioLedPresentation.Mode.AUDIO, d.mode)
                    assertTrue(d.due)
                    assertEquals(1L, decision(p, target + 1, nowUs).delayUs)
                } else assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, d.mode)
            }
        }
    }

    @Test fun singleRepeatedAndStaleAnchorsNeverRefreshOrExtrapolate() {
        val p = presentation()
        p.publish(audio, point(0))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 0, 80_000).mode)
        p.publish(audio, point(40_000))
        for (now in listOf(80_000L, 100_000, 120_000)) {
            p.publish(audio, point(40_000))
            assertTrue(decision(p, now - 80_000, now).due)
            assertFalse(decision(p, 40_001, now).due)
        }
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 40_000, 120_001).mode)
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 0, 140_001).mode)
        assertFalse(p.sourceAvailable(video, clock(140_001).readAtNs))
    }

    @Test fun maximumGapAndOldestBracketAgeAreInclusiveAndNeverExtended() {
        val p = presentation()
        p.publish(audio, point(0))
        p.publish(audio, point(80_000))
        assertTrue(decision(p, 0, 80_000).due)
        assertTrue(decision(p, 80_000, 160_000).due)
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 80_000, 160_001).mode)
        val gap = presentation()
        gap.publish(audio, point(0))
        gap.publish(audio, point(80_001))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(gap, 1, 80_001).mode)
    }

    @Test fun gapsRateJumpsRegionChangesAndRegressionsFenceInterpolation() {
        for (next in listOf(point(121_000), point(120_000, 60_000),
            point(50_000, 60_000), point(60_000, region = 1),
            point(39_999, 60_000), point(60_000, 39_999))) {
            val p = presentation()
            p.publish(audio, point(0))
            p.publish(audio, point(40_000))
            assertTrue(decision(p, 10_000, 90_000).due)
            // 50 ms source at 60 ms native time is a legal slope; all other cases must fence.
            p.publish(audio, next)
            if (next == point(50_000, 60_000))
                assertEquals(5_000L, decision(p, 50_000, 130_000).delayUs)
            else assertEquals("$next", AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 10_000, 90_000).mode)
        }
    }

    @Test fun windowsV2CompressionRetiresOnlyTheSeparateSourceAdvanceCap() {
        val nominal = presentation()
        val compressed = presentation()
        val android = presentation(android = true)
        for (tick in 0..4) {
           val nativeUs = tick * 80_000L
           val compressedUs = tick * 82_400L // The Q5 entry rate is +3%.
           nominal.publish(audio, point(nativeUs))
           compressed.publish(audio, point(compressedUs, nativeUs))
           android.publish(audio, point(compressedUs, nativeUs))
           if (tick == 0) continue
           val nominalPtsUs = nativeUs - 80_000
           val delayedCompressedPtsUs = compressedUs - 82_400
           val at = clock(nativeUs)
           assertTrue(decision(nominal, nominalPtsUs, nativeUs).due)
           assertNotNull(nominal.admit(video, basePts + nominalPtsUs, AudioLedPresentation.Mode.AUDIO,
               false, false, at, { true }) { at.readAtNs })
           assertTrue(decision(compressed, delayedCompressedPtsUs, nativeUs).due)
           assertNotNull(compressed.admit(video, basePts + delayedCompressedPtsUs, AudioLedPresentation.Mode.AUDIO,
               false, false, at, { true }) { at.readAtNs })
           assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO,
               decision(android, delayedCompressedPtsUs, nativeUs).mode)
        }
    }

    @Test fun exactSingleSourceCutKeepsAttestedPointButFencesWindowsAndContiguousProof() {
        val rate = 48_000
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        val attested = AudioLedPresentation().apply {
           install(1, video)
           install(2, audio)
        }
        val windows = presentation()
        fun write(startFrame: Int, frames: Int) {
           timeline.write(true, 2, frames,
               originalSourceStartUnits = basePts * rate + startFrame * 1_000_000L) { frames * 2 }
        }
        fun observe(frame: Long, stampUs: Long): AudioPresentationTimeline.SourceObservation {
           val stamp = clock(stampUs).readAtNs
           val observation = timeline.observeSource(
               AudioOutputTiming(rate, 5760, 3840, frame, frame, 0, AudioClockSource.TIMESTAMP,
                   timestampAtNs = stamp, qualifiedTimestampFrames = frame), stamp)
           val point = checkNotNull(observation.point)
           attested.publish(audio, point)
           windows.publish(audio, point)
           return observation
        }
        write(0, 1920)
        write(1992, 1920) // The 72 frames between the accepted slices have no output.
        observe(960, 20_000)
        observe(1920, 40_000)
        assertTrue(decision(windows, 20_000, 100_000).due)
        val afterCut = observe(3840, 80_000)
        assertEquals(basePts + 81_500L, afterCut.point?.ptsUs)
        assertEquals(AudioPresentationTimeline.Coverage((basePts + 41_500L) * rate,
           (basePts + 81_500L) * rate) to false, afterCut.coverage)
        val now = clock(100_000).copy(positionUs = basePts + 101_500)
        assertEquals(AudioLedPresentation.Decision(AudioLedPresentation.Mode.AUDIO, 0),
           attested.schedule(basePts + 81_500, now, false, false))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(windows, 20_000, 100_000).mode)
    }

    @Test fun invalidationReplacementAndRetirementRequireNewOwnerBrackets() {
        val p = presentation()
        p.publish(audio, point(0))
        p.publish(audio, point(40_000))
        assertTrue(decision(p, 0, 80_000).due)
        p.invalidate(audio)
        p.publish(audio, point(40_000))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 0, 80_000).mode)
        p.publish(audio, point(80_000))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 0, 80_000).mode)
        p.publish(audio, point(120_000))
        assertTrue(decision(p, 80_000, 160_000).due)
        val replacement = Any()
        p.install(2, replacement)
        p.publish(audio, point(160_000))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 80_000, 160_000).mode)
        p.publish(replacement, point(100_000))
        p.publish(replacement, point(140_000))
        assertTrue(decision(p, 100_000, 180_000).due)
        p.retire(2, replacement)
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 100_000, 180_000).mode)
    }

    @Test fun finalAdmissionRechecksOwnerPublicationAndBracketEnd() {
        val p = presentation()
        p.publish(audio, point(0))
        p.publish(audio, point(40_000))
        val mode = AudioLedPresentation.Mode.AUDIO
        fun admit(atUs: Long, owner: () -> Boolean = { true }, beforeSample: () -> Unit = {}): Long? =
            p.admit(video, basePts + 20_000, mode, false, false, clock(atUs), owner) {
                beforeSample()
                clock(atUs).readAtNs
            }
        assertNotNull(admit(100_000))
        assertNull(admit(100_000, { false }))
        assertNull(admit(100_000) { p.invalidate(audio) })
        p.publish(audio, point(80_000))
        p.publish(audio, point(120_000))
        val samples = listOf(clock(200_000).readAtNs, clock(200_001).readAtNs).iterator()
        assertNull(p.admit(video, basePts + 120_000, mode, false, false, clock(200_000), { true }, samples::next))
        assertNull(admit(160_000) { p.closeVideo() })
    }

    @Test fun denseAuthorityHistoryIsHardBoundedAndRecoversWithoutFallback() {
        val p = presentation()
        for (us in 0L..100_000L step 1000) p.publish(audio, point(us))
        // The 64-anchor count limit discarded the left bracket; it must not use a raw ceiling instead.
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 20_000, 100_000).mode)
        assertTrue(decision(p, 100_000, 180_000).due)
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 100_001, 180_001).mode)
    }

    @Test fun startupRecoveryAndOtherProfilesRetainTheirOwnBehavior() {
        val p = presentation()
        assertTrue(p.schedule(basePts, clock(0), false, true).due)
        assertTrue(p.schedule(basePts, clock(0), true, false).due)
        val android = AudioLedPresentation(estimated = true).apply { install(2, audio) }
        android.publish(audio, point(40_000))
        assertTrue(decision(android, 40_000, 40_000).due)
        val independent = AudioLedPresentation()
        assertEquals(AudioLedPresentation.Mode.INDEPENDENT, decision(independent, 40_000, 40_000).mode)
    }

    @Test fun androidAdmissionChecksFinalOwnerAndAudioEpochAfterSamplingTime() {
        val p = presentation(android = true)
        p.publish(audio, point(0))
        p.publish(audio, point(40_000))
        val mode = AudioLedPresentation.Mode.AUDIO
        val now = clock(100_000)
        var ownerChecks = 0
        assertNull(p.admit(video, basePts + 20_000, mode, false, false, now,
            { ++ownerChecks == 1 }) { now.readAtNs })
        assertEquals(2, ownerChecks)
        var samples = 0
        val replacement = Any()
        assertFalse(p.admitCatchup(video, basePts + 10_000, basePts + 20_000, now, mode, false, { true }) {
            if (++samples == 2) p.install(2, replacement)
            now.readAtNs
        })
        p.publish(audio, point(80_000))
        p.publish(replacement, point(40_000))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(p, 40_000, 120_000).mode)
        p.publish(replacement, point(80_000))
        assertTrue(decision(p, 40_000, 120_000).due)
        val unknownPriming = Any()
        p.install(2, unknownPriming, supportsAndroidInterpolation = false)
        p.publish(unknownPriming, point(120_000))
        assertTrue(decision(p, 120_000, 120_000).due)
        assertFalse(decision(p, 120_001, 120_000).due)
    }
}
