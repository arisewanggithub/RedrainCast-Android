package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class VideoCatchupTest {
    @Test fun confirmedInterpolationPreservesCadenceLatencyAndTwoBufferBound() {
        for (android in listOf(false, true)) for (fps in if (android) listOf(45, 50, 60) else listOf(48, 60, 120, 240)) {
            val offsets = (0 until fps).map { it * 1_000_000L / fps }
            Fixture(offsets, frameRate = fps).use { fixture ->
                val basePts = 8_000_000_000L
                val audio = Any()
                val presentation = confirmedPolicy(android).apply {
                    install(1, fixture.player)
                    install(2, audio)
                }
                fixture.player.audioLedPresentation = presentation
                fixture.decode()
                val cadence = if (android) listOf(32_000L, 46_000L, 38_000L, 56_000L, 28_000L) else listOf(40_000L)
                var nextAnchorUs = 0L
                var anchor = 0
                for (tick in 0..550) {
                    val us = tick * 2_000L
                    fixture.now.set(1_000_000_000L + us * 1000)
                    if (us == nextAnchorUs) {
                        presentation.publish(audio, PlayedSourcePoint(basePts + us, fixture.now.get()))
                        nextAnchorUs += cadence[anchor++ % cadence.size]
                    }
                    fixture.step()
                    assertTrue(fixture.decoder.renderedPts.last() <= basePts + maxOf(0, us - 80_000))
                }
                assertEquals("$fps FPS", offsets.map { basePts + it }, fixture.decoder.renderedPts)
                assertTrue("$fps FPS must not lose frames under regular authority", fixture.decoder.skipped.isEmpty())
                for (index in 1 until offsets.size) {
                    val lagUs = (fixture.decoder.renderTimes[index] - 1_000_000_000L) / 1000 - offsets[index]
                    assertTrue("$fps FPS latency $lagUs", lagUs in 80_000..81_999)
                }
                assertTrue(fixture.decoder.maximumOutstanding <= 2)
            }
        }
    }

    @Test fun interpolationWaitsAcrossMissingAuthorityAndUsesExistingBoundedCatchupAfterOverload() {
        val offsets = (0..100).map { it * 5_000L }
        for (android in listOf(false, true)) Fixture(offsets).use { fixture ->
            val basePts = 8_000_000_000L
            val audio = Any()
            val presentation = confirmedPolicy(android).apply {
                install(1, fixture.player)
                install(2, audio)
            }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            presentation.publish(audio, PlayedSourcePoint(basePts, fixture.now.get()))
            presentation.publish(audio, PlayedSourcePoint(basePts + 40_000, fixture.now.addAndGet(40_000_000)))
            fixture.now.addAndGet(200_000_000)
            repeat(3) { fixture.step() }
            assertEquals(listOf(basePts), fixture.decoder.renderedPts)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, fixture.player.manualAudioHold)
            presentation.publish(audio, PlayedSourcePoint(basePts + 240_000, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(basePts), fixture.decoder.renderedPts)
            presentation.publish(audio, PlayedSourcePoint(basePts + 280_000, fixture.now.addAndGet(40_000_000)))
            fixture.now.addAndGet(60_000_000)
            fixture.step()
            // Catch-up is bounded to eight replacements per worker turn, not an unbounded drain.
            assertTrue(fixture.decoder.skipped.size <= 8)
            assertTrue(fixture.decoder.renderedPts.last() <= basePts + 260_000)
            repeat(8) { fixture.step() }
            assertEquals(basePts + 260_000, fixture.decoder.renderedPts.last())
            assertTrue(fixture.decoder.maximumOutstanding <= 2)
            assertEquals(AudioLedPresentation.Mode.AUDIO, fixture.player.manualAudioHold)
        }
    }

    @Test fun protectedRecoveryStillBypassesMissingInterpolationBracket() {
        for (android in listOf(false, true)) Fixture(listOf(0L, 20_000L, 40_000L, 60_000L)).use { fixture ->
            fixture.player.audioLedPresentation = confirmedPolicy(android).apply {
                install(1, fixture.player)
            }
            fixture.player.onDecoded = {
                if (it == 8_000_040_000L) assertTrue(fixture.player.protectRecoveryPicture(it))
            }
            fixture.decode()
            repeat(3) { fixture.step() }
            assertEquals(listOf(0, 2), fixture.decoder.rendered)
            assertEquals(listOf(1), fixture.decoder.skipped)
            assertFalse(fixture.player.followingAudio())
        }
    }

    @Test fun androidAudioBasisNotificationCannotRetireTheLaneBeforeTheReportedRelease() {
        Fixture(listOf(0L, 20_000L, 40_000L)).use { fixture ->
            val audio = Any()
            val basePts = 8_000_000_000L
            val policy = confirmedPolicy(android = true).apply {
                install(1, fixture.player)
                install(2, audio)
            }
            fixture.player.audioLedPresentation = policy
            fixture.player.onPresentationBasis = {
                if (it == AudioLedPresentation.Mode.AUDIO) {
                    assertEquals(listOf(0, 1), fixture.decoder.rendered)
                    policy.retire(2, audio)
                }
            }
            fixture.decode()
            fixture.step()
            policy.publish(audio, PlayedSourcePoint(basePts, fixture.now.get()))
            policy.publish(audio, PlayedSourcePoint(basePts + 40_000, fixture.now.addAndGet(40_000_000)))
            fixture.now.addAndGet(60_000_000)
            fixture.step()
            fixture.now.addAndGet(20_000_000)
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertTrue(fixture.decoder.skipped.isEmpty())
        }
    }

    @Test fun recoveryCutoffCountsDecodedDiscardWithoutNotifyingRecoveryProof() {
        Fixture(listOf(0L, 20_000L)).use { fixture ->
            val proofPts = mutableListOf<Long>()
            fixture.player.discardOutputBeforePts = 8_000_020_000L
            fixture.player.onDecoded = { proofPts.add(it) }
            fixture.decode()
            repeat(2) { fixture.step() }
            assertEquals(listOf(0), fixture.decoder.skipped)
            assertEquals(listOf(8_000_020_000L), proofPts)
            val stats = fixture.player.videoStatistics()
            assertEquals(2L, stats.decoded)
            assertEquals(1L, stats.skipped)
        }
    }

    private fun confirmedPolicy(android: Boolean) =
        AudioLedPresentation(estimated = true, windowsEstimated = !android, androidEstimated = android)

    @Test fun delayedAdmissionUsesHoldAtDeadlineNotAtRetry() {
        var now = 100L
        val admission = ManualAudioAdmission { now }
        val waiting = AudioLedPresentation.Mode.WAIT_AUDIO
        admission.publish(waiting)
        assertTrue(admission.holdAtPressure(200, expired = false))
        now = 201L
        admission.publish(null)
        assertTrue(admission.holdAtPressure(200, expired = true))
        admission.finish()

        admission.publish(waiting)
        assertTrue(admission.holdAtPressure(300, expired = false))
        now = 299L
        admission.publish(null)
        now = 301L
        admission.publish(waiting)
        assertFalse(admission.holdAtPressure(300, expired = true))
        admission.finish()

        assertFalse(admission.holdAtPressure(300, expired = false))
        assertFalse(admission.holdAtPressure(300, expired = true))
    }

    @Test fun estimatedPresentationRequiresLiveSourceAndFreshOwnerAfterLoss() {
        val presentation = AudioLedPresentation(estimated = true)
        val first = Any()
        val fresh = Any()
        val start = 3_000_000_000L
        val pts = 3_000_000L
        fun decision(at: Long = start, recovery: Boolean = false, firstPicture: Boolean = false) =
            presentation.schedule(pts, VideoSchedulingClock(0, at, 0, pts), recovery, firstPicture).mode
        presentation.install(2, first)
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision())
        presentation.publish(first, PlayedSourcePoint(pts, start))
        assertEquals(AudioLedPresentation.Mode.AUDIO, decision())
        assertEquals(AudioLedPresentation.Mode.RECOVERY, decision(firstPicture = true))
        assertEquals(AudioLedPresentation.Mode.RECOVERY, decision(recovery = true))
        val later = start + AudioPosition.TIMESTAMP_VALID_NS + 1
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(later))
        presentation.install(2, fresh)
        presentation.publish(first, PlayedSourcePoint(pts, later))
        assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, decision(later))
        presentation.publish(fresh, PlayedSourcePoint(pts, later))
        assertEquals(AudioLedPresentation.Mode.AUDIO, decision(later))
    }

    @Test fun manualSyncFreezesAndResumesOnPlayedAudioDespiteLargeIndependentSkew() {
        Fixture(listOf(0L, 20_000L, 40_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation(estimated = true).apply {
                install(1, fixture.player)
                install(2, audio)
            }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            fixture.now.addAndGet(400_000_000L)
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertFalse(fixture.player.followingAudio())
            presentation.publish(audio, PlayedSourcePoint(8_000_019_999L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            val now = fixture.now.incrementAndGet()
            presentation.publish(audio, PlayedSourcePoint(8_000_020_000L, now))
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertTrue(fixture.player.followingAudio())
            presentation.publish(audio, PlayedSourcePoint(8_000_040_000L, fixture.now.incrementAndGet()))
            fixture.step()
            assertEquals(listOf(0, 1, 2), fixture.decoder.rendered)
        }
    }

    @Test fun manualAudioHoldRetainsRegularCadenceWithVideoAheadOfAudio() {
        Fixture(listOf(0L)).use { fixture ->
            val basePts = 8_000_000_000L
            val frames = 60
            val audio = Any()
            val presentation = AudioLedPresentation(estimated = true).apply {
                install(1, fixture.player)
                install(2, audio)
            }

            fixture.player.audioLedPresentation = presentation
            fixture.decoder.bufferCapacity = 4
            fixture.decode()
            fixture.step()
            for (tick in 1..((frames - 1) * 4 + 20)) {
                val now = fixture.now.addAndGet(5_000_000L)
                val played = basePts + (tick - 20) * 5_000L
                presentation.publish(audio, PlayedSourcePoint(played, now))
                if (tick % 4 == 0 && tick / 4 < frames)
                    fixture.offerAndDecode(basePts + tick * 5_000L)
                else fixture.step()
                assertTrue("Ordinary video cannot render ahead of played audio",
                    fixture.decoder.renderedPts.last() <= maxOf(basePts, played))
            }
            assertEquals("No skips merely because video starts 100 ms ahead", emptyList<Int>(), fixture.decoder.skipped)
            assertEquals((0 until frames).map { basePts + it * 20_000L }, fixture.decoder.renderedPts)
            assertTrue("Steady 50 FPS after startup",
                fixture.decoder.renderTimes.drop(1).zipWithNext().all { (a, b) -> b - a == 20_000_000L })
            assertTrue(fixture.decoder.maximumOutstanding <= 2)
        }
    }

    @Test fun manualPauseAndResumeRemainObservableInsideTheLogThrottle() {
        Fixture(listOf(0L, 20_000L, 40_000L)).use { fixture ->
            val audio = Any()
            val modes = mutableListOf<AudioLedPresentation.Mode>()
            val presentation = AudioLedPresentation(estimated = true).apply {
                install(1, fixture.player)
                install(2, audio)
            }
            fixture.player.audioLedPresentation = presentation
            fixture.player.onPresentationBasis = { modes.add(it) }
            fixture.decode()
            fixture.step()
            fixture.step()
            val waiting = AudioLedPresentation.Mode.WAIT_AUDIO
            assertEquals(waiting, fixture.player.manualAudioHold)
            presentation.publish(audio, PlayedSourcePoint(8_000_020_000L, fixture.now.addAndGet(5_000_000L)))
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertTrue(fixture.player.followingAudio())
            presentation.invalidate(audio)
            fixture.step()
            assertEquals(waiting, fixture.player.manualAudioHold)
            assertFalse(fixture.player.followingAudio())
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertEquals(listOf(waiting), modes)
            fixture.now.addAndGet(1_000_000_000L)
            fixture.step()
            assertEquals(listOf(waiting, waiting), modes)
            presentation.publish(audio, PlayedSourcePoint(8_000_040_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(0, 1, 2), fixture.decoder.rendered)
        }
    }

    @Test fun manualAudioCatchupReplacesOnlyPicturesAlreadyDue() {
        Fixture(listOf(0L, 20_000L, 40_000L, 60_000L, 80_000L, 100_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation(estimated = true).apply {
                install(1, fixture.player)
                install(2, audio)
            }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            presentation.publish(audio, PlayedSourcePoint(8_000_075_000L, fixture.now.addAndGet(5_000_000L)))
            fixture.step()
            fixture.step()
            assertEquals(listOf(0, 3), fixture.decoder.rendered)
            assertEquals(listOf(1, 2), fixture.decoder.skipped)
            presentation.publish(audio, PlayedSourcePoint(8_000_080_000L, fixture.now.addAndGet(5_000_000L)))
            fixture.step()
            assertEquals(listOf(0, 3, 4), fixture.decoder.rendered)
            assertEquals(listOf(1, 2), fixture.decoder.skipped)
        }
    }

    @Test fun manualWaitDoesNotSuppressAnAlreadyDecodedRecoveryProof() {
        Fixture(listOf(0L, 20_000L, 40_000L, 60_000L)).use { fixture ->
            fixture.player.audioLedPresentation = AudioLedPresentation(estimated = true).apply {
                install(1, fixture.player)
            }
            fixture.player.onDecoded = {
                if (it == 8_000_040_000L) {
                    assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, fixture.player.manualAudioHold)
                    assertTrue(fixture.player.protectRecoveryPicture(it))
                }
            }
            fixture.decoder.onNonRenderRelease = { assertNull(fixture.player.manualAudioHold) }
            fixture.decode()
            fixture.step()
            fixture.step()
            fixture.step()
            assertEquals(listOf(0, 2), fixture.decoder.rendered)
            assertEquals(listOf(1), fixture.decoder.skipped)
            assertFalse(fixture.player.followingAudio())
        }
    }

    @Test fun audioAheadHoldIsVisibleBeforePollingAndAfterPromotingItsSuccessor() {
        Fixture(listOf(0L, 20_000L, 40_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation(estimated = true).apply {
                install(1, fixture.player)
                install(2, audio)
            }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            assertEquals(AudioLedPresentation.Mode.WAIT_AUDIO, fixture.player.manualAudioHold)
            presentation.publish(audio, PlayedSourcePoint(8_000_000_000L, fixture.now.get()))
            fixture.decoder.onOutputPoll = {
                assertEquals(AudioLedPresentation.Mode.AUDIO, fixture.player.manualAudioHold)
            }
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            fixture.decoder.onRenderRelease = {
                assertEquals(AudioLedPresentation.Mode.AUDIO, fixture.player.manualAudioHold)
            }
            presentation.publish(audio, PlayedSourcePoint(8_000_020_000L, fixture.now.incrementAndGet()))
            fixture.step()
            assertEquals(AudioLedPresentation.Mode.AUDIO, fixture.player.manualAudioHold)
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            fixture.decoder.onOutputPoll = { assertNull(fixture.player.manualAudioHold) }
            fixture.decoder.onRenderRelease = { assertNull(fixture.player.manualAudioHold) }
            presentation.publish(audio, PlayedSourcePoint(8_000_040_000L, fixture.now.incrementAndGet()))
            fixture.step()
            assertEquals(listOf(0, 1, 2), fixture.decoder.rendered)
        }
    }
    @Test fun replacementAudioDuringCatchupCannotMakeClaimedSuccessorEarly() {
        Fixture(listOf(0L, 600_000L, 820_000L, 980_000L)).use { fixture ->
            val audio = Any()
            val replacement = Any()
            val presentation = AudioLedPresentation().apply { install(1, fixture.player); install(2, audio) }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            fixture.now.addAndGet(1_000_000_000L)
            presentation.publish(audio, PlayedSourcePoint(8_001_000_000L, fixture.now.get()))
            fixture.decoder.onNonRenderRelease = {
                presentation.install(2, replacement)
                presentation.publish(replacement, PlayedSourcePoint(8_000_850_000L, fixture.now.get() - 100_000_000))
            }
            fixture.step()
            assertEquals(listOf(1), fixture.decoder.skipped)
            assertEquals(listOf(8_000_000_000L, 8_000_820_000L), fixture.decoder.renderedPts)
            presentation.publish(replacement, PlayedSourcePoint(8_000_980_000L, fixture.now.get()))
            fixture.step()
            assertEquals(8_000_980_000L, fixture.decoder.renderedPts.last())
        }
    }

    @Test fun fallbackDoesNotDiscardLastDuePictureBeforeAudioCanJoin() {
        Fixture(listOf(0L, 600_000L, 980_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation().apply { install(1, fixture.player); install(2, audio) }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            fixture.now.addAndGet(1_000_000_000L)
            fixture.decoder.onNonRenderRelease = {
                presentation.publish(audio, PlayedSourcePoint(8_000_950_000L, fixture.now.get()))
            }
            fixture.step()
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertEquals(listOf(8_000_000_000L, 8_000_600_000L), fixture.decoder.renderedPts)
            presentation.publish(audio, PlayedSourcePoint(8_000_950_000L, fixture.now.get()))
            fixture.step()
            assertEquals(2, fixture.decoder.renderedPts.size)
            fixture.now.addAndGet(30_000_000L)
            presentation.publish(audio, PlayedSourcePoint(8_000_980_000L, fixture.now.get()))
            fixture.step()
            assertEquals(8_000_980_000L, fixture.decoder.renderedPts.last())
        }
    }

    @Test fun fullCodecDuringIntentionalFutureHoldUsesInterruptibleWait() {
        Fixture(listOf(0L, 5_000_000L)).use { fixture ->
            fixture.player.audioLedPresentation = AudioLedPresentation().apply { install(1, fixture.player) }
            fixture.decode()
            fixture.step()
            fixture.decoder.inputAvailable = false
            fixture.decoder.onInputPoll = { Thread.currentThread().interrupt() }
            try {
                val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                    fixture.offerAndDecode(8_005_020_000L)
                }
                assertTrue(failure.cause is InterruptedException)
            } finally { Thread.interrupted() }
            assertEquals(listOf(0), fixture.decoder.rendered)
        }
    }

    @Test fun retiringAudioDuringCatchupDoesNotDelayLastStaleSuccessor() {
        Fixture(listOf(0L, 600_000L, 700_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation().apply { install(1, fixture.player); install(2, audio) }
            fixture.player.audioLedPresentation = presentation
            fixture.player.dropStaleOutput = true
            fixture.decode()
            fixture.step()
            fixture.now.addAndGet(1_000_000_000L)
            presentation.publish(audio, PlayedSourcePoint(8_001_000_000L, fixture.now.get()))
            fixture.decoder.onNonRenderRelease = { presentation.retire(2, audio) }
            fixture.step()
            assertEquals(listOf(1), fixture.decoder.skipped)
            assertEquals(listOf(8_000_000_000L, 8_000_700_000L), fixture.decoder.renderedPts)
            assertEquals(fixture.now.get(), fixture.decoder.renderTimes.last())
        }
    }

    @Test fun audioCatchupRetainsLastFallbackDuePictureWhenSuccessorIsDueOnlyOnAudio() {
        Fixture(listOf(0L, 600_000L, 1_020_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation().apply { install(1, fixture.player); install(2, audio) }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()

            fixture.now.addAndGet(1_000_000_000L)
            presentation.publish(audio, PlayedSourcePoint(8_001_025_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(8_000_000_000L, 8_000_600_000L), fixture.decoder.renderedPts)
            assertTrue(fixture.decoder.skipped.isEmpty())

            presentation.retire(2, audio)
            fixture.step()
            assertEquals(2, fixture.decoder.renderedPts.size)
            fixture.now.addAndGet(20_000_000L)
            fixture.step()
            assertEquals(listOf(8_000_000_000L, 8_000_600_000L, 8_001_020_000L), fixture.decoder.renderedPts)
        }
    }

    @Test fun audioCatchupReleasesNewerDuePictureAndKeepsEarlySuccessor() {
        Fixture(listOf(0L, 600_000L, 980_000L, 1_220_000L)).use { fixture ->
            val audio = Any()
            val presentation = AudioLedPresentation().apply { install(1, fixture.player); install(2, audio) }
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            fixture.now.addAndGet(590_000_000)
            presentation.publish(audio, PlayedSourcePoint(8_000_590_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)

            fixture.now.addAndGet(610_000_000)
            presentation.publish(audio, PlayedSourcePoint(8_001_200_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(8_000_000_000L, 8_000_980_000L), fixture.decoder.renderedPts)
            assertEquals(listOf(1), fixture.decoder.skipped)
            fixture.step()
            assertEquals(listOf(0, 2), fixture.decoder.rendered)

            fixture.now.addAndGet(20_000_000)
            presentation.publish(audio, PlayedSourcePoint(8_001_220_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(0, 2, 3), fixture.decoder.rendered)
            assertEquals(listOf(1), fixture.decoder.skipped)
            assertEquals(2, fixture.decoder.maximumOutstanding)
        }
    }

    @Test fun intentionalFutureHoldRestartsPendingOutputWatchdogAfterRelease() {
        for (outputResumes in listOf(true, false)) {
            Fixture(listOf(0L, 5_000_000L)).use { fixture ->
                fixture.player.audioLedPresentation = AudioLedPresentation().apply { install(1, fixture.player) }
                fixture.decode()
                fixture.now.addAndGet(1_000_000)
                fixture.step()
                assertEquals(listOf(0), fixture.decoder.rendered)

                val pendingPts = 8_005_020_000L
                fixture.decoder.outputAvailable = false
                fixture.offerAndDecode(pendingPts)
                assertEquals(pendingPts, fixture.decoder.inputs.last())
                fixture.now.set(5_000_000_000L)
                fixture.step()
                assertEquals(listOf(0), fixture.decoder.rendered)

                fixture.now.set(6_000_000_000L)
                fixture.step() // Held successor releases; the first nonblocking output poll is empty.
                assertEquals(listOf(0, 1), fixture.decoder.rendered)
                if (outputResumes) {
                    fixture.now.addAndGet(20_000_000L)
                    fixture.decoder.outputAvailable = true
                    fixture.step()
                    fixture.step()
                    assertEquals(pendingPts, fixture.decoder.renderedPts.last())
                } else {
                    fixture.now.addAndGet(3_000_000_000L)
                    fixture.step()
                    fixture.now.incrementAndGet()
                    val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { fixture.step() }
                    assertEquals(VideoFault.OUTPUT_STALL, (failure.cause as VideoPlaybackException).diagnostic.fault)
                }
            }
        }
    }

    @Test fun intentionalFutureSuccessorHoldPausesInputWatchdogUntilPresentationResumes() {
        Fixture(listOf(0L, 5_000_000L)).use { fixture ->
            fixture.player.audioLedPresentation = AudioLedPresentation().apply { install(1, fixture.player) }
            fixture.decode()
            fixture.now.addAndGet(1_000_000)
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            assertEquals(2, fixture.decoder.maximumOutstanding)

            fixture.decoder.inputAvailable = false
            fixture.offerAndDecode(8_005_020_000L)
            fixture.now.set(5_000_000_000L)
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)

            fixture.now.set(6_000_000_000L)
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            fixture.now.addAndGet(3_000_000_000L)
            fixture.step()
            fixture.now.incrementAndGet()
            val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) { fixture.step() }
            assertEquals(VideoFault.INPUT_STALL, (failure.cause as VideoPlaybackException).diagnostic.fault)
        }
    }

    @Test fun audioLedSubmissionsDoNotContributeIndependentDeadlineCadence() {
        val recorder = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
        val session = 8191L
        recorder.grantConsent()
        recorder.sessionStarted("receiver", session)
        val capture = recorder.start("receiver", session, setOf("video.progress", "video.timing"), 10_000, 100)
            .getString("captureId")
        try {
            Fixture(listOf(0L, 20_000L, 40_000L)).use { fixture ->
                fixture.player.diagnosticSession = session
                fixture.player.diagnosticGeneration = 1
                val audio = Any()
                val presentation = AudioLedPresentation().apply { install(1, fixture.player); install(2, audio) }
                fixture.player.audioLedPresentation = presentation
                val tracker = checkNotNull(recorder.videoTiming(session, 1))
                fixture.decode()
                fixture.step()
                repeat(2) {
                    fixture.now.addAndGet(if (it == 0) 10_000_000 else 20_000_000)
                    presentation.publish(audio, PlayedSourcePoint(8_000_021_000L + it * 20_000, fixture.now.get()))
                    fixture.step()
                }
                assertEquals(listOf(0, 1, 2), fixture.decoder.rendered)
                val timing = tracker.snapshot(false).json()
                assertEquals("0", timing.getJSONObject("deadlineCadence").getString("count"))
                assertEquals("1", timing.getJSONObject("suppliedMinusDeadline").getString("count"))
                assertEquals("0", timing.getString("clockUnavailable"))
            }
            recorder.end(capture)
            val records = recorder.fetch(capture, 0, 32).getJSONArray("records")
            val released = (0 until records.length()).mapNotNull {
                records.getJSONObject(it).optJSONObject("data")?.optJSONObject("metrics")
            }.last { it.optString("schema") == "video_progress" && it.optString("videoStage") == "released" }
            assertEquals("3", released.getString("scheduledCount"))
            assertEquals("0", released.getString("lateSchedules"))
            assertEquals("0", released.getString("minDelayUs"))
            assertEquals("10000", released.getString("maxDelayUs"))
        } finally {
            recorder.end(capture)
            recorder.revoke()
            recorder.sessionEnded("receiver", session)
        }
    }

    @Test fun mixedBasisTimingKeepsIndependentExampleAndFrameCounters() {
        val tracker = dev.redrain.cast.diagnostics.DiagnosticVideoTiming(1)
        tracker.decoded(0, 0)
        for (pts in 1L..4L) {
            tracker.decoded(pts, 0)
            if (pts == 4L) break
            val independent = pts == 1L
            val token = tracker.begin(pts, (pts * 1000).takeIf { independent }, pts * 1000, 0,
                independent = independent)
            tracker.finish(token, true)
            tracker.callback(pts, pts * 1000, pts * 1000, 0)
        }
        val timing = tracker.snapshot(false).json()
        assertEquals("1", timing.getJSONObject("latestSchedulingExample").getString("ptsUs"))
        assertEquals("0", timing.getString("clockUnavailable"))
        assertEquals("0", timing.getString("unmatched"))
        assertEquals("1", timing.getString("matched"))
        assertEquals("0", timing.getJSONObject("deadlineCadence").getString("count"))
    }

    @Test fun isolationDrainsHeldAndParkedPicturesUsingEachPicturesOwnMetadata() {
        Fixture(listOf(0L, 20_000L)).use { fixture ->
            fixture.decoder.pictureSize = { if (it == 0) 7 else 19 }
            fixture.player.audioLedPresentation = AudioLedPresentation().apply { install(1, fixture.player) }
            fixture.player.presentationOwnerCurrent = { true }
            fixture.decode()
            fixture.player.presentationOwnerCurrent = { fixture.decoder.maximumOutstanding < 2 }
            fixture.now.addAndGet(1_000_000)
            fixture.step()
            assertTrue(fixture.decoder.rendered.isEmpty())
            assertEquals(2, fixture.decoder.maximumOutstanding)

            assertTrue(fixture.player.requestIsolationMode(VideoPlayer.IsolationMode.DECODE_DROP, { true }) {
                assertTrue(it)
            })
            fixture.step()
            val snapshot = checkNotNull(fixture.player.isolationSnapshot())
            assertEquals(listOf(0, 1), fixture.decoder.skipped)
            assertEquals(2L, snapshot.boundaryHeldPictures)
            assertEquals(2L, snapshot.nonRenderReleaseSuccesses)
            assertEquals(26L, snapshot.outputBytes)
            assertEquals(19, snapshot.maxOutputBytes)
        }
    }

    @Test fun negotiatedFallbackSubmitsEachJustDuePictureInsteadOfChasingFutureSuccessors() {
        Fixture((0..5).map { it * 20_000L }).use { fixture ->
            fixture.player.audioLedPresentation = AudioLedPresentation().apply { install(1, fixture.player) }
            fixture.decode()
            for (index in 0..5) {
                val now = 1_001_000_000L + index * 20_000_000L
                fixture.now.set(now)
                fixture.step()
                assertEquals((0..index).map { 8_000_000_000L + it * 20_000L }, fixture.decoder.renderedPts)
                assertEquals(now, fixture.decoder.renderTimes.last())
            }
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertTrue(fixture.decoder.maximumOutstanding <= 2)
        }
    }

    @Test fun negotiatedFallbackKeepsBoundedCatchupWithoutSubmittingFuturePictures() {
        Fixture((0..10).map { it * 20_000L }).use { fixture ->
            val presentation = AudioLedPresentation()
            presentation.install(1, fixture.player)
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.now.addAndGet(161_000_000)
            fixture.step()
            assertEquals((0..7).toList(), fixture.decoder.skipped)
            assertEquals(listOf(8), fixture.decoder.rendered)
            fixture.step()
            assertEquals(listOf(8), fixture.decoder.rendered)
            fixture.now.addAndGet(19_000_000)
            fixture.step()
            assertEquals(listOf(8, 9), fixture.decoder.rendered)
            assertEquals(listOf(1_161_000_000L, 1_180_000_000L), fixture.decoder.renderTimes)
        }
    }

    @Test fun audioHeldPictureSurvivesFallbackEvenWithADecodedSuccessor() {
        Fixture(listOf(0, 20_000, 40_000)).use { fixture ->
            val presentation = AudioLedPresentation()
            val audio = Any()
            presentation.install(1, fixture.player)
            presentation.install(2, audio)
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            fixture.now.addAndGet(25_000_000)
            presentation.publish(audio, PlayedSourcePoint(8_000_010_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            fixture.now.addAndGet(101_000_000)
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertTrue(fixture.decoder.skipped.isEmpty())
        }
    }

    @Test fun audioLedHoldsEarlyPictureAndDoesNotSubmitItToSurfaceAheadOfTime() {
        Fixture(listOf(0, 20_000)).use { fixture ->
            val presentation = AudioLedPresentation()
            val audio = Any()
            presentation.install(1, fixture.player)
            presentation.install(2, audio)
            fixture.player.audioLedPresentation = presentation
            fixture.decode()
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            fixture.now.addAndGet(25_000_000)
            presentation.publish(audio, PlayedSourcePoint(8_000_010_000L, fixture.now.get() - 1_000_000))
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            presentation.publish(audio, PlayedSourcePoint(8_000_020_000L, fixture.now.get()))
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertEquals(listOf(1_000_000_000L, fixture.now.get()), fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())
        }
    }

    @Test fun audioLedRecoveryKeyPresentsWithoutAudioEvenBeforeIndependentDeadline() {
        Fixture(listOf(20_000)).use { fixture ->
            val presentation = AudioLedPresentation()
            presentation.install(1, fixture.player)
            fixture.player.audioLedPresentation = presentation
            fixture.player.onDecoded = { fixture.player.protectRecoveryPicture(it) }
            fixture.decode()
            fixture.step()
            assertEquals(listOf(fixture.now.get()), fixture.decoder.renderTimes)
        }
    }

    @Test fun rotatedFuturePictureChangesGeometryOnlyAtItsOwnDeadline() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.offerAndDecode(8_000_020_000L, rotation = 90)
            fixture.step()
            assertEquals(listOf(0), fixture.rotations)
            assertEquals(listOf(1_000_000_000L, 1_020_000_000L), fixture.decoder.renderTimes)
            fixture.now.set(1_019_999_999L)
            fixture.step()
            assertEquals(listOf(0), fixture.rotations)
            fixture.now.set(1_020_000_000L)
            fixture.step()
            assertEquals(listOf(0, 90), fixture.rotations)
        }
    }

    @Test fun rotatedPicturesCannotBePerpetuallyReplacedByTheNextFuturePicture() {
        Fixture(listOf(0)).use { fixture ->
            fixture.player.dropStaleOutput = true
            fixture.decode()
            fixture.step()
            fixture.offerAndDecode(8_000_020_000L, rotation = 90)
            fixture.offerAndDecode(8_000_040_000L, rotation = 90)

            for (index in 2..301) {
                // Every step has a newly late picture and a decoded successor still 20 ms ahead.
                fixture.now.set(1_000_000_000L + (index - 1) * 20_000_000L + 1_000L)
                fixture.offerAndDecode(8_000_000_000L + (index + 1) * 20_000L, rotation = 90)
            }

            assertEquals("Rotation must not stall render submissions during continuous decode", 302,
                fixture.decoder.rendered.size)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertEquals(listOf(0, 90), fixture.rotations)
            assertEquals((0..302).map { 8_000_000_000L + it * 20_000L }, fixture.decoder.inputs)
            assertEquals((0..301).map { 1_000_000_000L + it * 20_000_000L }, fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.maximumOutstanding <= 2)
            assertEquals(0L, fixture.timeline.revision())
            assertTrue(fixture.errors.isEmpty())
        }
    }

    @Test fun futurePicturesKeepEveryPresentationDeadline() {
        Fixture(listOf(20_000, 40_000, 60_000)).use { fixture ->
            fixture.decode()
            repeat(3) { fixture.step() }
            assertEquals(listOf(0, 1, 2), fixture.decoder.rendered)
            assertEquals(listOf(1_020_000_000L, 1_040_000_000L, 1_060_000_000L),
                fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertEquals(1_000_000_000L, fixture.now.get())
            assertEquals(1, fixture.decoder.maximumOutstanding)
            assertEquals(3L, fixture.player.videoStatistics().scheduled)
            assertEquals(0L, fixture.player.videoStatistics().skipped)
        }
    }

    @Test fun exactlyDuePictureIsNotReplacedByAFuturePicture() {
        Fixture(listOf(0, 20_000)).use { fixture ->
            fixture.decode()
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            assertEquals(listOf(1_000_000_000L), fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertEquals(listOf(1_000_000_000L, 1_020_000_000L), fixture.decoder.renderTimes)
        }
    }

    @Test fun catchupStopsAtTheFirstFuturePictureInsteadOfDrainingFuturePictures() {
        Fixture(listOf(0, 20_000, 40_000, 60_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(30_000_000)
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.skipped)
            assertEquals(listOf(2), fixture.decoder.rendered)
            assertEquals(listOf(1_040_000_000L), fixture.decoder.renderTimes)
            fixture.step()
            assertEquals(listOf(2, 3), fixture.decoder.rendered)
            assertEquals(listOf(1_040_000_000L, 1_060_000_000L), fixture.decoder.renderTimes)
            assertEquals(2, fixture.decoder.maximumOutstanding)
        }
    }

    @Test fun catchupStopsAtAnExactlyDuePicture() {
        Fixture(listOf(0, 20_000, 40_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(20_000_000)
            fixture.step()
            assertEquals(listOf(0), fixture.decoder.skipped)
            assertEquals(listOf(1), fixture.decoder.rendered)
            assertEquals(listOf(1_020_000_000L), fixture.decoder.renderTimes)
            fixture.step()
            assertEquals(listOf(1, 2), fixture.decoder.rendered)
        }
    }

    @Test fun allLatePicturesStillCatchUpToTheLatestAvailablePicture() {
        Fixture(listOf(0, 20_000, 40_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(500_000_000)
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.skipped)
            assertEquals(listOf(2), fixture.decoder.rendered)
            assertEquals(listOf(1_500_000_000L), fixture.decoder.renderTimes)
            assertEquals(listOf(8_000_000_000L), fixture.decoder.inputs)
            assertEquals(2, fixture.decoder.maximumOutstanding)
        }
    }

    @Test fun catchupStillHasAnEightReplacementBudgetPerStep() {
        Fixture((0..10).map { it * 20_000L }).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(500_000_000)
            fixture.step()
            assertEquals((0..7).toList(), fixture.decoder.skipped)
            assertEquals(listOf(8), fixture.decoder.rendered)
            assertEquals(2, fixture.decoder.maximumOutstanding)
            fixture.step()
            assertEquals((0..7).toList() + 9, fixture.decoder.skipped)
            assertEquals(listOf(8, 10), fixture.decoder.rendered)
        }
    }

    @Test fun clockAdvanceWhileDecodingReevaluatesTheNextHeldPicture() {
        Fixture(listOf(0, 20_000, 40_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(10_000_000)
            fixture.player.onDecoded = { pts ->
                if (pts == 8_000_020_000L) fixture.now.addAndGet(20_000_000)
            }
            fixture.step()
            assertEquals(listOf(0, 1), fixture.decoder.skipped)
            assertEquals(listOf(2), fixture.decoder.rendered)
            assertEquals(listOf(1_040_000_000L), fixture.decoder.renderTimes)
        }
    }

    @Test fun absentAudioClockDoesNotDelayVideoPresentation() {
        Fixture(listOf(0, 20_000)).use { fixture ->
            fixture.decode()
            repeat(2) { fixture.step() }
            assertEquals(listOf(0, 1), fixture.decoder.rendered)
            assertEquals(listOf(1_000_000_000L, 1_020_000_000L), fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())
        }
    }

    @Test fun recoveredPictureSurvivesCatchupAndStaleDropUntilReleased() {
        Fixture(listOf(0, 400_000), listOf(0, 0)).use { fixture ->
            fixture.player.dropStaleOutput = true
            fixture.player.onDecoded = { pts ->
                if (pts == 8_000_000_000L) fixture.player.protectRecoveryPicture(pts)
            }
            fixture.decode()
            fixture.now.addAndGet(800_000_000)

            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            assertEquals(listOf(1_800_000_000L), fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())

            fixture.step()
            assertEquals(listOf(0), fixture.decoder.rendered)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertEquals(1L, fixture.player.videoStatistics().scheduled)
            fixture.now.addAndGet(500_000_000)
            fixture.step()
            assertEquals(listOf(0, 0), fixture.decoder.rendered)
            assertEquals(2L, fixture.player.videoStatistics().scheduled)
            assertEquals(0L, fixture.player.videoStatistics().skipped)
        }
    }

    @Test fun persistentLatePicturesResumeImmediateVideoWithoutChangingAudioOrTimeline() {
        Fixture(listOf(0)).use { fixture ->
            val audio = fixture.clock.anchorObservedAudio(2_000_000, 48_000)
            fixture.clock.audioWritten(2_000_000)
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            fixture.now.addAndGet(300_000_000)

            for (index in 0..5) {
                if (index > 0) fixture.now.addAndGet(100_000_000)
                val pts = 8_000_020_000L + index * 100_000L
                fixture.clock.observeAudio(audio, 300_000L + index * 100_000L, fixture.now.get())
                val audioBefore = fixture.clock.currentUs()
                fixture.offerAndDecode(pts)
                fixture.step()
                assertEquals(audioBefore, fixture.clock.currentUs())
                if (index < 5) assertEquals(0L, fixture.timeline.revision())
            }
            assertEquals(0L, fixture.timeline.revision())
            assertEquals(4, fixture.decoder.skipped.size)
            assertEquals(3, fixture.decoder.rendered.size)
            assertEquals(fixture.now.get(), fixture.decoder.renderTimes.last())

            fixture.now.addAndGet(100_000_000)
            fixture.offerAndDecode(8_000_620_000L)
            fixture.step()
            assertEquals(4, fixture.decoder.rendered.size)
            assertEquals(0L, fixture.timeline.revision())
            assertTrue(fixture.errors.isEmpty())
        }
    }

    @Test fun isolatedLateStaticScreenUpdateIsPresentedAfterBoundedGrace() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            fixture.now.addAndGet(300_000_000)
            fixture.offerAndDecode(8_000_020_000L)
            fixture.step()
            assertEquals(1, fixture.decoder.rendered.size)
            assertTrue(fixture.decoder.skipped.isEmpty())

            fixture.now.addAndGet(499_000_000)
            fixture.step()
            assertEquals(1, fixture.decoder.rendered.size)
            fixture.now.addAndGet(1_000_000)
            fixture.step()
            assertEquals(listOf(1_000_000_000L, 1_800_000_000L), fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())
            repeat(3) { fixture.step() }
            assertEquals(2, fixture.decoder.rendered.size)
            assertEquals(0L, fixture.timeline.revision())
        }
    }

    @Test fun recoveredDeliveryAndFollowingFramesDoNotRetainTransientDelay() {
        for (withAudio in listOf(false, true)) {
            Fixture(listOf(0)).use { fixture ->
                val audio = if (withAudio) fixture.clock.anchorObservedAudio(2_000_000, 48_000) else null
                if (audio != null) {
                    fixture.clock.audioWritten(2_000_000)
                    fixture.clock.observeAudio(audio, 0, fixture.now.get())
                }
                fixture.decode()
                fixture.step()
                fixture.player.dropStaleOutput = true
                fixture.now.addAndGet(300_000_000)
                for (index in 0..5) {
                    if (index > 0) fixture.now.addAndGet(100_000_000)
                    fixture.offerAndDecode(8_000_020_000L + index * 100_000L)
                    fixture.step()
                }
                assertEquals(3, fixture.decoder.rendered.size)
                assertEquals(fixture.now.get(), fixture.decoder.renderTimes.last())

                // Delivery catches up to the original mapping, then resumes normal cadence.
                for (index in 0..4) {
                    fixture.now.addAndGet(20_000_000)
                    if (audio != null) fixture.clock.observeAudio(audio, index * 10_000L, fixture.now.get())
                    val audioBefore = fixture.clock.currentUs()
                    if (audio != null) assertNotNull(audioBefore)
                    fixture.offerAndDecode(8_000_820_000L + index * 20_000L)
                    fixture.step()
                    assertEquals(fixture.now.get(), fixture.decoder.renderTimes.last())
                    assertEquals(audioBefore, fixture.clock.currentUs())
                }
                assertEquals(8, fixture.decoder.rendered.size)
                assertEquals(4, fixture.decoder.skipped.size)
                assertEquals(12, fixture.decoder.inputs.size)
                assertEquals(0L, fixture.timeline.revision())
                assertTrue(fixture.decoder.renderTimes.zipWithNext().all { (a, b) -> b >= a })
                assertTrue(fixture.errors.isEmpty())
            }
        }
    }

    @Test fun lateFallbackEndsAfterRecoveredDeliveryAndRequiresFreshEvidenceOrGrace() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            fixture.now.addAndGet(300_000_000)
            for (index in 0..5) {
                if (index > 0) fixture.now.addAndGet(100_000_000)
                fixture.offerAndDecode(8_000_020_000L + index * 100_000L)
                fixture.step()
            }
            fixture.now.addAndGet(20_000_000)
            fixture.offerAndDecode(8_000_820_000L)
            fixture.step()
            fixture.now.addAndGet(300_000_000)
            fixture.offerAndDecode(8_000_840_000L)
            fixture.step()
            assertEquals(4, fixture.decoder.rendered.size)
            assertEquals(4, fixture.decoder.skipped.size)
            fixture.now.addAndGet(499_000_000)
            fixture.step()
            assertEquals(4, fixture.decoder.rendered.size)
            fixture.now.addAndGet(1_000_000)
            fixture.step()
            assertEquals(5, fixture.decoder.rendered.size)
            assertEquals(0L, fixture.timeline.revision())
        }
    }

    @Test fun isolatedLowRatePicturesKeepTheirOriginalPacingAfterLateFallback() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            for (index in 1..3) {
                fixture.now.set(1_300_000_000L + index * 1_000_000_000L)
                fixture.offerAndDecode(8_000_000_000L + index * 1_000_000L)
                fixture.step()
            }
            assertEquals(listOf(1_000_000_000L, 3_300_000_000L, 3_300_000_000L, 4_300_000_000L),
                fixture.decoder.renderTimes)
            fixture.now.set(6_000_000_000L)
            fixture.offerAndDecode(8_005_000_000L)
            fixture.step()
            repeat(3) { fixture.step() }
            fixture.now.set(11_000_000_000L)
            fixture.offerAndDecode(8_010_000_000L)
            fixture.step()
            assertEquals(listOf(1_000_000_000L, 3_300_000_000L, 3_300_000_000L, 4_300_000_000L,
                6_000_000_000L, 11_000_000_000L),
                fixture.decoder.renderTimes)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertEquals(0L, fixture.timeline.revision())
        }
    }

    @Test fun protectedRecoveryPictureEndsLateFallbackWithoutLosingProtection() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            fixture.now.addAndGet(300_000_000)
            for (index in 0..5) {
                if (index > 0) fixture.now.addAndGet(100_000_000)
                fixture.offerAndDecode(8_000_020_000L + index * 100_000L)
                fixture.step()
            }
            fixture.player.onDecoded = { fixture.player.protectRecoveryPicture(it) }
            fixture.offerAndDecode(8_000_540_000L)
            fixture.step()
            assertEquals(4, fixture.decoder.rendered.size)
            assertEquals(fixture.now.get(), fixture.decoder.renderTimes.last())
            fixture.player.onDecoded = {}
            fixture.offerAndDecode(8_000_545_000L)
            fixture.step()
            assertEquals(4, fixture.decoder.rendered.size)
            assertEquals(4, fixture.decoder.skipped.size)
            fixture.now.addAndGet(500_000_000)
            fixture.step()
            assertEquals(5, fixture.decoder.rendered.size)
            assertEquals(0L, fixture.timeline.revision())
        }
    }

    @Test fun briefStaleRunAndOrdinaryLagDoNotReanchor() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            fixture.now.addAndGet(300_000_000)
            fixture.offerAndDecode(8_000_020_000L)
            fixture.step()
            fixture.now.addAndGet(100_000_000)
            fixture.offerAndDecode(8_000_120_000L)
            fixture.step()
            fixture.now.addAndGet(500_000_000)
            fixture.offerAndDecode(8_000_700_000L)
            fixture.step()
            assertEquals(0L, fixture.timeline.revision())
            assertEquals(1, fixture.decoder.skipped.size)
            assertEquals(3, fixture.decoder.rendered.size)
            assertEquals(fixture.now.get(), fixture.decoder.renderTimes.last())
        }
    }

    @Test fun protectedRecoveryPictureResetsStaleEvidenceWithoutReanchoring() {
        Fixture(listOf(0)).use { fixture ->
            fixture.decode()
            fixture.step()
            fixture.player.dropStaleOutput = true
            fixture.now.addAndGet(300_000_000)
            fixture.offerAndDecode(8_000_020_000L)
            fixture.step()
            fixture.now.addAndGet(100_000_000)
            fixture.offerAndDecode(8_000_120_000L)
            fixture.step()
            fixture.player.onDecoded = { fixture.player.protectRecoveryPicture(it) }
            fixture.now.addAndGet(500_000_000)
            fixture.offerAndDecode(8_000_620_000L)
            fixture.step()
            assertEquals(0L, fixture.timeline.revision())
            assertEquals(3, fixture.decoder.rendered.size)
            fixture.player.onDecoded = {}
            fixture.now.addAndGet(100_000_000)
            fixture.offerAndDecode(8_000_720_000L)
            fixture.step()
            fixture.now.addAndGet(100_000_000)
            fixture.offerAndDecode(8_000_820_000L)
            fixture.step()
            assertEquals(0L, fixture.timeline.revision())
            assertEquals(2, fixture.decoder.skipped.size)
            assertEquals(3, fixture.decoder.rendered.size)
        }
    }

    @Test(timeout = 5000) fun retirementDuringCatchupInterruptsDecodeWithoutPresentingOrReportingFailure() {
        Fixture(listOf(0, 20_000, 40_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(10_000_000)
            val entered = CountDownLatch(1)
            val gate = CountDownLatch(1)
            fixture.player.onDecoded = {
                entered.countDown()
                assertTrue(gate.await(2, TimeUnit.SECONDS))
            }
            try {
                fixture.player.start()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                fixture.player.close()
                assertTrue(fixture.decoder.closed)
                assertTrue(fixture.decoder.rendered.isEmpty())
                assertTrue(fixture.errors.isEmpty())
                assertThrows(TrackStoppedException::class.java) {
                    fixture.player.tryOffer(AccessUnit(8_000_060_000, byteArrayOf(1)))
                }
            } finally { gate.countDown() }
        }
    }

    @Test fun unexpectedCatchupInterruptionReportsFailureWithoutPresenting() {
        Fixture(listOf(0, 20_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(10_000_000)
            val failed = CountDownLatch(1)
            fixture.onFailure = { failed.countDown() }
            fixture.player.onDecoded = { throw InterruptedException("test interruption") }
            fixture.player.start()
            assertTrue(failed.await(2, TimeUnit.SECONDS))
            assertEquals(listOf("DECODER_FAILED: Playback interrupted unexpectedly"), fixture.errors)
            assertTrue(fixture.decoder.rendered.isEmpty())
        }
    }

    @Test fun retirementFromDecodedCallbackStopsFurtherReplacementAndPresentation() {
        Fixture(listOf(0, 20_000, 40_000)).use { fixture ->
            fixture.decode()
            fixture.now.addAndGet(10_000_000)
            val retired = CountDownLatch(1)
            fixture.player.onDecoded = {
                fixture.player.halt()
                retired.countDown()
            }
            fixture.player.start()
            assertTrue(retired.await(2, TimeUnit.SECONDS))
            fixture.player.close()
            assertTrue(fixture.decoder.closed)
            assertTrue(fixture.decoder.skipped.isEmpty())
            assertTrue(fixture.decoder.rendered.isEmpty())
            assertTrue(fixture.errors.isEmpty())
            assertEquals(2, fixture.decoder.maximumOutstanding)
        }
    }

    private class Fixture(offsets: List<Long>, indices: List<Int> = offsets.indices.toList(),
                          frameRate: Int = 50) : AutoCloseable {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = VideoSchedulingTimeline(now::get)
        val decoder = Decoder(offsets, indices)
        val errors = mutableListOf<String>()
        val rotations = mutableListOf<Int>()
        var onFailure: () -> Unit = {}
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), frameRate),
            clock, { code, detail -> errors.add("$code: $detail"); onFailure() }, decoder,
            onRotation = rotations::add, videoTimeline = timeline)
        private val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        fun decode() {
            player.offer(AccessUnit(8_000_000_000, byteArrayOf(1), true))
            step()
        }
        fun offerAndDecode(ptsUs: Long, rotation: Int = 0) {
            player.offer(AccessUnit(ptsUs, byteArrayOf(1), rotation = rotation))
            step()
        }
        fun step() { step.invoke(player) }
        override fun close() = player.close()
    }

    private class Decoder(private val offsets: List<Long>, private val indices: List<Int>) : VideoDecoder {
        override val description = "Catch-up test decoder"
        val inputs = mutableListOf<Long>()
        val rendered = mutableListOf<Int>()
        val renderedPts = mutableListOf<Long>()
        val renderTimes = mutableListOf<Long>()
        val skipped = mutableListOf<Int>()
        private val outputs = ArrayDeque<VideoOutput>()
        private val labelsByBuffer = mutableMapOf<Int, Pair<Int, Long>>()
        private var nextBufferIndex = 0
        private var outstanding = 0
        var maximumOutstanding = 0
        var closed = false
        var pictureSize: (Int) -> Int = { 1 }
        var inputAvailable = true
        var bufferCapacity = Int.MAX_VALUE
        var onInputPoll: () -> Unit = {}
        var onOutputPoll: () -> Unit = {}
        var onNonRenderRelease: () -> Unit = {}
        var onRenderRelease: () -> Unit = {}
        var outputAvailable = true
        override fun dequeueInput(): Int {
            onInputPoll()
            return if (inputAvailable && outputs.size + outstanding < bufferCapacity) 0 else -1
        }
        override fun input(index: Int): ByteBuffer = ByteBuffer.allocate(1)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            inputs.add(ptsUs)
            offsets.forEachIndexed { picture, offset ->
                val bufferIndex = nextBufferIndex++
                outputs.addLast(VideoOutput(bufferIndex, ptsUs + offset, pictureSize(picture), 0))
                labelsByBuffer[bufferIndex] = indices[picture] to (ptsUs + offset)
            }
        }
        override fun dequeueOutput(): VideoOutput? {
            onOutputPoll()
            return (if (outputAvailable) outputs.removeFirstOrNull() else null)?.also {
                outstanding++
                maximumOutstanding = maxOf(maximumOutstanding, outstanding)
            }
        }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            val (label, pts) = checkNotNull(labelsByBuffer.remove(index))
            if (renderAtNs == null) {
                skipped.add(label)
                onNonRenderRelease()
            } else {
                onRenderRelease()
                rendered.add(label)
                renderedPts.add(pts)
                renderTimes.add(renderAtNs)
            }
            outstanding--
        }
        override fun close() { closed = true }
    }
}
