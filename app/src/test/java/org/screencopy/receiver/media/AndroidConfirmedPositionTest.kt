package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.AudioRecoveryCommit.Bootstrap

class AndroidConfirmedPositionTest {
    @Test fun codedPcmBracketsStartAfterKnownPrimingAndCannotBridgePaddingOrDecoderGaps() {
        val origin = 2_000_000L
        val rate = 48_000
        for ((codec, frames, priming) in listOf(Triple("aac", 1024, 2112), Triple("opus", 960, 312))) {
            val format = AudioFormat(codec, rate, 2, if (codec == "aac") byteArrayOf(0x11, 0x90.toByte())
                else byteArrayOf(), preSkip = priming, sourcePcmOriginUs = origin, estimatedSourceClock = true)
            val evidence = CodedPcmEvidence(format, origin)
            val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
            val packet = if (codec == "aac") byteArrayOf(1) else byteArrayOf(0x08, 1)
            fun decode(ordinal: Int, witness: CodedPcmEvidence = evidence, bootstrap: Bootstrap = Bootstrap.INITIAL) :
                Pair<Long, Int?> {
                val pts = origin + Math.floorDiv((ordinal * frames - priming) * 1_000_000L, rate.toLong())
                val trim = if (codec == "aac") {
                    if (witness.aacInput(pts, packet)) witness.aacOutput(pts, frames, bootstrap) else null
                } else witness.opusOutput(pts, frames, packet, bootstrap)
                return pts to trim
            }
            var written = 0L
            for (ordinal in 0 until 8) {
                val (pts, trim) = decode(ordinal)
                assertEquals((priming - ordinal * frames).coerceIn(0, frames), trim)
                val start = checkNotNull(evidence.sourceUnits(pts, checkNotNull(trim)))
                val audible = frames - trim
                if (audible == 0) continue
                assertTrue(start >= origin * rate)
                timeline.write(true, 2, audible, originalSourceStartUnits = start) { audible * 2 }
                written += audible
            }
            val audio = Any()
            val video = Any()
            val policy = AudioLedPresentation(estimated = true, androidEstimated = true).apply {
                install(1, video)
                install(2, audio, supportsAndroidInterpolation = true)
            }
            fun observed(frame: Long, stampNs: Long) = timeline.observeSource(
                AudioOutputTiming(rate, 12_000, written, written, written, 0, AudioClockSource.TIMESTAMP,
                    timestampAtNs = stampNs, qualifiedTimestampFrames = frame), stampNs)
            val left = checkNotNull(observed(480, 1_010_000_000L).point)
            val right = checkNotNull(observed(2400, 1_050_000_000L).point)
            assertEquals(origin + 10_000, left.ptsUs)
            assertEquals(origin + 50_000, right.ptsUs)
            assertEquals(left.region, right.region)
            policy.publish(audio, left)
            policy.publish(audio, right)
            val clock = VideoSchedulingClock(0, 1_110_000_000L, 0, origin)
            assertTrue(policy.schedule(origin + 30_000, clock, false, false).due)
            assertFalse(policy.schedule(origin + 30_001, clock, false, false).due)
            val beforePadding = written
            timeline.write(false, 2, 480) { 960 }
            written += 480
            val padding = observed(beforePadding + 1, 1_140_000_000L)
            assertNull(padding.point)
            assertTrue(padding.unmapped)
            policy.invalidate(audio)
            assertFalse(policy.sourceAvailable(video, clock.readAtNs))
            assertNull(decode(9).second)
            assertFalse(evidence.valid)
            val replacement = CodedPcmEvidence(format, origin)
            assertEquals(0, decode(9, replacement, Bootstrap.MIDSTREAM).second)
        }
    }

    @Test fun matchedFortyFiveToSixtyFpsModelTradesBoundedDelayForFewerCatchupDiscards() {
        val regular = listOf(40)
        val irregular = listOf(31, 46, 38, 56, 29)
        var avoidedIrregularDiscards = 0
        for (fps in listOf(45, 50, 60)) for (cadence in listOf(regular, irregular)) {
            val baseline = simulate(fps, cadence, estimated = true, interpolate = false)
            val android = simulate(fps, cadence, estimated = true, interpolate = true)
            val windows = simulate(fps, cadence, estimated = true, interpolate = true, windows = true)
            val independent = simulate(fps, cadence, estimated = false, interpolate = false)
            println("model fps=$fps cadence=$cadence stepped=$baseline interpolated=$android independent=$independent")
            assertEquals(windows, android)
            assertEquals(0, independent.discards)
            assertEquals(0, android.discards)
            if (fps == 50 && cadence == regular) assertEquals(0, baseline.discards)
            if (cadence == irregular) avoidedIrregularDiscards += baseline.discards - android.discards
            assertTrue(android.meanDelayMs in 80.0..81.0)
            assertTrue(android.maximumDelayMs <= 81.0)
            assertTrue(android.meanDelayMs - baseline.meanDelayMs in 55.0..81.0)
        }
        assertTrue("Irregular cadence must exercise catch-up in the stepped baseline", avoidedIrregularDiscards >= 12)
        val overload = simulate(60, listOf(40), estimated = true, interpolate = true, overload = true)
        assertTrue(overload.discards > 0)
        assertTrue(overload.maximumDelayMs <= 100.0)
        println("model decoder stall (120 ms)=$overload")
    }

    private data class Result(val discards: Int, val meanDelayMs: Double, val maximumDelayMs: Double)

    private fun simulate(fps: Int, cadence: List<Int>, estimated: Boolean, interpolate: Boolean,
                         windows: Boolean = false, overload: Boolean = false): Result {
        val base = 1_000_000L
        val audio = Any()
        val video = Any()
        val clock = AudioLedPresentation(estimated, windowsEstimated = windows, androidEstimated = interpolate && !windows)
        clock.install(1, video)
        clock.install(2, audio, supportsAndroidInterpolation = true)
        val frames = List(fps * 4) { i -> base + i * 1_000_000L / fps }
        val delays = mutableListOf<Long>()
        var index = 0
        var discards = 0
        var nextAnchor = 0
        var anchorIndex = 0
        var latest = base
        for (ms in 0..4200) {
            val now = base + ms * 1_000L
            val ns = now * 1_000
            if (ms == nextAnchor) {
                latest = now
                clock.publish(audio, PlayedSourcePoint(latest, ns))
                nextAnchor += cadence[anchorIndex++ % cadence.size]
            }
            fun scheduling(pts: Long) = VideoSchedulingClock(pts - now, ns, ns, now)
            fun ready(i: Int) = frames.getOrNull(i)?.let {
                val normal = it + 5_000
                (if (overload && it - base in 1_900_000..2_019_999) maxOf(normal, base + 2_080_000) else normal) <= now
            } == true
            if (!ready(index)) continue
            repeat(8) {
                val held = frames[index]
                val sampled = scheduling(held)
                val mode = clock.schedule(held, sampled, false, false).mode
                if (ready(index + 1) &&
                    clock.admitCatchup(video, held, frames[index + 1], sampled, mode, false, { true }) { ns }) {
                    if (estimated) assertTrue(frames[index + 1] <= latest)
                    index++
                    discards++
                }
            }
            val pts = frames[index]
            val sampled = scheduling(pts)
            val mode = clock.schedule(pts, sampled, false, false).mode
            if (clock.admit(video, pts, mode, false, false, sampled, { true }) { ns } != null) {
                if (estimated) assertTrue(pts <= latest)
                delays.add(now - pts)
                index++
            }
        }
        assertEquals(frames.size, index)
        return Result(discards, delays.average() / 1000, delays.max() / 1000.0)
    }
}
