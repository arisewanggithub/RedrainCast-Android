package org.screencopy.receiver.media

import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AudioRefillPipelineTest {
    @Test fun fourContendedRouteSamplesFailOnlyThatRefillButConfirmedLossStaysInvalid() {
        var failures = 0
        val tracker = AudioCatchUpRouteTracker { failures++ }.apply { setActive(true) }
        val speaker = AudioCatchUpDevice(10, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        var contended = false
        var lost = false
        var samples = 0
        Fixture().use { f ->
            f.enableCatchUp()
            f.output.catchUpRouteQuery = {
                tracker.observe {
                    if (contended) {
                        samples++
                        assertNotNull(tracker.observe { listOf(speaker) })
                    }
                    if (lost) emptyList() else listOf(speaker)
                }
            }
            f.output.catchUpRouteInvalidatedQuery = { tracker.invalidated }
            f.packet(2880)
            f.step()
            assertTrue(checkNotNull(f.player.catchUpRefill).eligible)
            contended = true
            f.pump()
            assertEquals(4, samples)
            assertFalse(tracker.invalidated)
            assertFalse(checkNotNull(f.player.catchUpRefill).eligible)
            assertFalse(checkNotNull(f.player.catchUpRefill).qualified)
            assertEquals(0, failures)
            contended = false
            f.pump()
            assertTrue(checkNotNull(f.player.catchUpRefill).eligible)
            lost = true
            f.pump()
            assertTrue(tracker.invalidated)
            assertFalse(checkNotNull(f.player.catchUpRefill).eligible)
            lost = false
            f.pump()
            assertFalse(checkNotNull(f.player.catchUpRefill).eligible)
            assertEquals(1, failures)
        }
    }

    @Test fun completedSuffixChargeIsRefundedBeforeCatchUpReentryAtTheExactInputBudget() {
        Fixture().use { f ->
            f.prepareChargedSuffix()
            f.output.zeroAfter = Int.MAX_VALUE
            f.output.mix(f.output.buffered.toInt())
            f.advance(20_000_000)
            f.pump()
            assertEquals(480, f.retainedInputBytes())
            val storageBytes = AudioBacklogStretcher.retainedBytes(48_000, 2) * 3
            f.reserveInputBytes(1024 * 1024 - storageBytes)
            val remainingPcm = f.regulation().bufferedFrames
            assertTrue(remainingPcm in 120..(f.output.buffered - 480).toInt())
            f.output.mix(remainingPcm)
            f.advance(remainingPcm * 1_000_000_000L / 48_000)
            f.armCatchUpRateForCurrentRefill()
            f.pump()
            assertEquals(0, f.regulation().bufferedFrames)
            assertTrue(checkNotNull(f.player.catchUpRefill).qualified)
            assertTrue(checkNotNull(f.player.catchUpRefill).extraRate > 0)
            assertEquals(1024 * 1024, f.retainedInputBytes())
        }
    }

    @Test fun catchUpDebugRecordsAreRateLimitedAtTheExactOneSecondBoundary() {
        val records = CopyOnWriteArrayList<String>()
        val finalRecord = CountDownLatch(1)
        val finalAtNs = AtomicLong(Long.MIN_VALUE)
        Fixture(captureCatchUpRefill = false, diagnostic = { line ->
            if (line.contains("event=AUDIO_Q5_CATCH_UP")) {
                records.add(line)
                if (line.contains("at_ns=${finalAtNs.get()}")) finalRecord.countDown()
            }
        }).use { f ->
            f.enableCatchUp()
            f.output.catchUpRoute = null
            f.packet(2880)
            f.step()
            val firstAtNs = f.now()
            finalAtNs.set(firstAtNs + 1_000_000_000)
            repeat(9) {
                f.advance(100_000_000)
                f.pump()
            }
            f.advance(99_999_999)
            f.pump()
            f.advance(1)
            f.pump()
            assertNull(f.player.catchUpRefill)
            if (dev.redrain.cast.BuildConfig.DEBUG) {
                assertTrue(finalRecord.await(3, TimeUnit.SECONDS))
                assertEquals(2, records.size)
                assertTrue(records.first(), records.first().contains("at_ns=$firstAtNs"))
                assertTrue(records.last(), records.last().contains("at_ns=${finalAtNs.get()}"))
                assertTrue(records.last(), records.last().contains("guard=NO_ACTIVE_ROUTE"))
            } else {
                val dispatched = CountDownLatch(1)
                assertTrue(AudioDiagnosticReports.dispatcher.publishAction { dispatched.countDown() })
                assertTrue(dispatched.await(3, TimeUnit.SECONDS))
                assertTrue(records.isEmpty())
            }
        }
    }

    @Test fun configuredRefillsDoNotCaptureSnapshotsUnlessTheTestExplicitlyOptsIn() {
        Fixture(captureCatchUpRefill = false).use { f ->
            f.enableCatchUp()
            f.primeBurst()
            repeat(12) { f.realtimePacket(960) }
            assertNull(f.player.catchUpRefill)
            assertTrue(f.player.sourceSubmittedFrames > 0)
        }
    }

    @Test fun queuedSuffixKeepsItsOwnChargeAcrossNominalExitAndReentryUntilFiniteOutputDrainsIt() {
        Fixture().use { f ->
            f.prepareChargedSuffix()
            assertEquals(480, f.retainedInputBytes())
            f.beginCatchUp()
            assertTrue(f.retainedInputBytes() > 480)
            f.setPlayerField("stretcher", null)
            f.pump()
            assertEquals(480, f.retainedInputBytes())
            f.output.zeroAfter = Int.MAX_VALUE
            f.output.mix(f.output.buffered.toInt())
            f.advance(20_000_000)
            f.pump()
            assertTrue(f.regulation().bufferedFrames > 120)
            assertEquals(480, f.retainedInputBytes())
            f.output.mix(f.output.buffered.toInt())
            f.advance(20_000_000)
            f.pump()
            assertEquals(0, f.regulation().bufferedFrames)
            assertEquals(0, f.retainedInputBytes())
            val bound = maxConvertedPcmFrames(48_000)
            assertEquals((bound * 2 + 1..(bound + 120) * 2).map(Int::toShort),
                f.output.samples.takeLast(240))
            f.beginCatchUp()
        }
    }

    @Test fun audioWriteFailureAndRetirementClearQueuedSuffixCharges() {
        val f = Fixture()
        try {
            f.prepareChargedSuffix()
            assertEquals(480, f.retainedInputBytes())
            f.output.zeroAfter = Int.MAX_VALUE
            f.output.mix(f.output.buffered.toInt())
            f.advance(20_000_000)
            f.output.failNextWrite = true
            val failure = assertThrows(InvocationTargetException::class.java) { f.pump() }
            assertTrue(failure.cause is PlaybackException)
        } finally {
            f.close()
        }
        assertEquals(0, f.retainedInputBytes())
        assertEquals(0, f.regulation().bufferedFrames)
    }

    @Test fun lowNativePaddingSettlesStagedPcmOverflowAndRetainedTailBeforeSilence() {
        for (overflowFrames in listOf(0, 60)) Fixture().use { f ->
            f.enableCatchUp()
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(60_000_000)
            f.skipStartupCatchup()
            f.beginCatchUp()
            val prefix = ShortArray(80 * 2) { (1000 + it).toShort() }
            f.regulator().stageBatch(prefix,
                listOf(MappedPcm(0, 80, 1_060_000, 80_000_000, 50_880_000_000)), active = true)
            val suffix = ShortArray(overflowFrames * 2) { (2000 + it).toShort() }
            if (overflowFrames > 0) {
                f.setChargedOverflow(suffix, listOf(MappedPcm(0, overflowFrames,
                    1_061_666, overflowFrames * 1_000_000L, 50_960_000_000)))
            }
            val tail = ShortArray(220 * 2) { (3000 + it).toShort() }
            val processor = AudioPlayer::class.java.getDeclaredField("stretcher")
                .apply { isAccessible = true }.get(f.player) as AudioBacklogStretcher
            assertTrue(processor.convert(AudioPcmBatch(tail,
                listOf(MappedPcm(0, 220, 1_062_916, 220_000_000, 51_020_000_000))), 300).spans.isEmpty())
            val before = f.output.samples.size
            f.pump(allowSilence = true)
            assertEquals((prefix + suffix + tail).toList(), f.output.samples.drop(before))
            assertEquals(0L, f.regulation().silenceFrames)
            assertEquals(0, f.regulation().bufferedFrames)
            assertEquals(0L, checkNotNull(f.player.catchUpRefill).retainedSourceUnits)
            assertFalse(f.regulator().hasStagedBatch)
            f.pump(allowSilence = true)
            assertEquals(before + prefix.size + suffix.size + tail.size, f.output.samples.size)
        }
    }

    @Test fun admissionAfterTimeSamplingDoesNotCancelCatchUpButFutureAdmissionStillDoes() {
        Fixture().use { f ->
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            f.duringConversion = {
                f.duringClockRead = {
                    f.advance(1)
                    f.packet(1, 1_000_000 + f.streamFrames * 1_000_000L / 48_000)
                }
            }
            f.realtimePacket(960)
            assertTrue(checkNotNull(f.player.catchUpRefill).extraRate > 0)
            assertTrue(checkNotNull(f.player.catchUpRefill).qualified)
            TrackWorker::class.java.getDeclaredField("lastAudioAdmissionNs")
                .apply { isAccessible = true }.set(f.player, f.now() + 1)
            f.pump()
            assertFalse(checkNotNull(f.player.catchUpRefill).qualified)
            assertEquals(0, checkNotNull(f.player.catchUpRefill).extraRate)
        }
    }

    @Test fun emptyAcceptedStretchConversionRefreshesActivityWithoutChangingTarget() {
        Fixture().use { f ->
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            val before = checkNotNull(f.player.catchUpRefill)
            f.zeroNextConversion = true
            f.realtimePacket(1, mix = 960)
            val after = checkNotNull(f.player.catchUpRefill)
            assertEquals(before.targetFrames, after.targetFrames)
            assertEquals(before.retainedSourceUnits, after.retainedSourceUnits)
            val adaptive = AudioRegulator::class.java.getDeclaredField("adaptive")
                .apply { isAccessible = true }.get(f.regulator())
            val activity = AudioAdaptiveBufferController::class.java.getDeclaredField("activityAtNs")
                .apply { isAccessible = true }.get(adaptive)
            assertEquals(f.now(), activity)
            assertFalse(f.regulator().hasStagedBatch)
        }
    }

    @Test fun splitStagingRetainsOnlyThePrefixAndCopiesOnlyTheReservedSuffix() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.skipStartupCatchup()
            f.beginCatchUp()
            val bound = maxConvertedPcmFrames(48_000)
            val samples = ShortArray((bound + 120) * 2) { (it + 1).toShort() }
            f.stageCatchUpBatch(AudioPcmBatch(samples,
                listOf(MappedPcm(0, bound + 120, 1_060_000,
                    (bound + 120) * 1_000_000L, 50_880_000_000))))
            val prefix = checkNotNull(f.regulator().peek(Int.MAX_VALUE))
            assertEquals(bound * 2, prefix.samples.size)
            assertArrayEquals(samples.copyOf(bound * 2), prefix.samples)
            assertNotSame(samples, prefix.samples)
            assertArrayEquals(samples.copyOfRange(bound * 2, samples.size),
                f.catchUpScratch().copyOf(240))
            f.regulator().consumed(bound)
            f.regulator().finishRefill(f.now(), active = false)
            f.stageCatchUpOverflow()
            val suffix = checkNotNull(f.regulator().peek(Int.MAX_VALUE))
            assertEquals(240, suffix.samples.size)
            assertArrayEquals(samples.copyOfRange(bound * 2, samples.size), suffix.samples)
            assertNotSame(f.catchUpScratch(), suffix.samples)
        }
    }

    @Test fun defaultMultipleSinksKeepOrdinaryDriftCompensation() {
        Fixture().use { f ->
            f.output.catchUpRoute = AudioCatchUpRoute(AudioDeviceInfo.TYPE_UNKNOWN, 1, deviceCount = 2)
            f.primeBurst()
            repeat(12) { f.realtimePacket(960) }
            assertTrue(f.regulation().bufferedFrames >= 8640)
            assertTrue(f.player.sourceSubmittedFrames > 0)
            assertTrue(f.resampler.compensations.isNotEmpty())
            val refill = checkNotNull(f.player.catchUpRefill)
            assertFalse(refill.eligible)
            assertEquals(0, refill.extraRate)
        }
    }

    @Test fun defaultIndependentOpusOnUsbUsesLiveReserveAndCancelsOnHeadPublicationStall() {
        Fixture(codec = "opus").use { f ->
            f.output.catchUpRoute = AudioCatchUpRoute(AudioDeviceInfo.TYPE_USB_HEADSET, 1)
            f.buildCatchUpBacklog()
            assertTrue(checkNotNull(f.player.catchUpRefill).qualified)
            f.advance(75_000_000)
            f.pump()
            f.output.mix(3600)
            f.realtimePacket(960, mix = 0)
            val blocked = checkNotNull(f.player.catchUpRefill)
            assertTrue(blocked.eligible)
            assertFalse(blocked.qualified)
            assertEquals(0, blocked.extraRate)
            assertTrue(f.output.speedChanges.all { it == 1f })
        }
    }

    @Test fun sampledAudioStatisticsCarryTheActiveQ5RequestOnlyWhileFreshAndVisible() {
        Fixture().use { f ->
            val demand = AtomicLong()
            f.player.useStatisticsDemand(demand)
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            val expected = checkNotNull(f.player.catchUpRefill).extraRate
            assertTrue(expected > 0)
            val atMs = f.now() / 1_000_000
            assertNull(f.player.audioStatistics)
            demand.set(1)
            f.pump()
            assertEquals(expected, checkNotNull(f.player.sampleAudioStatistics(atMs, 1)).requestedQ5ExtraBasisPoints)
            assertNull(f.player.sampleAudioStatistics(atMs + 1001, 1))
            demand.set(3)
            assertNull(f.player.sampleAudioStatistics(atMs, 3))
        }
    }

    @Test fun catchUpSafetyCancellationPlaysRetainedTailOnceBeforeNewPcm() {
        for (windows in listOf(false, true)) for ((retained, next) in listOf(300 to 180, 700 to 5760)) {
            Fixture(estimatedSourceClock = windows, windowsEstimatedSourceClock = windows).use { f ->
                f.enableCatchUp()
                f.output.provideAudibleProof = windows
                f.buildCatchUpBacklog()
                f.realtimePacket(960) // Emit an accelerated window before leaving a pending tail.
                val alreadyPending = (checkNotNull(f.player.catchUpRefill).retainedSourceUnits / 1_000_000).toInt()
                assertTrue(alreadyPending in 1 until retained)
                f.realtimePacket(retained - alreadyPending)
                val before = checkNotNull(f.player.catchUpRefill)
                assertTrue(before.extraRate > 0)
                val tail = (before.retainedSourceUnits / 1_000_000).toInt()
                assertEquals(retained, tail)
                val tailStart = f.streamFrames - tail
                // Move the clock beyond the head guard after pre-refill but before stretching this input.
                f.duringConversion = { f.advance(100_000_001) }
                f.realtimePacket(next)
                val cancelled = checkNotNull(f.player.catchUpRefill)
                assertEquals(0, cancelled.extraRate)
                assertNull(cancelled.slowdownCap)
                assertEquals(0L, cancelled.retainedSourceUnits)
                assertEquals(0L, cancelled.transitionDiscardedSourceUnits)
                f.step() // Settle the second staged batch if nominal drain exceeded the staging bound.
                f.flushNative()
                val expected = (tailStart * 2 until f.streamFrames * 2).map(Int::toShort)
                assertEquals(expected, f.output.samples.takeLast(expected.size))
                val suffixStart = f.output.samples.size - expected.size
                assertEquals(1, (maxOf(0, suffixStart - 3200)..suffixStart).count { start ->
                    start + expected.size <= f.output.samples.size && f.output.samples[start] == expected.first() &&
                        f.output.samples.subList(start, start + expected.size) == expected
                })
                assertEquals(f.player.processedSourceFrames * 1_000_000, f.player.sourceSubmittedUnits +
                    checkNotNull(f.player.catchUpRefill).trimmedSourceUnits)
                assertEquals(listOf(AudioCompensation(0, 0)), f.resampler.compensations)
                assertTrue(f.output.speedChanges.isEmpty())
            }
        }
    }

    @Test fun aSourceBoundaryAtOneMicrosecondDiscardsPendingTailRatherThanReplayingIt() {
        for (windows in listOf(false, true))
        Fixture(estimatedSourceClock = windows, windowsEstimatedSourceClock = windows).use { f ->
            f.enableCatchUp()
            f.output.provideAudibleProof = windows
            f.buildCatchUpBacklog()
            f.realtimePacket(120)
            val pending = checkNotNull(f.player.catchUpRefill).retainedSourceUnits
            assertTrue(pending > 0)
            f.realtimePacket(180, discontinuityUs = 1)
            val reset = checkNotNull(f.player.catchUpRefill)
            assertEquals(0, reset.extraRate)
            assertEquals(0L, reset.retainedSourceUnits)
            assertEquals(pending, reset.transitionDiscardedSourceUnits)
            f.flushNative()
            assertEquals(f.player.processedSourceFrames * 1_000_000,
                f.player.sourceSubmittedUnits + reset.trimmedSourceUnits + pending)
        }
    }

    @Test fun delayedMixedSwrSpanBypassesInsteadOfFeedingEitherSourceRegion() {
        Fixture().use { f ->
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            f.realtimePacket(120)
            val pending = checkNotNull(f.player.catchUpRefill).retainedSourceUnits
            assertTrue(pending > 0)

            f.zeroNextConversion = true
            f.realtimePacket(48)
            assertEquals(pending, checkNotNull(f.player.catchUpRefill).retainedSourceUnits)
            assertEquals(48, f.player.retainedSourceFrames)
            val marker = f.streamFrames * 2
            f.limitNextConvertedFrames = 1
            f.realtimePacket(180, discontinuityUs = 1)
            val reset = checkNotNull(f.player.catchUpRefill)
            assertFalse(reset.qualified)
            assertEquals(0, reset.extraRate)
            assertEquals(pending, reset.transitionDiscardedSourceUnits)
            assertEquals(0, f.player.retainedSourceFrames)
            f.flushNative()
            assertEquals(listOf(marker.toShort(), (marker + 1).toShort()), f.output.samples.takeLast(2))
            assertEquals(f.player.processedSourceFrames * 1_000_000,
                f.player.sourceSubmittedUnits + reset.trimmedSourceUnits + pending)
        }
    }

    @Test fun replacementRouteAndProofPathsNeverCarryCatchUpEligibility() {
        Fixture().use { f ->
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            f.output.catchUpRoute = AudioCatchUpRoute(2, 2)
            f.realtimePacket(960)
            assertFalse(checkNotNull(f.player.catchUpRefill).eligible)
            assertEquals(0, checkNotNull(f.player.catchUpRefill).extraRate)
        }

        val baseline = Fixture().use { f ->
            f.primeBurst()
            repeat(10) { f.realtimePacket(960) }
            f.resampler.compensations.toList().also { assertTrue(it.isNotEmpty()) }
        }
        Fixture(sourceClockQualified = true).use { f ->
            f.output.catchUpRouteQuery = { error("Exact-clock path must not query the catch-up route") }
            f.primeBurst()
            repeat(10) { f.realtimePacket(960) }
            assertNull(f.player.catchUpRefill)
            assertEquals(baseline, f.resampler.compensations)
        }
    }

    @Test fun defaultAndroidEstimatedPcmAndMappedOpusDrainQ5WhileVideoFollowsPresentedSource() {
        for ((codec, deviceType) in listOf("pcm" to AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            "opus" to AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)) {
            verifyEstimatedCatchUp(codec, deviceType)
        }
    }

    @Test fun windowsV2PcmAndMappedOpusDrainQ5AndReanchorWithoutIndependentFallback() {
        for (codec in listOf("pcm", "opus"))
            verifyEstimatedCatchUp(codec, AudioDeviceInfo.TYPE_USB_HEADSET, windows = true)
    }

    @Test fun windowsV2VideoRequiresNativeMappingEvenWhenRouteCannotEnableQ5() {
        Fixture(estimatedSourceClock = true, windowsEstimatedSourceClock = true).use { f ->
            val video = Any()
            val led = AudioLedPresentation(estimated = true, windowsEstimated = true).apply {
                install(1, video)
                install(2, f.player)
            }
            f.player.audioLedPresentation = led
            f.output.catchUpRoute = AudioCatchUpRoute(AudioDeviceInfo.TYPE_UNKNOWN, 1, deviceCount = 2)
            f.output.provideAudibleProof = true
            f.primeBurst()
            repeat(12) { f.realtimePacket(960) }
            fun mode() = led.schedule(1_000_000, VideoSchedulingClock(0, f.now(), 0, 1_000_000),
                false, false).mode
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
            assertFalse(checkNotNull(f.player.catchUpRefill).eligible)
            assertEquals(0, checkNotNull(f.player.catchUpRefill).extraRate)
            f.output.provideAudibleProof = false
            f.realtimePacket(960)
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, mode())
        }
    }

    @Test fun outOfBandMappedCadenceFailureRevokesVideoAndQ5BeforeAnotherRefill() {
        Fixture(estimatedSourceClock = true, windowsEstimatedSourceClock = true).use { f ->
            val video = Any()
            val led = AudioLedPresentation(estimated = true, windowsEstimated = true).apply {
                install(1, video)
                install(2, f.player)
            }
            f.player.audioLedPresentation = led
            f.output.provideAudibleProof = true
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            repeat(5) { f.realtimePacket(960) }
            fun schedule() = VideoSchedulingClock(0, f.now(), 0, 1_000_000)
            assertEquals(AudioLedPresentation.Mode.AUDIO,
                led.schedule(1_000_000, schedule(), false, false).mode)
            assertTrue(f.catchUpRate() > 0)
            f.output.mix(100)
            f.advance(20_000_000)
            f.observeUnderruns()
            assertEquals(0, f.catchUpRate())
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO,
                led.schedule(1_000_000, schedule(), false, false).mode)
            assertNull(led.admit(video, 1_000_000, AudioLedPresentation.Mode.AUDIO,
                false, false, schedule(), { true }, f::now))
        }
    }

    @Test fun windowsRawGapCannotReenterQ5FromOldRegionEvenBeyondEntryDwell() {
        Fixture(estimatedSourceClock = true, windowsEstimatedSourceClock = true).use { f ->
            f.output.provideAudibleProof = true
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            assertTrue(f.regulation().bufferedFrames > 10 * 960)
            f.realtimePacket(120)
            val pending = checkNotNull(f.player.catchUpRefill).retainedSourceUnits
            assertTrue(pending > 0)
            f.realtimePacket(960, discontinuityUs = 1)
            assertEquals(pending, checkNotNull(f.player.catchUpRefill).transitionDiscardedSourceUnits)
            repeat(8) {
                f.realtimePacket(960, discontinuityUs = 1)
                val refill = checkNotNull(f.player.catchUpRefill)
                assertFalse(refill.qualified)
                assertEquals(0, refill.extraRate)
            }
            var reentered = false
            repeat(80) {
                f.realtimePacket(960, discontinuityUs = 1)
                if (checkNotNull(f.player.catchUpRefill).extraRate > 0) reentered = true
            }
            assertTrue("Fresh native pair in the new input region never reanchored Q5", reentered)
            assertEquals(pending, checkNotNull(f.player.catchUpRefill).transitionDiscardedSourceUnits)
        }
    }

    @Test fun duplicateQ5LeftExpiryKeepsFinalVideoAdmissionAndNextNativeBracket() {
        Fixture(estimatedSourceClock = true, windowsEstimatedSourceClock = true).use { f ->
            val video = Any()
            val led = AudioLedPresentation(estimated = true, windowsEstimated = true).apply {
                install(1, video)
                install(2, f.player)
            }
            f.player.audioLedPresentation = led
            f.output.provideAudibleProof = true
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            val left = checkNotNull(f.mappedSource())
            f.realtimePacket(960, mix = 2880)
            val right = checkNotNull(f.mappedSource())
            val bracket = checkNotNull(right.bracket)
            assertEquals(left.deviceFrame, bracket.leftFrame)
            assertEquals(60_000_000L, right.timestampNs - left.timestampNs)
            assertTrue(f.catchUpRate() > 0)
            f.advance(41_000_000)
            f.output.positionAgeNs = 41_000_000
            val pts = bracket.resolve(21_000_000, 60_000_000)
            fun schedule() = VideoSchedulingClock(0, f.now(), 0, 1_000_000)
            f.observeUnderruns() // Same native sample; only Q5's left anchor is older than 100 ms.
            assertEquals(0, f.catchUpRate())
            assertEquals(AudioLedPresentation.Mode.AUDIO, led.schedule(pts, schedule(), false, false).mode)
            assertEquals(f.now(), led.admit(video, pts, AudioLedPresentation.Mode.AUDIO,
                false, false, schedule(), { true }, f::now))
            f.output.positionAgeNs = 0
            f.output.mix(2880)
            f.advance(19_000_000)
            f.pump()
            val continued = checkNotNull(f.mappedSource())
            assertEquals(right.deviceFrame, checkNotNull(continued.bracket).leftFrame)
            assertEquals(60_000_000L, continued.timestampNs - right.timestampNs)
            assertTrue(checkNotNull(f.player.catchUpRefill).qualified)
            assertEquals(f.now(), led.admit(video, pts, AudioLedPresentation.Mode.AUDIO,
                false, false, schedule(), { true }, f::now))
        }
    }

    private fun verifyEstimatedCatchUp(codec: String, deviceType: Int, windows: Boolean = false) {
        Fixture(maximumWrite = 137, estimatedSourceClock = true, windowsEstimatedSourceClock = windows,
            codec = codec).use { f ->
            val video = Any()
            val led = AudioLedPresentation(estimated = true, windowsEstimated = windows,
                androidEstimated = !windows).apply {
                install(1, video)
                install(2, f.player, f.player.supportsAndroidInterpolation)
            }
            fun schedulingClock() = VideoSchedulingClock(0, f.now(), 0, 1_000_000)
            fun mode() = led.schedule(1_000_000, schedulingClock(), false, false).mode
            f.player.audioLedPresentation = led
            f.output.catchUpRoute = AudioCatchUpRoute(deviceType, 1)
            f.output.provideAudibleProof = true
            f.buildCatchUpBacklog()
            val before = checkNotNull(f.player.catchUpRefill)
            val beforeDropped = f.regulation().droppedFrames
            repeat(30) { index ->
                f.realtimePacket(960)
                if (index >= 10) assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
            }
            val after = checkNotNull(f.player.catchUpRefill)
            assertTrue(after.extraRate > 0)
            assertTrue("Q5 did not drain: $before -> $after", before.bufferedFrames - after.bufferedFrames > 480)
            assertEquals(beforeDropped, f.regulation().droppedFrames)
            assertEquals(0, f.output.underrunCount)
            assertEquals(0L, f.regulation().silenceFrames)
            assertTrue(f.output.speedChanges.all { it == 1f })

            f.output.provideAudibleProof = false
            f.advance(20_000_000)
            f.observeUnderruns()
            f.pump()
            assertEquals(0, checkNotNull(f.player.catchUpRefill).extraRate)
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, mode())
            assertNull(led.admit(video, 1_000_000, AudioLedPresentation.Mode.AUDIO, false, false,
                schedulingClock(), { true }, f::now))
            assertFalse(led.admitCatchup(video, 1_000_000, 1_000_001, schedulingClock(),
                AudioLedPresentation.Mode.AUDIO, false, { true }, f::now))

            f.output.provideAudibleProof = true
            f.realtimePacket(960)
            val firstReanchor = checkNotNull(f.player.catchUpRefill)
            assertTrue(firstReanchor.eligible)
            assertFalse(firstReanchor.qualified)
            assertEquals(0, firstReanchor.extraRate)
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, mode())
            repeat(5) { f.realtimePacket(960) }
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
            if (windows) {
                f.output.positionAgeNs = 100_000_001
                f.realtimePacket(960)
                assertFalse(checkNotNull(f.player.catchUpRefill).qualified)
                assertEquals(0, checkNotNull(f.player.catchUpRefill).extraRate)
                assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, mode())
                f.output.positionAgeNs = 0
                repeat(10) { f.realtimePacket(960) }
                assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
                f.advance(80_000_001)
                f.realtimePacket(960, mix = 0)
                assertEquals(0, checkNotNull(f.player.catchUpRefill).extraRate)
                assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, mode())
                repeat(10) { f.realtimePacket(960) }
                assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
            }
        }
    }

    @Test fun legacyPcmRecoveryRejectsLatePacketAndAdmitsTimelyPacketOrFailsAtOriginalDeadline() {
        for (hasTimelyPacket in listOf(false, true)) Fixture().use { f ->
            val source = f.clock.anchorObservedAudio(1_000_000, 48_000)
            f.clock.submittedStretchedAudio(source)
            f.clock.audioWritten(400_000)
            f.clock.observeAudio(source, 400_000, f.now())
            f.clock.beginAudioRecovery()
            f.clock.detachObservedAudio(source)
            f.player.recoveryCutoffUs = 1_000_000
            assertNull(f.clock.recoveryTrimPositionUs())
            assertTrue(checkNotNull(f.clock.currentUs()) > 1_250_000)
            f.packet(960, 1_000_000)
            f.stepWithClockReadBudget()
            assertEquals(0L, f.player.sourceSubmittedFrames)
            assertEquals(0L, f.player.processedSourceFrames)
            if (hasTimelyPacket) {
                f.packet(960, 1_400_000, firstSample = 750)
                f.step()
                assertEquals(960L, f.player.sourceSubmittedFrames)
                assertEquals(750.toShort(), f.output.samples.first())
            } else {
                f.advance(9_999_999_999)
                f.step()
                f.advance(1)
                val error = assertThrows(InvocationTargetException::class.java) { f.step() }.targetException
                assertTrue(error is PlaybackException)
                assertTrue(checkNotNull(error.message).contains("no usable source audio"))
                assertEquals(0L, f.player.sourceSubmittedFrames)
            }
        }
    }

    @Test fun ordinaryExitKeepsHighTargetButDoesNotRebuildBacklogAndGuardFailureRestoresDrift() {
        Fixture().use { f ->
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            var steps = 0
            while (checkNotNull(f.player.catchUpRefill).extraRate > 40 && steps++ < 550)
                f.realtimePacket(960)
            val beforeExit = checkNotNull(f.player.catchUpRefill)
            assertTrue(beforeExit.extraRate in 1..40)
            if (beforeExit.retainedSourceUnits == 0L) f.realtimePacket(1, mix = 0)
            f.output.mix(960)
            f.advance(20_000_000)
            f.pump()
            val nominal = checkNotNull(f.player.catchUpRefill)
            assertEquals(0, nominal.extraRate)
            assertTrue(nominal.retainedSourceUnits > 0)
            assertNull(nominal.slowdownCap)
            f.step()
            val exit = checkNotNull(f.player.catchUpRefill)
            assertEquals(0, exit.extraRate)
            assertEquals(7200, exit.slowdownCap)
            assertEquals(24_000, exit.targetFrames)
            assertEquals(0L, exit.retainedSourceUnits)
            assertEquals(0L, exit.transitionDiscardedSourceUnits)
            val releasedAt = f.resampler.compensations.size
            repeat(45) {
                f.realtimePacket(1200)
                f.realtimePacket(720)
            }
            val steady = checkNotNull(f.player.catchUpRefill)
            assertEquals(24_000, steady.targetFrames)
            assertEquals(7200, steady.slowdownCap)
            assertEquals(0, steady.extraRate)
            assertTrue(f.resampler.compensations.drop(releasedAt).all { it.samples < 3840 })
            assertEquals(0, f.output.underrunCount)
            assertEquals(0L, f.regulation().silenceFrames)

            f.output.positionAgeNs = 100_000_001
            f.realtimePacket(960)
            assertNull(checkNotNull(f.player.catchUpRefill).slowdownCap)
            f.output.positionAgeNs = 0
            repeat(60) { f.realtimePacket(960) }
            assertEquals(AudioCompensation(3840, 192000), f.resampler.compensations.last())
        }
    }

    @Test fun retiringAnOutputEpochDiscardsOnlyUnrepresentedTail() {
        val f = Fixture()
        f.use {
            f.enableCatchUp()
            f.buildCatchUpBacklog()
            f.realtimePacket(120)
            assertTrue(checkNotNull(f.player.catchUpRefill).retainedSourceUnits > 0)
        }
        assertEquals(checkNotNull(f.player.catchUpRefill).retainedSourceUnits,
            f.player.transitionDiscardedSourceUnits)
    }

    @Test fun oldGeneratedSilencePreventsQualificationEvenAfterSourceRefillsBehindIt() {
        Fixture(maximumWrite = 96).use { f ->
            f.enableCatchUp()
            f.realtimePacket(2880, mix = 0)
            f.output.mix(2880)
            f.advance(60_000_000)
            f.pump(allowSilence = true)
            assertEquals(96L, f.regulation().silenceFrames)
            f.realtimePacket(2880, mix = 24)
            val behindSilence = checkNotNull(f.player.catchUpRefill)
            assertTrue(behindSilence.acceptedSourceFrames >= 480)
            assertTrue(behindSilence.eligible)
            assertFalse(behindSilence.qualified)
            f.output.mix(24)
            f.advance(500_000)
            f.pump()
            assertFalse(checkNotNull(f.player.catchUpRefill).qualified)
            f.output.mix(48)
            f.advance(1_000_000)
            f.pump()
            assertTrue(checkNotNull(f.player.catchUpRefill).qualified)
        }
    }

    @Test fun qualifiedGeneratedPaddingRevokesVideoClockButSilentSourceKeepsIt() {
        Fixture(sourceClockQualified = true).use { f ->
            val pts = 1_000_000L
            val sourceEnd = pts + 10_000
            val led = AudioLedPresentation().apply { install(2, f.player) }
            f.player.audioLedPresentation = led
            val proofs = mutableListOf<Long>()
            f.player.onAudibleSource = { proofs.add(it) }
            fun mode() = led.schedule(sourceEnd, VideoSchedulingClock(0, f.now(), 0, sourceEnd),
                recovery = false, first = false).mode

            f.player.offer(AccessUnit(pts, ByteArray(480 * 4)))
            f.step()
            assertEquals(480L, f.player.sourceSubmittedFrames)
            f.output.mix(480)
            f.advance(10_000_000)
            f.output.provideAudibleProof = true
            f.pump(allowSilence = true)
            assertEquals(720L, f.output.submitted)
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
            assertEquals(listOf(pts), proofs)

            f.output.mix(1)
            f.advance(20_834)
            f.output.provideAudibleProof = false
            f.pump()
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())

            f.output.provideAudibleProof = true
            f.pump()
            assertEquals(AudioLedPresentation.Mode.INDEPENDENT, mode())
            assertEquals(sourceEnd, f.clock.cachedAudioDiscardCutoffUs())
            assertEquals(listOf(pts), proofs)

            f.player.offer(AccessUnit(sourceEnd, ByteArray(480 * 4)))
            f.step()
            f.output.mix(240)
            f.advance(5_000_000)
            f.pump()
            assertEquals(AudioLedPresentation.Mode.AUDIO, mode())
        }
    }

    @Test fun recoveryExitBacklogUsesCapacityFreedDuringConversionNotProjectedPressure() {
        val cases = listOf(0 to false, 96 to false, 3000 to false, 0 to true)
        for ((drained, zeroOutput) in cases) Fixture(recovering = true).use { f ->
            f.player.recoveryCutoffUs = 1_000_000
            f.packet(2880)
            f.packet(5760, 1_060_000, 5760)
            f.step()
            f.step()
            assertTrue(f.player.preservingRecovery)
            assertEquals(4719, f.regulation().bufferedFrames)

            f.output.mix(3000)
            f.advance(62_500_000)
            f.packet(5760, 1_180_000, 17280)
            f.step()
            assertEquals(8640L, f.player.recoverySourceBoundary)
            assertTrue(f.player.preservingRecovery)
            assertEquals(7479, f.regulation().bufferedFrames)

            f.output.mix(1719)
            f.advance(35_812_500)
            f.pump()
            assertFalse(f.player.preservingRecovery)
            assertEquals(5760, f.regulation().bufferedFrames)
            assertEquals(8640L, f.player.sourceSubmittedFrames)
            f.pump() // First active head baseline after the recovery observation reset.

            f.output.mix(1)
            f.advance(20_833)
            val before = f.player.sourceSubmittedFrames
            f.duringConversion = {
                // The native mixer continues while the worker resamples. PRE refill can
                // service only one frame; POST refill services only the freed capacity.
                assertEquals(before + 1, f.player.sourceSubmittedFrames)
                assertEquals(5759, f.regulation().bufferedFrames)
                assertTrue(f.regulation().bufferedFrames > f.regulation().limitFrames)
                f.output.mix(drained)
                f.advance(drained * 1_000_000_000L / 48_000)
            }
            f.packet(960, 1_300_000, 28800)
            f.zeroNextConversion = zeroOutput
            f.step()
            val state = f.regulation()
            assertEquals(before + 1 + drained, f.player.sourceSubmittedFrames)
            assertEquals(if (zeroOutput) 960 else 0, f.player.retainedSourceFrames)
            assertEquals(if (drained == 3000 || zeroOutput) 2400 else 4800, state.targetFrames)
            assertEquals((if (zeroOutput) 5759 else 6719) - drained, state.bufferedFrames)
            assertEquals(0L, state.droppedFrames)
            assertEquals(0L, state.silenceFrames)
            assertEquals(0, f.output.underrunCount)
            assertEquals(f.player.processedSourceFrames,
                f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames +
                    f.player.retainedSourceFrames)
            assertEquals((0 until f.player.sourceSubmittedFrames.toInt() * 2).map(Int::toShort),
                f.output.samples)
            assertTrue(f.output.speedChanges.isEmpty())
            assertTrue(f.output.maximumBuffered <= 3921)
        }
    }

    @Test fun availableNativeCapacityDoesNotTurnANormalConversionIntoPressure() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(4800, 1_080_000)
            f.step()
            assertEquals(2400, f.regulation().targetFrames)
            assertEquals(879, f.regulation().bufferedFrames)
            assertEquals(0L, f.regulation().droppedFrames)
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun normalTwentyMillisecondCadenceKeepsStartupTargetWithFortyMillisecondHead() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000)
            f.step()
            repeat(40) { i ->
                if (i % 2 == 1) f.output.mix(1920)
                f.advance(20_000_000)
                f.packet(960, 1_161_687L + i * 20_000L)
                f.step()
                assertEquals(2400, f.regulation().targetFrames)
                assertEquals(if (i % 2 == 0) 960 else 0, f.regulation().bufferedFrames)
            }
            assertEquals(0L, f.regulation().droppedFrames)
            assertEquals(0L, f.regulation().silenceFrames)
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun regularTwentyMillisecondBatchesDoNotReboundAfterDownshift() {
        for (quantum in listOf(960, 1920)) Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(5760, 1_080_000, 7680)
            f.step()
            assertEquals(1839, f.regulation().bufferedFrames)
            f.advance(20_000_000)
            f.packet(3840, 1_200_000, 19200)
            f.step()
            assertEquals(5679, f.regulation().bufferedFrames)
            f.output.mix(1920)
            f.advance(20_000_000)
            f.packet(940, 1_280_000, 26880)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)
            assertEquals(4699, f.regulation().bufferedFrames)
            assertEquals(3921L, f.output.buffered)
            assertEquals(9681L, f.player.sourceSubmittedFrames)
            assertEquals(14_380L, f.player.processedSourceFrames)
            var downshifted = false
            var verifySoftPressure = false
            var sawSoftPressure = false
            repeat(1510) { i ->
                if (quantum == 960 || i % 2 == 1) {
                    if (quantum == 1920) assertEquals(5659, f.regulation().bufferedFrames)
                    f.output.mix(quantum)
                    assertEquals(3921L - quantum, f.output.buffered)
                }
                f.advance(20_000_000)
                f.packet(960, 1_299_583L + i * 20_000L, 28760 + i * 1920)
                f.step()
                val state = f.regulation()
                assertEquals(f.player.processedSourceFrames,
                    f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames)
                if (verifySoftPressure) {
                    assertEquals(5659, state.bufferedFrames)
                    assertEquals(6840, state.limitFrames)
                    assertTrue(state.bufferedFrames < state.limitFrames)
                    assertTrue(state.bufferedFrames + 1200 > state.limitFrames)
                    assertEquals(3600, state.targetFrames)
                    sawSoftPressure = true
                    verifySoftPressure = false
                }
                if (!downshifted && state.targetFrames == 3600) {
                    assertEquals(4699, state.bufferedFrames)
                    downshifted = true
                    verifySoftPressure = quantum == 1920
                }
                if (downshifted) assertEquals(3600, f.regulation().targetFrames)
            }
            assertTrue(downshifted)
            if (quantum == 1920) assertTrue(sawSoftPressure)
            assertEquals(3600, f.regulation().targetFrames)
            assertEquals(4699, f.regulation().bufferedFrames)
            assertEquals(0L, f.regulation().droppedFrames)
            assertEquals(0L, f.regulation().silenceFrames)
            assertEquals(0, f.output.underrunCount)
            assertEquals(f.player.sourceSubmittedFrames * 2, f.output.samples.size.toLong())
            assertTrue(f.output.samples.indices.all { f.output.samples[it] == it.toShort() })
            assertTrue(f.output.speedChanges.isEmpty())
        }
    }

    @Test fun onlyConfirmedPartialOrZeroWritesReducePressure() {
        for (acceptedWrites in listOf(0, 2)) {
            Fixture(maximumWrite = 96).use { f ->
                f.packet(2880)
                f.step()
                f.output.mix(2880)
                f.advance(20_000_000)
                f.packet(960, 1_060_000)
                f.step()
                f.output.mix(960)
                f.advance(20_000_000)
                val before = f.player.sourceSubmittedFrames
                f.output.zeroAfter = f.output.calls + acceptedWrites
                f.packet(5760, 1_080_000)
                f.step()
                assertEquals(before + acceptedWrites * 96L, f.player.sourceSubmittedFrames)
                assertEquals(5760 - acceptedWrites * 96, f.regulation().bufferedFrames)
                assertEquals(4800, f.regulation().targetFrames)
                assertEquals(0L, f.regulation().droppedFrames)
            }
        }
    }

    @Test fun refillDecisionUsesCompletionTimeForHeadFreshness() {
        for (delay in listOf(100_000_000L, 100_000_001L)) {
            Fixture(maximumWrite = 96).use { f ->
                f.packet(2880)
                f.step()
                f.output.mix(2880)
                f.advance(20_000_000)
                f.packet(960, 1_060_000)
                f.step()
                f.output.mix(960)
                f.advance(20_000_000)
                val before = f.player.sourceSubmittedFrames
                f.output.zeroAfter = f.output.calls + 1
                f.output.delayNextWriteNs = delay
                f.packet(5760, 1_080_000)
                f.step()
                val stale = delay > 100_000_000L
                val state = f.regulation()
                assertEquals(before + 96, f.player.sourceSubmittedFrames)
                assertEquals(if (stale) 2400 else 4800, state.targetFrames)
                assertEquals(if (stale) 5520 else 5664, state.bufferedFrames)
                assertEquals(if (stale) 144L else 0L, state.droppedFrames)
                assertEquals(f.player.processedSourceFrames,
                    f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames)
            }
        }
    }

    @Test fun fullNativeBufferAndBackToBackBurstsGrowAndTrimAtCap() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000, 7680)
            f.step()
            assertEquals(3921L, f.output.buffered)
            f.advance(20_000_000)
            f.packet(5760, 1_161_687, 15522)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)
            assertEquals(5760, f.regulation().bufferedFrames)
            repeat(5) { index ->
                f.advance(20_000_000)
                f.packet(5760, 1_281_687L + index * 120_000L, 27042 + index * 11520)
                f.step()
            }
            assertEquals(24_000, f.regulation().targetFrames)
            assertEquals(29_280, f.regulation().limitFrames)
            assertEquals(29_280, f.regulation().bufferedFrames)
            assertEquals(5_280L, f.regulation().droppedFrames)
            f.output.mix(1920)
            f.advance(20_000_000)
            f.pump()
            assertEquals(27_360, f.regulation().bufferedFrames)
            assertEquals((26082 until 26082 + 3840).map(Int::toShort), f.output.samples.drop(15522))
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun staleNativeHeadWithZeroWritesStillBoundsTheFifo() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.output.positionAgeNs = 100_000_001
            f.output.zeroAfter = f.output.calls
            f.packet(5760, 1_080_000)
            f.step()
            assertEquals(2400, f.regulation().targetFrames)
            assertEquals(5520, f.regulation().bufferedFrames)
            assertEquals(240L, f.regulation().droppedFrames)
        }
    }

    @Test fun stagedCompensationUsesOccupancyAfterActualTrim() {
        Fixture().use { f ->
            val regulator = f.regulator()
            regulator.startAfterPreroll()
            regulator.offer(ShortArray(5000 * 2), TrimmedAudio(0, 5000, 0), observe = false)
            repeat(9) { regulator.converted(4800, 4800) }
            f.skipStartupCatchup()
            f.output.zeroAfter = 0

            f.packet(5760)
            f.step()

            val state = f.regulation()
            assertEquals(AudioCompensation(2400, 192000), f.resampler.compensations.single())
            assertEquals(2400, state.targetFrames)
            assertEquals(5520, state.bufferedFrames)
            assertEquals(5240L, state.droppedFrames)
            assertEquals(5000 + 5760L, state.bufferedFrames + state.droppedFrames)
        }
    }

    @Test fun stagedCompensationUsesTargetAfterQualifiedDownshift() {
        Fixture().use { f ->
            f.packet(2880)
            f.step()
            f.output.mix(2880)
            f.advance(20_000_000)
            f.packet(960, 1_060_000, 5760)
            f.step()
            f.output.mix(960)
            f.advance(20_000_000)
            f.packet(3921, 1_080_000, 7680)
            f.step()
            assertEquals(3921L, f.output.buffered)
            f.advance(20_000_000)
            f.packet(5760, 1_161_687, 15522)
            f.step()
            assertEquals(4800, f.regulation().targetFrames)
            assertEquals(5760, f.regulation().bufferedFrames)

            var nextPtsUs = 1_281_687L
            var firstSample = 27042
            var index = 0
            while (index < 1550 ||
                48_000L - f.player.processedSourceFrames % 48_000L > 960L) {
                f.output.mix(960)
                f.advance(20_000_000)
                f.packet(960, nextPtsUs, firstSample)
                f.step()
                assertEquals(4800, f.regulation().targetFrames)
                assertEquals(5760, f.regulation().bufferedFrames)
                assertEquals(3921L, f.output.buffered)
                nextPtsUs += 20_000
                firstSample += 1920
                index++
            }

            val remainder = (f.player.processedSourceFrames % 48_000).toInt()
            val finalFrames = 48_000 - remainder
            assertTrue(finalFrames in 1..960)
            assertTrue(index >= 1550)
            val drainFrames = f.regulation().bufferedFrames + finalFrames - 4800
            assertTrue(drainFrames in 1..f.output.buffered.toInt())
            val compensationsBeforeDownshift = f.resampler.compensations.size
            f.output.mix(drainFrames)
            f.advance(drainFrames.toLong() * 1_000_000_000L / 48_000)
            f.packet(finalFrames, nextPtsUs, firstSample)
            f.step()

            val state = f.regulation()
            assertEquals("The checkpoint and qualified downshift must coincide", 3600, state.targetFrames)
            assertEquals(4800, state.bufferedFrames)
            assertEquals(compensationsBeforeDownshift + 1, f.resampler.compensations.size)
            assertEquals(0L, state.droppedFrames)
            val applied = f.resampler.compensations[compensationsBeforeDownshift]
            val expectedAtNewTarget =
                (state.targetFrames - state.averageFrames).coerceIn(-3840.0, 3840.0).toInt()
            val expectedAtOldTarget =
                (4800.0 - state.averageFrames).coerceIn(-3840.0, 3840.0).toInt()
            assertTrue("The transition correction must distinguish the new target from the old target",
                expectedAtNewTarget != expectedAtOldTarget)
            assertEquals(expectedAtNewTarget, applied.samples)
            assertEquals(192000, applied.distance)
            assertEquals(f.player.processedSourceFrames,
                f.player.sourceSubmittedFrames + state.bufferedFrames + state.droppedFrames)
            assertEquals(f.player.sourceSubmittedFrames, f.output.submitted)
            assertEquals(0, f.output.underrunCount)
        }
    }

    @Test fun startupBacklogAfterTheFirstNativeWriteDoesNotDiscardDecodedSourceFrames() {
        Fixture().use { fixture ->
            repeat(13) { index ->
                fixture.packet(960, 1_000_000 + index * 20_000L, index * 1920)
            }
            repeat(13) { fixture.step() }
            assertEquals(3921L, fixture.player.sourceSubmittedFrames)
            repeat(20) {
                fixture.output.mix(fixture.output.buffered.toInt())
                fixture.step()
            }
            assertEquals(13 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 13 * 1920).map(Int::toShort),
                fixture.output.samples.take(13 * 1920))
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun aHeldStartupBurstPreservesItsSourcePrefixUntilTheFirstNativeWrite() {
        Fixture(zeroAfter = 0).use { fixture ->
            val proofs = mutableListOf<Long>()
            fixture.player.onFirstSubmitted = proofs::add
            repeat(13) { index ->
                fixture.packet(960, 1_000_000 + index * 20_000L, index * 1920)
            }
            repeat(13) { fixture.step() }
            assertEquals(0L, fixture.player.sourceSubmittedFrames)
            assertTrue(proofs.isEmpty())

            fixture.output.zeroAfter = Int.MAX_VALUE
            repeat(20) {
                fixture.step()
                fixture.output.mix(fixture.output.buffered.toInt())
            }
            assertEquals(13 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals(listOf(1_000_000L), proofs)
            assertEquals((0 until 13 * 1920).map(Int::toShort),
                fixture.output.samples.take(13 * 1920))
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun oneDecodeStepServicesAWholeFortyMillisecondMixerQuantum() {
        Fixture().use { fixture ->
            fixture.packet(2880)
            fixture.step()
            assertEquals(2880L, fixture.player.sourceSubmittedFrames)
            fixture.output.mix()
            assertEquals(0, fixture.output.underrunCount)
            assertEquals(960L, fixture.output.buffered)
            assertEquals((0 until 5760).map(Int::toShort), fixture.output.samples)
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun refillSharesOnePlaybackStateObservationWithPresentation() {
        Fixture().use { fixture ->
            fixture.packet(2880)
            fixture.step()
            fixture.output.mix(2880)
            fixture.advance(20_000_000)
            fixture.step()
            for (state in listOf(true, false, null)) {
                fixture.output.active = state
                val before = fixture.output.playbackStateReads
                fixture.pump()
                assertEquals(1, fixture.output.playbackStateReads - before)
            }
        }
    }

    @Test fun pressureAdaptationContinuesAfterAudibleProofWithSharedPlaybackState() {
        Fixture().use { fixture ->
            val proofs = mutableListOf<Long>()
            fixture.player.onAudibleSource = proofs::add
            fixture.output.provideAudibleProof = true
            fixture.packet(2880)
            fixture.step()
            fixture.output.mix(2880)
            fixture.advance(20_000_000)
            fixture.packet(960, 1_060_000)
            fixture.step()
            assertEquals(1, proofs.size)
            fixture.output.mix(960)
            fixture.advance(20_000_000)
            val before = fixture.output.playbackStateReads
            fixture.pump()
            assertEquals(1, fixture.output.playbackStateReads - before)
            fixture.output.zeroAfter = fixture.output.calls
            fixture.packet(5760, 1_080_000)
            fixture.step()
            assertEquals(4800, fixture.regulation().targetFrames)
            assertEquals(1, proofs.size)
        }
    }

    @Test fun partialNativeWritesAreDrainedButAZeroWriteYieldsWithoutSpinning() {
        Fixture(maximumWrite = 96, zeroAfter = 3).use { fixture ->
            fixture.packet(2880)
            fixture.step()
            assertEquals(4, fixture.output.calls)
            assertEquals(288L, fixture.player.sourceSubmittedFrames)
            fixture.output.zeroAfter = Int.MAX_VALUE
            fixture.step()
            assertEquals(2880L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 5760).map(Int::toShort), fixture.output.samples)
            assertTrue(fixture.output.maximumBuffered <= 3921)
        }
    }

    @Test fun anInputGapAddsAtMostOneFiveMillisecondSilenceBlock() {
        Fixture().use { fixture ->
            fixture.packet(1920)
            fixture.step()
            fixture.output.mix()
            val before = fixture.output.submitted
            fixture.step()
            assertEquals(240L, fixture.output.submitted - before)
            fixture.step()
            assertEquals(240L, fixture.output.submitted - before)
            assertEquals(1920L, fixture.player.sourceSubmittedFrames)
        }
    }

    @Test fun jitterAndNativeStarvationDoNotRaiseTargetOrDelayResumption() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            repeat(16) { index ->
                fixture.output.mix(1920)
                fixture.advance(600_000_000)
                fixture.packet(960, 1_020_000 + index * 20_000L, (index + 1) * 1920)
                fixture.step()
            }
            val adapted = fixture.regulation()
            assertTrue(adapted.adaptiveEnabled)
            assertEquals(2400, adapted.targetFrames)
            assertEquals(5520, adapted.limitFrames)
            assertTrue(adapted.arrivalJitterUs > 0)
            assertEquals(17 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 17 * 1920).map(Int::toShort), fixture.output.samples)

            fixture.output.mix(fixture.output.buffered.toInt())
            val beforeBurst = fixture.player.sourceSubmittedFrames
            repeat(4) { index ->
                fixture.packet(960, 1_340_000 + index * 20_000L, (index + 17) * 1920)
            }
            repeat(4) { fixture.step() }
            assertEquals("A sub-target burst must not wait for a new preroll",
                beforeBurst + 3840, fixture.player.sourceSubmittedFrames)
            assertEquals(3840L, fixture.output.buffered)
            assertEquals((0 until 21 * 1920).map(Int::toShort), fixture.output.samples)
            assertEquals(0L, fixture.regulation().droppedFrames)

            fixture.output.mix(4800)
            fixture.advance(20_000_000)
            val beforeSilence = fixture.output.submitted
            fixture.step()
            assertEquals(beforeSilence + 240, fixture.output.submitted)
            assertEquals(21 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals(listOf((21 * 1920 - 2).toShort(), (21 * 1920 - 1).toShort()),
                fixture.output.samples.dropLast(480).takeLast(2))
            assertTrue(fixture.output.samples.takeLast(480).all { it == 0.toShort() })

            fixture.advance(20_000_000)
            fixture.packet(960, 1_420_000, 21 * 1920)
            fixture.step()
            assertEquals(22 * 960L, fixture.player.sourceSubmittedFrames)
            assertEquals((21 * 1920 until 22 * 1920).map(Int::toShort),
                fixture.output.samples.takeLast(1920))
            assertEquals(2400, fixture.regulation().targetFrames)
            assertEquals(240L, fixture.regulation().silenceFrames)
            assertTrue(fixture.output.maximumBuffered <= 3921)
            assertTrue(fixture.output.speedChanges.isEmpty())
        }
    }

    @Test fun zeroNativeWritesWithRecentNetworkJitterDoNotRaiseAdaptiveTarget() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            repeat(5) { index ->
                fixture.output.mix((fixture.output.buffered - 960).toInt())
                fixture.advance(600_000_000)
                fixture.packet(960, 1_020_000 + index * 40_000L)
                fixture.step()

                fixture.advance(20_000_000)
                fixture.output.zeroAfter = fixture.output.calls
                fixture.packet(960, 1_040_000 + index * 40_000L)
                fixture.step()
                assertEquals(960, fixture.regulation().bufferedFrames)
                assertEquals((index * 2 + 2) * 960L, fixture.player.sourceSubmittedFrames)
                assertTrue(fixture.regulation().arrivalJitterUs > 0)
                assertEquals(2400, fixture.regulation().targetFrames)
                assertEquals(0, fixture.regulation().stressEpisodes)

                fixture.output.zeroAfter = Int.MAX_VALUE
                fixture.advance(1_000_000)
                fixture.step()
                assertEquals((index * 2 + 3) * 960L, fixture.player.sourceSubmittedFrames)
            }
            assertEquals(0, fixture.output.underrunCount)
            assertEquals(0L, fixture.regulation().silenceFrames)
            assertEquals(2400, fixture.regulation().targetFrames)
        }
    }

    @Test fun queuedPcmDoesNotGetAnInventedSilencePrefixDuringPreRefill() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(960)
            fixture.packet(960, 1_020_000)
            fixture.step()
            assertEquals(1920L, fixture.player.sourceSubmittedFrames)
            assertEquals(1920L, fixture.output.submitted)
            assertEquals(3840, fixture.output.samples.size)
        }

    }

    @Test fun diagnosticsCountNativeUnderrunsAndAcceptedSilenceWithoutChangingSourceWrites() {
        val logs = CopyOnWriteArrayList<String>()
        val reported = CountDownLatch(1)
        Fixture(diagnostic = {
            logs.add(it)
            if (it.contains("event=AUDIO_SERVICE_WINDOW")) reported.countDown()
        }).use { fixture ->
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(1920)
            fixture.advance(5_000_000_000)
            fixture.step()
            assertTrue(reported.await(3, TimeUnit.SECONDS))
            val report = logs.single { it.contains("event=AUDIO_SERVICE_WINDOW") }
            assertTrue(logs.toString(), logs.any { it.contains("event=AUDIO_UNDERRUN_HISTORY") })
            assertTrue(logs.toString(), logs.any { it.contains(",dequeue,") })
            assertTrue(logs.toString(), logs.any { it.contains(",decode_end,") })
            assertTrue(logs.toString(), logs.any { it.contains(",refill,0,0") })
            assertTrue(report, report.contains("native_underruns=1 "))
            assertTrue(report, report.contains("inserted_silence_frames=240 "))
            assertTrue(report, report.contains("silence_episodes=1 "))
            assertTrue(report, report.contains("min_padding_us=0 "))
            assertEquals(960L, fixture.player.sourceSubmittedFrames)
            assertEquals((0 until 1920).map(Int::toShort), fixture.output.samples.take(1920))
            assertTrue(fixture.output.samples.drop(1920).all { it == 0.toShort() })
        }
    }

    @Test fun slowDiagnosticCallbackDoesNotBlockAudioOrPlayerRetirement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stepDone = CountDownLatch(1)
        val closeDone = CountDownLatch(1)
        val finalSeen = CountDownLatch(1)
        val error = AtomicReference<Throwable>()
        val fixture = Fixture(diagnostic = {
            if (it.contains("event=AUDIO_UNDERRUN_HISTORY")) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            if (it.contains("event=AUDIO_SERVICE_WINDOW") && it.contains("final=true")) finalSeen.countDown()
        })
        try {
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(1920)
            fixture.advance(5_000_000_000)
            val step = Thread {
                try { fixture.step() } catch (failure: Throwable) { error.set(failure) }
                finally { stepDone.countDown() }
            }
            step.start()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(stepDone.await(3, TimeUnit.SECONDS))
            step.join()
            fixture.advance(1)
            val closer = Thread {
                try { fixture.close() } catch (failure: Throwable) { error.set(failure) }
                finally { closeDone.countDown() }
            }
            closer.start()
            assertTrue(closeDone.await(3, TimeUnit.SECONDS))
            closer.join()
            assertNull(error.get())
            release.countDown()
            assertTrue(finalSeen.await(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test fun decodedPcmIsRefilledBeforeWaitingOnInputAdmission() {
        Fixture().use { fixture ->
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(720)
            fixture.packet(4800, 1_020_000)
            fixture.step()
            assertEquals(3921L, fixture.output.buffered)
            fixture.output.mix()
            val monitor = checkNotNull(TrackWorker::class.java.getDeclaredField("monitor")
                .apply { isAccessible = true }.get(fixture.player))
            val failure = AtomicReference<Throwable>()
            val worker = Thread({
                try { fixture.step() } catch (error: Throwable) { failure.set(error) }
            }, "refill-before-admission-test")
            try {
                synchronized(monitor) {
                    worker.start()
                    val deadline = System.nanoTime() + 2_000_000_000
                    while (fixture.player.sourceSubmittedFrames < 5760 && failure.get() == null &&
                        System.nanoTime() < deadline) Thread.sleep(1)
                    assertNull(failure.get())
                    assertEquals(5760L, fixture.player.sourceSubmittedFrames)
                    assertTrue(fixture.output.buffered >= 1920)
                }
            } finally {
                worker.join(2000)
                assertFalse("Refill test worker did not stop", worker.isAlive)
            }
            assertNull(failure.get())
        }
    }

    private class Fixture(maximumWrite: Int = Int.MAX_VALUE, zeroAfter: Int = Int.MAX_VALUE,
        recovering: Boolean = false,
        diagnostic: ((String) -> Unit)? = null,
        captureCatchUpRefill: Boolean = true,
        sourceClockQualified: Boolean = false, estimatedSourceClock: Boolean = false,
        private val windowsEstimatedSourceClock: Boolean = false, private val codec: String = "pcm") : AutoCloseable {
        private val time = AtomicLong(1_000_000_000)
        var duringClockRead: (() -> Unit)? = null
        val output = QuantumOutput(maximumWrite, zeroAfter, time::get) { time.addAndGet(it) }
        val resampler = IdentityPcmResampler(2)
        var duringConversion: (() -> Unit)? = null
        var zeroNextConversion = false
        var limitNextConvertedFrames: Int? = null
        val clock = PlaybackClock({
            val now = time.get()
            duringClockRead?.also { duringClockRead = null }?.invoke()
            now
        }) { time.addAndGet(it * 1_000_000) }
            .apply {
                audioExpected = true
                if (windowsEstimatedSourceClock && codec == "opus") audioOwnsPlayback = true
                if (recovering) { audioOwnsPlayback = true; beginAudioRecovery() }
            }
        val player = testAudioPlayer(AudioFormat(codec, 48_000, 2, byteArrayOf(),
            sourceClockQualified = sourceClockQualified, estimatedSourceClock = estimatedSourceClock,
            windowsEstimatedSourceClock = windowsEstimatedSourceClock,
            sourcePcmOriginUs = 1_000_000L.takeIf { codec == "opus" && estimatedSourceClock }), clock,
            { code, detail -> fail("$code: $detail") }, { output },
            opusFactory = { object : OpusPacketDecoder {
                override fun decode(packet: ByteArray): ShortArray =
                    ShortArray((packet.size - 2) / 2).also {
                        ByteBuffer.wrap(packet, 2, packet.size - 2).order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer().get(it)
                    }
                override fun close() {}
            } },
            resamplerFactory = { _, _ -> object : PcmResampler {
                override val delayFrames get() = resampler.delayFrames
                override fun convert(samples: ShortArray, offsetFrames: Int, frames: Int): ShortArray {
                    duringConversion?.also { duringConversion = null }?.invoke()
                    if (zeroNextConversion) {
                        zeroNextConversion = false
                        return ShortArray(0)
                    }
                    val result = resampler.convert(samples, offsetFrames, frames)
                    return limitNextConvertedFrames?.let {
                        limitNextConvertedFrames = null
                        result.copyOf(it * 2)
                    } ?: result
                }
                override fun compensate(deltaFrames: Int, distanceFrames: Int) =
                    resampler.compensate(deltaFrames, distanceFrames)
                override fun close() = resampler.close()
            } }, onServiceDiagnostic = diagnostic).apply {
                if (captureCatchUpRefill) enableCatchUpRefillCaptureForTest()
                if (recovering) onFirstSubmitted = { clock.endAudioRecovery() }
                if (windowsEstimatedSourceClock && codec == "opus") {
                    armDeferredCommit(10_000)
                    check(applyAudioCommit(org.screencopy.receiver.protocol.AudioRecoveryCommit.Commit(
                        1, "0".repeat(32), 1_000_000,
                        org.screencopy.receiver.protocol.AudioRecoveryCommit.Bootstrap.INITIAL)))
                }
            }
        private val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        private val pump = AudioPlayer::class.java.getDeclaredMethod("pumpOutput", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        private val underruns = AudioPlayer::class.java.getDeclaredMethod("observeUnderruns").apply { isAccessible = true }
        private val regulator = AudioPlayer::class.java.getDeclaredField("regulator").apply { isAccessible = true }
        private val startupCatchup = AudioPlayer::class.java.getDeclaredField("startupCatchup")
            .apply { isAccessible = true }
        fun packet(frames: Int, pts: Long = 1_000_000, firstSample: Int = 0) {
            val opus = codec == "opus"
            val bytes = ByteBuffer.allocate(frames * 4 + if (opus) 2 else 0).order(ByteOrder.LITTLE_ENDIAN)
            if (opus) {
                // The real timing parser sees 20 ms Opus frames; the fake decoder reads the PCM fixture payload.
                require(frames % 960 == 0)
                bytes.put(11).put((frames / 960).toByte())
            }
            repeat(frames * 2) { bytes.putShort((firstSample + it).toShort()) }
            val packet = AccessUnit(pts, bytes.array())
            if (windowsEstimatedSourceClock && opus) {
                assertTrue("Fixture encoded queue exceeded its service high-water", player.queuedPackets() <= 4)
                assertNull("Paced fixture hit production admission pressure", player.tryOffer(packet))
            } else player.offer(packet)
        }
        var streamFrames = 0
            private set
        fun enableCatchUp() {
            output.catchUpRoute = AudioCatchUpRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, 1)
        }
        fun realtimePacket(frames: Int, mix: Int = 960, discontinuityUs: Long = 0) {
            if (mix > 0) output.mix(mix)
            advance(mix * 1_000_000_000L / 48_000)
            if (windowsEstimatedSourceClock && codec == "opus") {
                require(frames % 960 == 0)
                repeat(frames / 960) {
                    packet(960, 1_000_000 + streamFrames * 1_000_000L / 48_000 + discontinuityUs, streamFrames * 2)
                    streamFrames += 960
                    step()
                }
                return
            }
            packet(frames, 1_000_000 + streamFrames * 1_000_000L / 48_000 + discontinuityUs, streamFrames * 2)
            streamFrames += frames
            step()
        }
        fun primeBurst() {
            if (windowsEstimatedSourceClock && codec == "opus") {
                repeat(16) { windowsOpusTick(1) }
                assertFalse("Paced startup did not settle", startupCatchup.getBoolean(player))
                assertFalse("INITIAL COMMIT preservation did not settle", player.preservingRecovery)
                assertEquals(0, player.queuedPackets())
                repeat(48) {
                    if (regulation().bufferedFrames >= 12_000) {
                        assertEquals("Backlog must be decoded PCM, not encoded AUs", 0, player.queuedPackets())
                        assertTrue("Native output lost its Q5 reserve", output.buffered >= 960)
                        return
                    }
                    windowsOpusTick(2)
                    assertTrue("Paced burst exceeded decoded high-water", regulation().bufferedFrames <= 14_000)
                }
                fail("Paced Windows Opus burst did not build measured Q5 backlog")
            }
            realtimePacket(2880, mix = 0)
            realtimePacket(960, mix = 2880)
            realtimePacket(3840)
            repeat(6) { realtimePacket(5760) }
        }
        private fun windowsOpusTick(aus: Int) {
            output.mix(minOf(960, output.buffered.toInt()))
            advance(20_000_000)
            repeat(aus) {
                packet(960, 1_000_000 + streamFrames * 1_000_000L / 48_000, streamFrames * 2)
                streamFrames += 960
                step()
                assertTrue("Paced worker did not service encoded dependencies", player.queuedPackets() <= 4)
            }
        }
        fun buildCatchUpBacklog() {
            primeBurst()
            repeat(12) {
                if (checkNotNull(player.catchUpRefill).extraRate > 0) return
                realtimePacket(960)
            }
            assertTrue("Fixture failed to enter catch-up: ${player.catchUpRefill}",
                checkNotNull(player.catchUpRefill).extraRate > 0)
        }
        fun flushNative() {
            while (regulation().bufferedFrames > 0) {
                val before = output.submitted
                output.mix(output.buffered.toInt())
                advance(20_000_000)
                pump()
                check(output.submitted > before)
            }
        }
        fun step() { step.invoke(player) }
        fun stepWithClockReadBudget() {
            check(duringClockRead == null)
            var remaining = 512
            fun checkBudget() {
                check(remaining-- > 0) { "Audio worker did not yield from late recovery admission" }
                duringClockRead = ::checkBudget
            }
            duringClockRead = ::checkBudget
            try {
                step()
            } finally {
                duringClockRead = null
            }
        }
        fun pump(allowSilence: Boolean = false) { pump.invoke(player, allowSilence) }
        fun observeUnderruns() { underruns.invoke(player) }
        fun regulator() = regulator.get(player) as AudioRegulator
        fun regulation() = regulator().diagnostic()
        fun skipStartupCatchup() { startupCatchup.setBoolean(player, false) }
        fun setPlayerField(name: String, value: Any?) {
            AudioPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(player, value)
        }
        fun beginCatchUp() {
            assertEquals(true, AudioPlayer::class.java.getDeclaredMethod("beginCatchUp")
                .apply { isAccessible = true }.invoke(player))
        }
        fun catchUpScratch() = AudioPlayer::class.java.getDeclaredField("catchUpOverflow")
            .apply { isAccessible = true }.get(player) as ShortArray
        fun stageCatchUpBatch(batch: AudioPcmBatch) {
            AudioPlayer::class.java.getDeclaredMethod("stageCatchUpBatch", AudioPcmBatch::class.java)
                .apply { isAccessible = true }.invoke(player, batch)
        }
        fun stageCatchUpOverflow() {
            AudioPlayer::class.java.getDeclaredMethod("stageCatchUpOverflow")
                .apply { isAccessible = true }.invoke(player)
        }
        fun setChargedOverflow(samples: ShortArray, spans: List<MappedPcm>) {
            val bytes = samples.size * Short.SIZE_BYTES
            reserveInputBytes(bytes)
            samples.copyInto(catchUpScratch())
            setPlayerField("overflowCharge", AudioPcmCharge(bytes))
            setPlayerField("overflowSpans", spans)
        }
        fun retainedInputBytes() = TrackWorker::class.java.getDeclaredField("retainedInputBytes")
            .apply { isAccessible = true }.getInt(player)
        fun reserveInputBytes(bytes: Int) {
            assertEquals(true, TrackWorker::class.java.getDeclaredMethod("reserveInputBytes",
                Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(player, bytes))
        }
        fun armCatchUpRateForCurrentRefill() {
            val controller = AudioPlayer::class.java.getDeclaredField("catchUp")
                .apply { isAccessible = true }.get(player)
            AudioCatchUpController::class.java.getDeclaredField("extraRate")
                .apply { isAccessible = true }.setInt(controller, 300)
            AudioCatchUpController::class.java.getDeclaredField("rateAtNs")
                .apply { isAccessible = true }.setLong(controller, now())
        }
        fun prepareChargedSuffix() {
            enableCatchUp()
            packet(2880)
            step()
            skipStartupCatchup()
            beginCatchUp()
            val bound = maxConvertedPcmFrames(48_000)
            val samples = ShortArray((bound + 120) * 2) { (it + 1).toShort() }
            stageCatchUpBatch(AudioPcmBatch(samples, listOf(MappedPcm(0, bound + 120,
                1_060_000, (bound + 120) * 1_000_000L, 50_880_000_000))))
            pump()
            assertEquals(3921L, output.buffered)
            stageCatchUpOverflow()
            setPlayerField("stretcher", null)
            output.zeroAfter = output.calls
            pump()
            assertTrue(regulation().bufferedFrames > 120)
        }
        fun now() = time.get()
        fun catchUpRate(): Int = (AudioPlayer::class.java.getDeclaredField("catchUp")
            .apply { isAccessible = true }.get(player) as AudioCatchUpController).extraRate
        fun mappedSource(): PlayedSourcePoint? = AudioPlayer::class.java.getDeclaredField("catchUpMappedSource")
            .apply { isAccessible = true }.get(player) as PlayedSourcePoint?
        fun advance(ns: Long) { time.addAndGet(ns) }
        override fun close() = player.close()
    }

    private class QuantumOutput(private val maximumWrite: Int, var zeroAfter: Int,
        private val now: () -> Long, private val advance: (Long) -> Unit) : AudioOutput, PhysicalCatchUpOutput {
        var catchUpRouteQuery: (() -> AudioCatchUpRoute?)? = null
        var catchUpRouteInvalidatedQuery: (() -> Boolean)? = null
        override var catchUpRoute: AudioCatchUpRoute? = null
            get() {
                val query = catchUpRouteQuery
                return if (query != null) query() else field
            }
        override val catchUpRouteInvalidated: Boolean get() = catchUpRouteInvalidatedQuery?.invoke() == true
        override var underrunCount = 0
        var active: Boolean? = false
        var playbackStateReads = 0
        var provideAudibleProof = false
        var positionAgeNs = 0L
        var delayNextWriteNs = 0L
        override val playbackActive: Boolean?
            get() {
                playbackStateReads++
                return active
            }
        var submitted = 0L
        private var consumed = 0L
        val buffered get() = submitted - consumed
        var maximumBuffered = 0L
        var calls = 0
        var failNextWrite = false
        val samples = mutableListOf<Short>()
        val speedChanges = mutableListOf<Float>()
        override fun play() { active = true }
        override fun pause() { active = false }
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            if (failNextWrite) {
                failNextWrite = false
                throw PlaybackException("Injected audio write failure", "AUDIO_FAILED")
            }
            if (calls++ >= zeroAfter) return 0
            val delay = delayNextWriteNs
            delayNextWriteNs = 0
            if (delay > 0) advance(delay)
            val frames = minOf(count / 2, maximumWrite, (3921 - buffered).toInt())
            for (index in offset until offset + frames * 2) this.samples.add(samples[index])
            submitted += frames
            maximumBuffered = maxOf(maximumBuffered, buffered)
            return frames * 2
        }
        fun mix(frames: Int = 1920) {
            if (buffered < frames) underrunCount++
            consumed += minOf(frames.toLong(), buffered)
        }
        override fun timing() = AudioOutputTiming(48000, 3921, submitted, consumed, consumed,
            0, AudioClockSource.TIMESTAMP, positionAtNs = now() - positionAgeNs,
            timestampAtNs = (now() - positionAgeNs).takeIf { provideAudibleProof },
            qualifiedTimestampFrames = consumed.takeIf { provideAudibleProof && it > 0 })
        override fun setSpeed(speed: Float) { speedChanges.add(speed) }
        override fun close() {}
    }
}
