package org.screencopy.receiver.media

import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioCatchUpTest {
    @Test fun debugSnapshotReportsNegotiatedModeAndTheActualBlockRatherThanInferringFromPressure() {
        val refill = AudioCatchUpRefill(1_000_000_000, 24_000, 24_000, false, false,
            960, 0, null, 0, 0, 0)
        val line = AudioCatchUpDebugSnapshot("opus", AudioCatchUpClock.ESTIMATED,
            AudioCatchUpRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 1), refill,
            "CODED_SOURCE_MAPPING_UNQUALIFIED", "INELIGIBLE", true).lines().single()
        assertTrue(line, line.contains("codec=opus mode=ESTIMATED"))
        assertTrue(line, line.contains("route_observed_type=2"))
        assertTrue(line, line.contains("eligible=false qualified=false guard=CODED_SOURCE_MAPPING_UNQUALIFIED"))
        assertTrue(line, line.contains("decision=INELIGIBLE extra_rate=0"))
        assertTrue(line, line.contains("q5_frames=24000 target_frames=24000"))
    }

    @Test fun liveRouteObservationRejectsMultipleSinksAndLatchesReconnectBeforeCallback() {
        val speaker = AudioCatchUpDevice(10, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val headset = AudioCatchUpDevice(20, AudioDeviceInfo.TYPE_WIRED_HEADSET)
        var failures = 0
        val tracker = AudioCatchUpRouteTracker { failures++ }
        assertNull(tracker.observe { listOf(speaker) })
        tracker.setActive(true)
        val initial = checkNotNull(tracker.observe { listOf(speaker) })
        assertEquals(initial, tracker.observe { listOf(speaker) })
        assertNull(tracker.observe { listOf(speaker, headset) })
        assertEquals(1, failures)
        // A delayed callback or a later return to the old route cannot re-enable this epoch.
        assertNull(tracker.observe { listOf(speaker, headset) })
        assertNull(tracker.observe { listOf(speaker) })
        assertEquals(1, failures)
        val multiple = checkNotNull(AudioCatchUpRouteTracker {}.apply { setActive(true) }
            .observe { listOf(speaker, headset) })
        val external = checkNotNull(AudioCatchUpRouteTracker {}.apply { setActive(true) }
            .observe { listOf(headset) })
        assertFalse(multiple.isSinglePhysicalSink())
        assertEquals(2, multiple.deviceCount)
        assertTrue(external.isSinglePhysicalSink())
        assertEquals(AudioDeviceInfo.TYPE_WIRED_HEADSET, external.deviceType)
        assertNull(AudioCatchUpRouteTracker {}.apply { setActive(true) }.observe { emptyList() })
        val lost = AudioCatchUpRouteTracker { failures++ }
        lost.setActive(true)
        assertNotNull(lost.observe { listOf(speaker) })
        assertNull(lost.observe { emptyList() })
        assertEquals(2, failures)
    }

    @Test fun staleEmptyQueriesCannotOverwriteANewerSpeakerQueryIncludingUnchangedRoutes() {
        val speaker = AudioCatchUpDevice(10, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        for (established in listOf(false, true)) {
            var failures = 0
            val tracker = AudioCatchUpRouteTracker { failures++ }.apply { setActive(true) }
            if (established) assertNotNull(tracker.observe { listOf(speaker) })
            var queries = 0
            var newer: AudioCatchUpRoute? = null
            val route = tracker.observe {
                if (++queries == 1) {
                    newer = tracker.observe { listOf(speaker) }
                    emptyList()
                } else listOf(speaker)
            }
            assertEquals(2, queries)
            assertNotNull(newer)
            assertEquals(newer, route)
            assertEquals(0, failures)
        }
    }

    @Test fun pauseAndResumeInvalidateInFlightRouteSamplesWithoutFalseReconnect() {
        val speaker = AudioCatchUpDevice(10, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        var failures = 0
        val tracker = AudioCatchUpRouteTracker { failures++ }.apply { setActive(true) }
        val initial = tracker.observe { listOf(speaker) }
        assertNull(tracker.observe {
            tracker.setActive(false)
            emptyList()
        })
        tracker.setActive(true)
        var queries = 0
        assertEquals(initial, tracker.observe {
            if (++queries == 1) {
                tracker.setActive(false)
                tracker.setActive(true)
                emptyList()
            } else listOf(speaker)
        })
        assertEquals(2, queries)
        assertEquals(0, failures)
    }

    @Test fun partialWindowDoesNotRetainUnusedOutputCapacityInTheStagedBatch() {
        val processor = AudioBacklogStretcher(48_000, 2)
        val samples = ShortArray(1000 * 2) { (it + 1).toShort() }
        val batch = processor.convert(AudioPcmBatch(samples,
            listOf(MappedPcm(0, 1000, 0, 1_000_000_000, 0))), 1000)
        assertEquals(720 * 2, batch.samples.size)
        assertEquals(720, batch.spans.sumOf { it.frames })
        assertEquals(208_000_000L, processor.pendingUnits)
        val empty = processor.convert(AudioPcmBatch(ShortArray(2),
            listOf(MappedPcm(0, 1, 20_833, 1_000_000, 1_000_000_000))), 1000)
        assertTrue(empty.samples.isEmpty())
        assertTrue(empty.spans.isEmpty())
        assertEquals(209_000_000L, processor.pendingUnits)
    }

    @Test fun entryNeedsFreshContinuousEvidenceAndExitLatchesThroughAnotherBurst() {
        val controller = AudioCatchUpController(48_000)
        fun observe(ms: Long, occupancy: Int, fresh: Boolean = true, qualified: Boolean = true,
            target: Int = 24_000) = controller.observe(ms * 1_000_000, qualified, occupancy, target, fresh)
        observe(0, 8640)
        observe(20, 8639, fresh = false)
        observe(100, 17000)
        observe(201, 17000)
        observe(301, 17000, fresh = false)
        assertEquals(0, controller.extraRate)
        observe(301, 8640)
        assertEquals(300, controller.extraRate)
        observe(351, 16800)
        assertEquals(400, controller.extraRate)
        observe(401, 7201)
        assertEquals(300, controller.extraRate)
        observe(451, 7200)
        assertEquals(200, controller.extraRate)
        observe(501, 17000)
        assertEquals(100, controller.extraRate)
        observe(551, 17000)
        assertEquals(0, controller.extraRate)
        assertNull(controller.slowdownCap)
        controller.nominalSettled()
        assertEquals(7200, controller.slowdownCap)
        observe(600, 8640)
        observe(699, 8640)
        assertEquals(0, controller.extraRate)
        observe(700, 8640)
        assertEquals(300, controller.extraRate)
        observe(701, 17000, qualified = false)
        assertEquals(0, controller.extraRate)
        assertNull(controller.slowdownCap)
        controller.nominalSettled()
        assertNull(controller.slowdownCap)
    }

    @Test fun spliceModesRequireMappedEstimatedAudioAndNeverSubstituteForExactClocks() {
        for (codec in listOf("pcm", "opus")) {
            val legacy = AudioFormat(codec, 48_000, 2, byteArrayOf())
            val estimated = legacy.copy(estimatedSourceClock = true,
                sourcePcmOriginUs = if (codec == "opus") 1_000_000L else null)
            assertEquals(AudioCatchUpClock.LEGACY, legacy.spliceCatchUpClock())
            assertEquals(AudioCatchUpClock.ESTIMATED, estimated.spliceCatchUpClock())
            assertNull(estimated.copy(estimatedSourceClock = false, sourceClockQualified = true).spliceCatchUpClock())
            assertEquals(AudioCatchUpClock.WINDOWS_ESTIMATED,
                estimated.copy(windowsEstimatedSourceClock = true).spliceCatchUpClock())
        }
        assertNull(AudioFormat("opus", 48_000, 2, byteArrayOf(), estimatedSourceClock = true).spliceCatchUpClock())
        assertNull(AudioFormat("opus", 48_000, 2, byteArrayOf(), estimatedSourceClock = true,
            windowsEstimatedSourceClock = true).spliceCatchUpClock())
    }

    @Test fun singlePhysicalSinkDoesNotDependOnDeviceClass() {
        for (type in listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HDMI)) {
            val route = AudioCatchUpRoute(type, 1)
            assertTrue(route.isSinglePhysicalSink())
            assertFalse(route.copy(deviceCount = 0).isSinglePhysicalSink())
            assertFalse(route.copy(deviceCount = 2).isSinglePhysicalSink())
        }
        assertFalse(AudioCatchUpRoute(AudioDeviceInfo.TYPE_UNKNOWN, 1).isSinglePhysicalSink())
        assertFalse(AudioCatchUpRoute(AudioDeviceInfo.TYPE_REMOTE_SUBMIX, 1).isSinglePhysicalSink())
        assertFalse(AudioCatchUpRoute(AudioDeviceInfo.TYPE_BLE_BROADCAST, 1).isSinglePhysicalSink())
    }

    @Test fun validNativeCadenceCanLandInsideEveryCrossfade() {
        val rate = 48_000
        val frames = 12 * 792
        val origin = 1_000_000L
        val stretcher = AudioBacklogStretcher(rate, 1)
        val batch = stretcher.convert(AudioPcmBatch(ShortArray(frames) { 1000 },
            listOf(MappedPcm(0, frames, origin, frames * 1_000_000L, origin * rate))), 1000)
        for (observation in 0..3) {
            val deviceFrame = 200 + observation * 2160 // 45 ms at 48 kHz.
            val span = batch.spans.single { deviceFrame in it.offsetFrames until it.offsetFrames + it.frames }
            assertNull(span.originalStartUnits)
            assertEquals(2, checkNotNull(span.stretched).audibleSupport.size)
        }
    }

    @Test fun partiallyWrittenSplicePacesFromContributingSourceButDoesNotProveOrExtendCoverage() {
        val rate = 48_000
        val startUs = 1_000_000L
        fun source(frame: Int) = startUs * rate + frame * 1_000_000L
        val stretch = StretchedSource(OriginalPcmInterval(source(72), source(312)),
            listOf(AccountedPcmInterval(OriginalPcmInterval(source(0), source(239)), 239)),
            listOf(AccountedPcmInterval(OriginalPcmInterval(source(0), source(312)), 312)),
            startsSplice = true)
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        val stamp = 1_000_000_000L
        fun timing(frame: Long, written: Long) =
            AudioOutputTiming(rate, 960, written, frame, frame, 0, AudioClockSource.TIMESTAMP,
                timestampAtNs = stamp, qualifiedTimestampFrames = frame)
        fun write(offset: Int, accepted: Int) = timeline.write(true, 2, 240 - offset,
            sourceUnits = { stretch.accountedThrough(offset + it, 240) - stretch.accountedThrough(offset, 240) },
            stretched = StretchedWrite(stretch, offset, 240)) { accepted * 2 }

        assertEquals(0, write(0, 0))
        assertEquals(200, write(0, 100))
        val first = timeline.observeSource(timing(100, 100), stamp)
        assertEquals(PlayedSourcePoint(source(100) / rate, stamp), first.point)
        assertNull(first.coverage)
        assertNull(timeline.presentedSourceProof(timing(100, 100), stamp))
        assertEquals(280, write(100, 140))
        val inside = timeline.observeSource(timing(200, 240), stamp)
        assertEquals(PlayedSourcePoint(source(200) / rate, stamp), inside.point)
        assertNull(inside.coverage)
        val boundary = timeline.observeSource(timing(240, 240), stamp)
        assertEquals(PlayedSourcePoint(source(312) / rate, stamp), boundary.point)
        assertNull(timeline.presentedSourceProof(timing(240, 240), stamp))
        assertEquals(source(312) / rate - startUs, timeline.presentedUs(240))

        timeline.write(true, 2, 48, originalSourceStartUnits = source(312)) { 96 }
        val exact = timeline.observeSource(timing(288, 288), stamp)
        assertEquals(PlayedSourcePoint(source(360) / rate, stamp), exact.point)
        assertEquals(AudioPresentationTimeline.Coverage(source(312), source(360)) to false, exact.coverage)
        assertEquals(source(312) / rate, timeline.presentedSourceProof(timing(288, 288), stamp))
    }

    @Test fun estimatedVideoAdmissionResolvesDeviceFramesOnBothSidesOfASpliceJump() {
        for (windows in listOf(false, true)) verifySpliceAdmission(windows)
    }

    private fun verifySpliceAdmission(windows: Boolean) {
        val rate = 48_000
        val origin = 1_000_000L
        val at = 1_000_000_000L
        fun units(frame: Int) = origin * rate + frame * 1_000_000L
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        val stretch = StretchedSource(OriginalPcmInterval(units(120), units(360)),
            listOf(AccountedPcmInterval(OriginalPcmInterval(units(48), units(287)), 239)),
            listOf(AccountedPcmInterval(OriginalPcmInterval(units(48), units(360)), 312)),
            startsSplice = true)
        val audio = Any()
        val video = Any()
        val led = AudioLedPresentation(estimated = true, windowsEstimated = windows, androidEstimated = !windows).apply {
            install(1, video)
            install(2, audio)
        }
        fun publish(frame: Long, written: Long, stamp: Long) {
            val point = timeline.observeSource(
                AudioOutputTiming(rate, 960, written, frame, frame, 0, AudioClockSource.TIMESTAMP,
                    timestampAtNs = stamp, qualifiedTimestampFrames = frame),
                stamp, mapDeviceFrames = true).point
            led.publish(audio, checkNotNull(point))
        }
        fun clock(targetNs: Long) = VideoSchedulingClock(0, targetNs + 80_000_000, 0, origin)
        fun schedule(pts: Long, targetNs: Long) = led.schedule(pts, clock(targetNs), false, false)
        fun catchup(next: Long, targetNs: Long) = led.admitCatchup(video, origin, next, clock(targetNs),
            AudioLedPresentation.Mode.AUDIO, false, { true }, { clock(targetNs).readAtNs })
        fun write(offset: Int, accepted: Int) = timeline.write(true, 2, 240 - offset,
            stretched = StretchedWrite(stretch, offset, 240)) { accepted * 2 }

        timeline.write(true, 2, 48, originalSourceStartUnits = units(0)) { 96 }
        publish(48, 48, at)
        assertEquals(0, write(0, 0))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, schedule(origin, at).mode)
        assertEquals(200, write(0, 100))
        assertEquals(280, write(100, 140))
        publish(287, 288, at + 4_979_167)
        publish(288, 288, at + 5_000_000)

        val beforeJump = at + 4_999_999
        val leftPts = units(287) / rate
        val rightPts = units(360) / rate
        assertTrue(schedule(leftPts, beforeJump).due)
        assertFalse(schedule(leftPts + 1, beforeJump).due)
        assertFalse(catchup(leftPts + 1, beforeJump))
        assertTrue(catchup(leftPts, beforeJump))
        assertTrue(schedule(rightPts, at + 5_000_000).due)
        assertTrue(catchup(rightPts, at + 5_000_000))

        timeline.write(true, 2, 48) { 96 } // Accepted PCM with no source anchor.
        timeline.write(true, 2, 48, originalSourceStartUnits = units(408)) { 96 }
        publish(384, 384, at + 7_000_000) // Both DAC endpoints map; the intervening gap does not.
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, schedule(rightPts, at + 6_000_000).mode)
        assertFalse(catchup(rightPts, at + 6_000_000))
    }

    @Test fun paddingRejectsOldSilenceAndUsesAcceptedFramesAndConservativeElapsedTime() {
        val at = 1_000_000_000L
        val timing = AudioOutputTiming(48_000, 960, 1000, 600, 600, null, AudioClockSource.TIMESTAMP, at)
        assertFalse(AudioCatchUpPadding(timing, 560, 601).hasReserve(at, 0))
        assertFalse(AudioCatchUpPadding(timing, 79, 600).hasReserve(at, 0))
        val padding = AudioCatchUpPadding(timing, 104, 600)
        assertTrue(padding.hasReserve(at, 24))
        assertFalse(padding.hasReserve(at, 25))
        assertFalse(padding.hasReserve(at + 1, 24))
        assertFalse(padding.hasReserve(at + 100_000_001, 0))
    }

    @Test fun expiredLeftAnchorAndNinetyMillisecondCadenceEachRequireAReanchor() {
        val rate = 48_000
        val at = 1_000_000_000L
        for ((secondMs, secondObservedMs) in listOf(60L to 101L, 90L to 90L)) {
            val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
            timeline.write(true, 2, 6000, originalSourceStartUnits = 1_000_000L * rate) { 12000 }
            fun point(stampMs: Long, observedMs: Long): PlayedSourcePoint {
                val frame = (stampMs + 1) * 48
                val timing = AudioOutputTiming(rate, 6000, 6000, frame, frame, (observedMs - stampMs) * 1000,
                    AudioClockSource.TIMESTAMP, timestampAtNs = at + stampMs * 1_000_000,
                    qualifiedTimestampFrames = frame)
                return checkNotNull(timeline.observeSource(timing, at + observedMs * 1_000_000,
                    mapDeviceFrames = true).point)
            }
            assertNull(point(0, 0).bracket)
            assertNull(point(secondMs, secondObservedMs).bracket)
            val next = point(secondMs + 20, secondObservedMs + 20)
            assertEquals((secondMs + 1) * 48, checkNotNull(next.bracket).leftFrame)
        }
    }

    @Test fun repeatedRightTimestampCannotKeepTheLeftAnchorFreshForQ5() {
        val rate = 48_000
        val at = 1_000_000_000L
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        timeline.write(true, 2, 3600, originalSourceStartUnits = 1_000_000L * rate) { 7200 }
        fun point(frame: Long, stamp: Long, now: Long): PlayedSourcePoint {
            val timing = AudioOutputTiming(rate, 4800, 3600, frame, frame, 0, AudioClockSource.TIMESTAMP,
                timestampAtNs = stamp, qualifiedTimestampFrames = frame)
            return checkNotNull(timeline.observeSource(timing, now, mapDeviceFrames = true).point)
        }
        point(48, at, at)
        val right = at + 60_000_000
        val observed = point(2928, right, right)
        assertTrue(observed.freshForCatchUp(at + 100_000_000))
        assertFalse(observed.freshForCatchUp(at + 100_000_001))
        val duplicate = point(2928, right, at + 100_000_001)
        assertSame(observed, duplicate)
        assertFalse(duplicate.freshForCatchUp(at + 100_000_001))
    }

    @Test fun outOfBandTimingRejectsCadenceAndRegionButDoesNotRenewDuplicateProof() {
        val rate = 48_000
        val at = 1_000_000_000L
        for (transition in 0..2) {
            val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
            timeline.write(true, 2, 4000, originalSourceStartUnits = 1_000_000L * rate) { 8000 }
            timeline.write(true, 2, 4000,
                originalSourceStartUnits = 1_000_000L * rate + 4_000_000_000L + if (transition == 2) rate else 0,
                inputRegion = if (transition == 1) 1 else 0) { 8000 }
            fun timing(frame: Long, ms: Long) = AudioOutputTiming(rate, 8000, 8000,
                frame, frame, 0, AudioClockSource.TIMESTAMP, timestampAtNs = at + ms * 1_000_000,
                qualifiedTimestampFrames = frame)
            timeline.observeSource(timing(48, 0), at, mapDeviceFrames = true)
            timeline.observeSource(timing(1968, 40), at + 40_000_000, mapDeviceFrames = true)
            val right = timing(3888, 80)
            assertNotNull(timeline.observeSource(right, at + 80_000_000, mapDeviceFrames = true).point?.bracket)
            assertTrue(timeline.retainDeviceBracket(right, at + 100_000_000))
            assertFalse(timeline.retainDeviceBracket(if (transition > 0) timing(4848, 100) else timing(3988, 100),
                at + 100_000_000))
            assertNull(timeline.observeSource(timing(4848, 100), at + 100_000_000,
                mapDeviceFrames = true).point?.bracket)
        }
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        timeline.write(true, 2, 8000, originalSourceStartUnits = 1_000_000L * rate) { 16000 }
        fun timing(frame: Long, ms: Long) = AudioOutputTiming(rate, 8000, 8000,
            frame, frame, 0, AudioClockSource.TIMESTAMP, timestampAtNs = at + ms * 1_000_000,
            qualifiedTimestampFrames = frame)
        timeline.observeSource(timing(48, 0), at, mapDeviceFrames = true)
        val right = timing(2928, 60)
        timeline.observeSource(right, at + 60_000_000, mapDeviceFrames = true)
        assertTrue(timeline.retainDeviceBracket(right, at + 100_000_000))
        assertTrue(timeline.retainDeviceBracket(right, at + 100_000_001))
        val continued = timeline.observeSource(timing(5808, 120), at + 120_000_000,
            mapDeviceFrames = true).point
        assertEquals(2928L, checkNotNull(continued?.bracket).leftFrame)
    }

    @Test fun sameNativeSampleCanAcquireMappingWithoutDiscardingVideoHistory() {
        val rate = 48_000
        val origin = 1_000_000L
        val at = 1_000_000_000L
        val audio = Any()
        val video = Any()
        val led = AudioLedPresentation(estimated = true, androidEstimated = true).apply {
            install(1, video)
            install(2, audio)
        }
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        timeline.write(true, 2, 4800, originalSourceStartUnits = origin * rate) { 9600 }
        fun publish(frame: Long, stamp: Long, mapped: Boolean) {
            val timing = AudioOutputTiming(rate, 4800, 4800, frame, frame, 0, AudioClockSource.TIMESTAMP,
                timestampAtNs = stamp, qualifiedTimestampFrames = frame)
            led.publish(audio, checkNotNull(timeline.observeSource(timing, stamp, mapDeviceFrames = mapped).point))
        }
        publish(480, at, false)
        publish(2400, at + 40_000_000, false)
        assertTrue(led.sourceAvailable(video, at + 90_000_000))
        publish(2400, at + 40_000_000, true)
        assertTrue(led.sourceAvailable(video, at + 90_000_000))
        publish(4320, at + 80_000_000, true)
        val clock = VideoSchedulingClock(0, at + 140_000_000, 0, origin)
        assertTrue(led.schedule(origin + 70_000, clock, false, false).due)
        assertFalse(led.schedule(origin + 70_001, clock, false, false).due)
    }

    @Test fun advancingFirstMappedAnchorKeepsHistoricalPlainBracketButCannotBridgeTransition() {
        val rate = 48_000
        val origin = 1_000_000L
        val at = 1_000_000_000L
        val audio = Any()
        val video = Any()
        val led = AudioLedPresentation(estimated = true, androidEstimated = true).apply {
            install(1, video)
            install(2, audio)
        }
        val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
        timeline.write(true, 2, 6720, originalSourceStartUnits = origin * rate) { 13440 }
        fun publish(ms: Long, sourceMs: Long, mapped: Boolean) {
            val stamp = at + ms * 1_000_000
            val frame = sourceMs * 48
            val timing = AudioOutputTiming(rate, 6720, 6720, frame, frame, 0, AudioClockSource.TIMESTAMP,
                timestampAtNs = stamp, qualifiedTimestampFrames = frame)
            led.publish(audio, checkNotNull(timeline.observeSource(timing, stamp, mapDeviceFrames = mapped).point))
        }
        fun clock(nowMs: Long) = VideoSchedulingClock(0, at + nowMs * 1_000_000, 0, origin)
        fun schedule(pts: Long, nowMs: Long) = led.schedule(pts, clock(nowMs), false, false)
        fun admit(pts: Long, nowMs: Long) =
            led.admit(video, pts, AudioLedPresentation.Mode.AUDIO, false, false, clock(nowMs),
                { true }, { clock(nowMs).readAtNs })
        publish(0, 10, false)
        publish(40, 50, false)
        publish(60, 58, true)
        assertTrue(schedule(origin + 20_000, 90).due)
        assertFalse(schedule(origin + 20_001, 90).due)
        assertNotNull(admit(origin + 20_000, 90))
        assertNull(admit(origin + 20_001, 90))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, schedule(origin + 54_000, 130).mode)
        assertNull(admit(origin + 54_000, 130))
        publish(100, 98, true)
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, schedule(origin + 54_000, 130).mode)
        assertNull(admit(origin + 54_000, 130))
        assertTrue(schedule(origin + 78_000, 160).due)
        assertFalse(schedule(origin + 78_001, 160).due)
    }

    @Test fun mixedFrameAccountingCannotRaiseTheDestructiveRecoveryFloor() {
        val rate = 48_000
        val origin = 1_000_000L
        val at = 1_000_000_000L
        fun units(frame: Int) = origin * rate + frame * 1_000_000L
        for (ownsPlayback in listOf(false, true)) for (presented in listOf(48L, 72L)) {
            val timeline = AudioPresentationTimeline(rate, trackPlayedSource = true)
            val clock = PlaybackClock({ at }) {}.apply { audioOwnsPlayback = ownsPlayback }
            val source = clock.anchorObservedAudio(origin, rate)
            val stretch = StretchedSource(OriginalPcmInterval(units(120), units(360)),
                listOf(AccountedPcmInterval(OriginalPcmInterval(units(48), units(287)), 239)),
                listOf(AccountedPcmInterval(OriginalPcmInterval(units(48), units(360)), 312)),
                startsSplice = true)
            timeline.write(true, 2, 48, originalSourceStartUnits = units(0)) { 96 }
            timeline.write(true, 2, 240, sourceUnits = { stretch.accountedThrough(it, 240) },
                stretched = StretchedWrite(stretch, 0, 240)) { 480 }
            clock.submittedStretchedAudio(source)
            clock.audioWritten(7500)
            val timing = AudioOutputTiming(rate, 960, 288, presented, presented, 0, AudioClockSource.TIMESTAMP,
                timestampAtNs = at, qualifiedTimestampFrames = presented)
            val observation = timeline.observeSource(timing, at)
            val cutoff = observation.coverage?.takeIf { it.second }?.first?.endUnits?.div(rate)
            clock.observeAudio(source, timeline.presentedUs(presented), at, timing, presentedSourceCutoffUs = cutoff)
            if (presented == 72L) {
                assertEquals(origin + 1500, observation.point?.ptsUs)
                assertEquals(origin + 1650, clock.currentUs())
                assertNull(cutoff)
            } else assertEquals(origin + 1000, cutoff)
            // Both retirement orders must preserve exact proof only.
            if (ownsPlayback) clock.beginAudioRecovery()
            clock.detachObservedAudio(source)
            if (!ownsPlayback) clock.beginAudioRecovery()
            assertEquals(cutoff, clock.recoveryTrimPositionUs())
        }
    }

    @Test fun fixedTenPercentPreservesOriginalUnitsAndDrainsOnlyUnprocessedTail() {
        val rate = 48_000
        val processor = AudioBacklogStretcher(rate, 1)
        val input = ShortArray(235 * 792 + 17) { (sin(2 * PI * (it % 72) / 72) * 12000).toInt().toShort() }
        var accepted = 0
        var emitted = 0
        var consumedUnits = 0L
        var previousPts = -1L
        while (accepted < input.size) {
            val end = minOf(accepted + 983, input.size)
            val pcm = input.copyOfRange(accepted, end)
            val start = accepted * 1_000_000L
            val batch = processor.convert(AudioPcmBatch(pcm,
                listOf(MappedPcm(0, pcm.size, start / rate, pcm.size * 1_000_000L, start))), 1000)
            for (span in batch.spans) {
                assertTrue(span.ptsUs >= previousPts)
                previousPts = span.ptsUs
                span.stretched?.let {
                    assertNull(span.originalStartUnits)
                    assertTrue(it.audibleSupport.size >= 2)
                    assertEquals(span.sourceUnits, it.accountedThrough(span.frames, span.frames))
                }
                for (i in span.offsetFrames until span.offsetFrames + span.frames) {
                    // This tone has period equal to the splice offset and must stay phase-continuous.
                    assertEquals(input[emitted++], batch.samples[i])
                }
                consumedUnits += span.sourceUnits
            }
            accepted = end
            assertEquals(accepted * 1_000_000L, consumedUnits + processor.pendingUnits)
        }
        assertEquals(235 * 720, emitted)
        assertEquals(17_000_000L, processor.pendingUnits)
        val tail = processor.drain()
        assertArrayEquals(input.takeLast(17).toShortArray(), tail.samples)
        assertEquals(input.size * 1_000_000L, consumedUnits + tail.spans.sumOf { it.sourceUnits })
        assertEquals(0L, processor.pendingUnits)
        assertTrue(processor.drain().spans.isEmpty())
        // The ideal 350 ms residual reduction is crossed within one complete streaming hop.
        assertTrue(233L * (792 - 720) < 16_800)
        assertTrue(234L * (792 - 720) >= 16_800)
        assertEquals(3850, (16_800L * 11 * 1000 / rate).toInt())
    }

    @Test fun swrEmitsSeparateRegionsAndMarksMixedOutputWithoutChangingItsSourceAccounting() {
        val timeline = ResampledAudioTimeline(48_000)
        timeline.offer(2, 0, 0, 0)
        timeline.offer(3, 1000, 48_000_000, 1)
        val spans = timeline.output(3, 0)
        assertEquals(listOf(0L, 1L), spans.map { it.region })
        assertEquals(listOf(2_000_000L, 3_000_000L), spans.map { it.sourceUnits })
        timeline.offer(1, 2000, 96_000_000, 1)
        timeline.offer(1, 3000, 144_000_000, 2)
        val mixed = timeline.output(1, 0).single()
        assertNull(mixed.region)
        assertNull(mixed.originalStartUnits)
        assertEquals(2_000_000L, mixed.sourceUnits)
    }
}
