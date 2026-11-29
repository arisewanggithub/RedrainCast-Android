package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

class VideoPipelineTest {
    private val format = VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 50)

    @Test fun recoveredStaticPictureIsNotLostWhenItArrivesLate() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(2_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(source, 0, now.get())
        timeline.refreshAfterDiscard()
        timeline.finishRefresh(checkNotNull(timeline.claimRefresh()), requested = true)
        timeline.recoveryCompleted()
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline).apply { dropStaleOutput = true }
        try {
            player.start()
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true))
            await { decoder.rendered.isNotEmpty() || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(1, decoder.rendered.size)
        } finally { player.close() }
    }

    @Test fun audioLedVideoRetainsFutureStaticPicturesRatherThanCreatingARefreshGap() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48000)
        clock.audioWritten(600_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val refreshes = AtomicInteger()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline).apply {
            onAudioRefresh = {
                refreshes.incrementAndGet()
                timeline.finishRefresh(it, requested = true)
                timeline.recoveryCompleted()
            }
        }
        try {
            player.start()
            player.offer(AccessUnit(1_520_000, byteArrayOf(1), true))
            player.offer(AccessUnit(1_540_000, byteArrayOf(1), false))
            await { decoder.inputs.size == 2 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(2, decoder.inputs.size)
            assertTrue(decoder.rendered.isEmpty())
            now.addAndGet(20_000_000)
            clock.observeAudio(source, 520_000, now.get())
            await { decoder.rendered.size == 2 || errors.isNotEmpty() }
            assertEquals(listOf(now.get(), now.get() + 20_000_000), decoder.renderTimes.toList())
            now.addAndGet(300_000_000)
            clock.observeAudio(source, 540_000, now.get())
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(0, refreshes.get())
            assertTrue(decoder.skipped.isEmpty())
        } finally { player.close() }
    }

    @Test fun audioLedLowFrameRateWith442msLeadPresentsInOrderWithoutReplacement() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(4_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            repeat(24) { index ->
                val elapsedUs = index * 83_333L
                now.set(1_000_000_000 + elapsedUs * 1_000)
                clock.observeAudio(source, elapsedUs, now.get())
                decoder.presentDue(now.get())
                player.offer(AccessUnit(1_442_000 + elapsedUs, byteArrayOf(1), index == 0))
                await { decoder.rendered.size > index || errors.isNotEmpty() }
                assertTrue(errors.toString(), errors.isEmpty())
            }
            decoder.presentDue(now.addAndGet(500_000_000))
            assertEquals((1..24).toList(), decoder.presented.toList())
            assertTrue(decoder.skipped.toString(), decoder.skipped.isEmpty())
            assertEquals(1_442_000_000L, decoder.renderTimes.first())
            assertEquals(decoder.renderTimes.sorted(), decoder.renderTimes.toList())
            assertTrue(decoder.maximumOutstanding.get() <= 2)
        } finally { player.close() }
    }

    @Test(timeout = 30_000) fun sustained860msLeadKeeps12fpsForTenMinutesWithBoundedCodecAndSurface() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(393_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false, maxCodecBuffered = 8)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            repeat(7200) { index ->
                val elapsedUs = index * 1_000_000L / 12
                now.set(1_000_000_000 + elapsedUs * 1000)
                // Steady native output: 120 ms writable/client buffer, 273 ms
                // consumed-to-presented transit. Remaining lead is upstream audio.
                clock.audioWritten(elapsedUs + 393_000)
                clock.observeAudio(source, elapsedUs, now.get(), AudioOutputTiming(48_000, 5760,
                    (elapsedUs + 393_000) * 48_000 / 1_000_000,
                    (elapsedUs + 273_000) * 48_000 / 1_000_000,
                    elapsedUs * 48_000 / 1_000_000, 0, AudioClockSource.TIMESTAMP,
                    positionAtNs = now.get()))
                decoder.presentDue(now.get())
                player.offer(AccessUnit(1_860_000 + elapsedUs, byteArrayOf(1), index == 0))
                await { decoder.inputs.size > index || errors.isNotEmpty() }
                assertTrue(errors.toString(), errors.isEmpty())
            }
            repeat(12) { tick ->
                val elapsedUs = (7199L + tick + 1) * 1_000_000 / 12
                now.set(1_000_000_000 + elapsedUs * 1000)
                clock.audioWritten(elapsedUs + 393_000)
                clock.observeAudio(source, elapsedUs, now.get())
                decoder.presentDue(now.get())
                val expected = (((elapsedUs - 360_000) * 12 / 1_000_000) + 1).coerceAtMost(7200).toInt()
                await { decoder.rendered.size >= expected || errors.isNotEmpty() }
            }
            decoder.presentDue(now.get())
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals((1..7200).toList(), decoder.presented.toList())
            assertTrue(decoder.skipped.toString(), decoder.skipped.isEmpty())
            assertEquals(1_860_000_000L, decoder.renderTimes.first())
            assertEquals(decoder.renderTimes.sorted(), decoder.renderTimes.toList())
            assertTrue(decoder.maximumCodecBuffered.get() <= 8)
            assertTrue(decoder.maximumSurfaceBuffered.get() <= 8)
            assertEquals(12.0, decoder.presented.size / 600.0, 0.001)
        } finally { player.close() }
    }

    @Test fun audioLedFutureSurfaceQueueIsBoundedAndHeldPictureCanRecover() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(1_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            repeat(8) { index ->
                player.offer(AccessUnit(1_442_000 + index * 1_000L, byteArrayOf(1), index == 0))
                await { decoder.rendered.size > index || errors.isNotEmpty() }
            }
            player.offer(AccessUnit(1_450_000, byteArrayOf(1)))
            player.offer(AccessUnit(1_451_000, byteArrayOf(1)))
            await { decoder.inputs.size == 10 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(8, decoder.rendered.size)
            assertTrue(decoder.skipped.isEmpty())
            now.addAndGet(450_000_000)
            clock.observeAudio(source, 450_000, now.get())
            await { decoder.rendered.size == 10 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            decoder.presentDue(now.addAndGet(500_000_000))
            assertEquals((1..10).toList(), decoder.presented.toList())
            assertEquals(decoder.renderTimes.sorted(), decoder.renderTimes.toList())
        } finally { player.close() }
    }

    @Test fun continuousInputBeyondCodecAndSchedulingCapacityReportsBoundedAdmissionPressure() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(1_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false, maxCodecBuffered = 2)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            repeat(8) { index ->
                player.offer(AccessUnit(1_442_000 + index * 1000L, byteArrayOf(1), index == 0))
                await { decoder.rendered.size > index || errors.isNotEmpty() }
            }
            repeat(2) { player.offer(AccessUnit(1_450_000 + it * 1000L, byteArrayOf(1))) }
            await { decoder.inputs.size == 10 || errors.isNotEmpty() }
            var pressure: QueuePressure? = null
            for (index in 10 until 100) {
                pressure = player.tryOffer(AccessUnit(1_442_000 + index * 1000L, byteArrayOf(1)))
                if (pressure != null) break
            }
            assertNotNull("Overload was silently admitted without a bound", pressure)
            assertTrue(checkNotNull(pressure).queuedPackets <= 48)
            assertEquals(8, decoder.rendered.size)
            assertTrue(decoder.maximumCodecBuffered.get() <= 2)
            assertTrue(decoder.maximumSurfaceBuffered.get() <= 8)
            assertTrue(errors.toString(), errors.isEmpty())
        } finally { player.close() }
    }

    @Test fun audioLedRecoveryDoesNotSubmitNewPicturesWhileClockIsUnavailable() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(1_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            player.offer(AccessUnit(1_442_000, byteArrayOf(1), true))
            await { decoder.rendered.size == 1 || errors.isNotEmpty() }
            clock.beginAudioRecovery()
            player.offer(AccessUnit(1_462_000, byteArrayOf(1)))
            await { decoder.skipped.isNotEmpty() || errors.isNotEmpty() }
            assertEquals(1, decoder.rendered.size)
            assertTrue(errors.toString(), errors.isEmpty())
            clock.endAudioRecovery()
            clock.observeAudio(source, 20_000, now.get())
            timeline.claimRefresh()?.let { timeline.finishRefresh(it, requested = true) }
            timeline.recoveryCompleted()
            player.offer(AccessUnit(1_482_000, byteArrayOf(1)))
            await { decoder.rendered.size == 2 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(1, 3), decoder.rendered.toList())
            assertEquals(decoder.renderTimes.sorted(), decoder.renderTimes.toList())
        } finally { player.close() }
    }

    @Test fun audioLedRotationWaitsForEarlierScheduledPictures() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(1_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val rotations = ConcurrentLinkedQueue<Int>()
        val decoded = AtomicInteger()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            onRotation = rotations::add, videoTimeline = timeline).apply { onDecoded = { decoded.incrementAndGet() } }
        try {
            player.start()
            player.offer(AccessUnit(1_442_000, byteArrayOf(1), true, 0))
            await { decoder.rendered.size == 1 || errors.isNotEmpty() }
            player.offer(AccessUnit(1_462_000, byteArrayOf(1), false, 90))
            await { decoded.get() == 2 || errors.isNotEmpty() }
            assertEquals(listOf(0), rotations.toList())
            assertEquals(1, decoder.rendered.size)
            now.addAndGet(462_000_000)
            decoder.presentDue(now.get())
            clock.observeAudio(source, 462_000, now.get())
            await { decoder.rendered.size == 2 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(0, 90), rotations.toList())
            assertEquals(listOf(1), decoder.presented.toList())
        } finally { player.close() }
    }

    @Test fun missingLastRenderedCallbackDoesNotFailRotationAndLayoutCommitIsStillRequired() =
        rotationWithMissingCallback(dropPicture = false)

    @Test fun droppedLastSurfacePictureDoesNotFailRotationAndLayoutCommitIsStillRequired() =
        rotationWithMissingCallback(dropPicture = true)

    private fun rotationWithMissingCallback(dropPicture: Boolean) {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(2_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false, observeRendering = true, deliverRenderedCallbacks = false)
        val errors = ConcurrentLinkedQueue<String>()
        val decoded = AtomicInteger()
        val requests = ConcurrentLinkedQueue<Int>()
        val acknowledgement = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline, prepareRotation = { rotation, owns, applied ->
                assertTrue(owns())
                requests.add(rotation)
                if (rotation == 0) applied() else acknowledgement.set(applied)
            }).apply { onDecoded = { decoded.incrementAndGet() } }
        try {
            player.start()
            player.offer(AccessUnit(1_442_000, byteArrayOf(1), true, 0))
            await { decoder.rendered.size == 1 || errors.isNotEmpty() }
            player.offer(AccessUnit(1_462_000, byteArrayOf(1), false, 90))
            await { decoded.get() == 2 || errors.isNotEmpty() }
            now.addAndGet(500_000_000)
            clock.observeAudio(source, 500_000, now.get())
            if (dropPicture) decoder.dropDue(now.get()) else decoder.presentDue(now.get())
            await { acknowledgement.get() != null || errors.isNotEmpty() }
            assertEquals(if (dropPicture) emptyList<Int>() else listOf(1), decoder.presented.toList())
            assertEquals(1, decoder.rendered.size)
            now.addAndGet(100_000_000)
            clock.observeAudio(source, 600_000, now.get())
            assertEquals(1, decoder.rendered.size)
            checkNotNull(acknowledgement.get()).invoke()
            await { decoder.rendered.size == 2 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(0, 90), requests.toList())
            assertEquals(now.get(), decoder.renderTimes.last())
            now.addAndGet(4_000_000_000)
            clock.audioWritten(6_000_000)
            clock.observeAudio(source, 4_600_000, now.get())
            decoder.presentDue(now.get())
            assertTrue(errors.toString(), errors.isEmpty())
        } finally { player.close() }
    }

    @Test fun rotationAcknowledgementAfterCloseCannotReleaseOwnedOutput() {
        val clock = PlaybackClock().apply { anchorVideo(1_000_000) }
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val acknowledgement = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
        val ownership = java.util.concurrent.atomic.AtomicReference<(() -> Boolean)?>(null)
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            prepareRotation = { _, owns, applied -> ownership.set(owns); acknowledgement.set(applied) })
        try {
            player.start()
            player.offer(AccessUnit(1_000_000, byteArrayOf(1), true, 90))
            await { acknowledgement.get() != null || errors.isNotEmpty() }
            player.close()
            assertFalse(checkNotNull(ownership.get()).invoke())
            checkNotNull(acknowledgement.get()).invoke()
            assertTrue(decoder.rendered.isEmpty())
            assertTrue(decoder.closed)
            assertTrue(errors.toString(), errors.isEmpty())
        } finally { if (!decoder.closed) player.close() }
    }

    @Test fun audioClockJumpCannotScheduleNewerPictureBeforeAlreadySubmittedPicture() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(1_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            player.offer(AccessUnit(1_442_000, byteArrayOf(1), true))
            await { decoder.rendered.size == 1 || errors.isNotEmpty() }
            now.addAndGet(10_000_000)
            clock.observeAudio(source, 400_000, now.get())
            player.offer(AccessUnit(1_462_000, byteArrayOf(1)))
            await { decoder.rendered.size == 2 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(1_442_000_000L, 1_442_000_000L), decoder.renderTimes.toList())
        } finally { player.close() }
    }

    @Test fun audioClockLossDiscardsAnUnreleasedFuturePicture() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val source = clock.anchorObservedAudio(1_000_000, 48_000)
        clock.audioWritten(1_000_000)
        clock.observeAudio(source, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val decoded = AtomicInteger()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline).apply { onDecoded = { decoded.incrementAndGet() } }
        try {
            player.start()
            player.offer(AccessUnit(1_600_000, byteArrayOf(1), true))
            await { decoded.get() == 1 || errors.isNotEmpty() }
            assertTrue(decoder.rendered.isEmpty())
            clock.beginAudioRecovery()
            await { decoder.skipped.size == 1 || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(1), decoder.skipped.toList())
            assertTrue(decoder.rendered.isEmpty())
        } finally { player.close() }
    }

    @Test fun optInVideoWorkerSchedulesWithoutTakingAudioClockMonitor() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = clock.videoTimeline(audioLed = true)
        val audio = clock.anchorObservedAudio(8_000_000_000, 48000)
        clock.audioWritten(100_000)
        clock.observeAudio(audio, 0, now.get())
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            synchronized(clock) {
                player.start()
                player.offer(AccessUnit(8_000_000_000, byteArrayOf(1), true))
                await { decoder.rendered.isNotEmpty() || errors.isNotEmpty() }
                assertTrue(errors.toString(), errors.isEmpty())
                assertEquals(1, decoder.rendered.size)
            }
        } finally { player.close() }
    }

    @Test fun optInVideoWorkerConsumesDependenciesButDiscardsWhileAudioUnavailable() {
        val clock = PlaybackClock()
        val timeline = clock.videoTimeline(audioLed = true)
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            videoTimeline = timeline)
        try {
            player.start()
            repeat(3) { index ->
                player.offer(AccessUnit(8_000_000_000 + index * 20_000L, byteArrayOf(1), index == 0))
                await { decoder.skipped.size > index || errors.isNotEmpty() }
            }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(3, decoder.inputs.size)
            assertEquals(3, decoder.skipped.size)
            assertTrue(decoder.rendered.isEmpty())
        } finally { player.close() }
    }

    @Test fun presentationRotationChangesWithoutReplacingTheDecoderOrCompressedStream() {
        val decoder = FakeDecoder(block = false)
        val clock = PlaybackClock()
        val errors = ConcurrentLinkedQueue<String>()
        val rotations = ConcurrentLinkedQueue<Int>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder,
            onRotation = rotations::add)
        try {
            player.start()
            for ((index, rotation) in listOf(0, 90, 180, 270, 0).withIndex()) {
                player.offer(AccessUnit(8_000_000_000 + index * 20_000L, byteArrayOf(1), index == 0, rotation))
                await { rotations.size > index || errors.isNotEmpty() }
            }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(0, 90, 180, 270, 0), rotations.toList())
            assertEquals(5, decoder.inputs.size)
            assertFalse(decoder.closed)
        } finally { player.close() }
        assertTrue(decoder.closed)
    }

    @Test fun anIsolatedDecodedFrameDelayedBySchedulingStillPresentsWithoutCancellingCast() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get).apply { anchorVideo(8_000_000_000) }
        val decoder = FakeDecoder()
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder)
        try {
            player.start()
            player.offer(AccessUnit(8_000_000_000, byteArrayOf(1), true))
            assertTrue(decoder.outputReady.await(2, TimeUnit.SECONDS))
            now.addAndGet(500_000_000)
            decoder.resume.countDown()
            await { decoder.rendered.isNotEmpty() || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(1, decoder.rendered.size)
            assertEquals(listOf(now.get()), decoder.renderTimes.toList())
            assertEquals(1, decoder.inputs.size)
        } finally { decoder.resume.countDown(); player.close() }
        assertTrue(decoder.closed)
    }

    @Test fun catchupSkipsOnlyAnOlderDecodedPictureAndRendersTheLatestAvailable() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get).apply { anchorVideo(8_000_000_000) }
        val decoder = FakeDecoder(pictures = { pts, index ->
            listOf(VideoOutput(index, pts, 1, 0), VideoOutput(index + 100, pts + 400_000, 1, 1))
        })
        val errors = ConcurrentLinkedQueue<String>()
        val events = ConcurrentLinkedQueue<VideoDiagnostic>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder, onPresentation = events::add)
        try {
            player.start()
            player.offer(AccessUnit(8_000_000_000, byteArrayOf(1), true))
            assertTrue(decoder.outputReady.await(2, TimeUnit.SECONDS))
            now.addAndGet(500_000_000)
            decoder.resume.countDown()
            await { decoder.rendered.isNotEmpty() || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(101), decoder.rendered.toList())
            assertEquals(listOf(1), decoder.skipped.toList())
            assertEquals(listOf(8_000_000_000L), decoder.inputs.toList())
            assertTrue(events.toString(), events.any { it.decodedSkipped == 1L })
            assertTrue(decoder.maximumOutstanding.get() <= 2)
        } finally { decoder.resume.countDown(); player.close() }
    }

    @Test fun missingKeyframeAndCapacityFailuresKeepExactProductionStageAndNumbers() {
        val keyframe = failed(FakeDecoder(block = false), keyFrame = false)
        assertEquals(VideoFault.FIRST_KEYFRAME, keyframe.fault)
        assertEquals(VideoStage.INPUT_KEYFRAME, keyframe.stage)
        assertFalse(keyframe.inputKeyFrame)
        val capacity = failed(FakeDecoder(block = false, capacity = 0))
        assertEquals(VideoFault.INPUT_CAPACITY, capacity.fault)
        assertEquals(VideoStage.INPUT_BUFFER, capacity.stage)
        assertEquals(1, capacity.inputBytes)
        assertEquals(0, capacity.inputCapacity)
        val missing = failed(FakeDecoder(block = false, missingInput = true))
        assertEquals(VideoFault.INPUT_BUFFER, missing.fault)
    }

    @Test fun codecResourceAndUnknownApiErrorsDoNotBecomeUnsupportedFormatOrLeakVendorText() {
        for (error in listOf(
            VideoCodecFailure(1100, false, true, IllegalStateException("private vendor details")),
            VideoCodecFailure(1101, true, false, IllegalStateException("private vendor details")),
            VideoCodecFailure(-1234, false, false, IllegalStateException("private vendor details")),
            IllegalStateException("private vendor details")
        )) {
            val diagnostic = failed(FakeDecoder(block = false, inputFailure = error))
            assertEquals(VideoStage.INPUT_DEQUEUE, diagnostic.stage)
            assertTrue(diagnostic.fault in setOf(VideoFault.CODEC_RESOURCE, VideoFault.CODEC_RECLAIMED, VideoFault.CODEC_API))
            if (error is VideoCodecFailure) {
                assertEquals(error.errorCode, diagnostic.codecError)
                assertEquals(error.recoverable, diagnostic.codecRecoverable)
                assertEquals(error.transient, diagnostic.codecTransient)
                assertEquals("CodecException", diagnostic.exceptionType)
            }
            assertFalse(diagnostic.logMessage().contains("private"))
        }
    }

    @Test fun outputMetadataPtsAndUnexpectedEosStayFatalInsteadOfBeingDroppedAsLate() {
        for ((picture, fault) in listOf(
            VideoOutput(1, 8_000_000_000, -1, 0) to VideoFault.OUTPUT_METADATA,
            VideoOutput(1, -1, 1, 0) to VideoFault.OUTPUT_PTS,
            VideoOutput(1, 8_000_000_000, 1, 4) to VideoFault.END_OF_STREAM
        )) {
            val diagnostic = failed(FakeDecoder(block = false, pictures = { _, _ -> listOf(picture) }))
            assertEquals(fault, diagnostic.fault)
            assertEquals(VideoStage.OUTPUT_VALIDATE, diagnostic.stage)
            assertEquals(picture.size, diagnostic.outputBytes)
            assertEquals(picture.flags, diagnostic.outputFlags)
        }
    }

    @Test fun decreasingDecodedPtsRemainFatalEvenWhenBothFramesAreLate() {
        val diagnostic = failed(FakeDecoder(block = false, pictures = { pts, index ->
            listOf(VideoOutput(index, pts, 1, 0), VideoOutput(index + 100, pts - 1, 1, 0))
        }), advance = true)
        assertEquals(VideoFault.OUTPUT_PTS, diagnostic.fault)
        assertNotNull(diagnostic.delayUs)
    }

    @Test fun realInputOutputStallsRemainBoundedAtThreeSeconds() {
        val output = failed(FakeDecoder(block = false, pictures = { _, _ -> emptyList() }), advance = true)
        assertEquals(VideoFault.OUTPUT_STALL, output.fault)
        assertEquals(1L, output.queuedFrames)
        assertTrue(output.outputWaitUs > 3_000_000)
        val input = failed(FakeDecoder(block = false, inputUnavailable = true), advance = true)
        assertEquals(VideoFault.INPUT_STALL, input.fault)
        assertEquals(VideoStage.INPUT_DEQUEUE, input.stage)
        assertTrue(input.inputWaitUs > 3_000_000)
    }

    @Test fun futureDecodedPicturePresentsImmediatelyWithoutAnAudioMasterWait() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get).apply {
            anchorVideo(8_000_000_000)
            anchorAudio(8_000_000_000) { 0 }
            audioWritten(20_000)
        }
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code $detail") }, decoder)
        try {
            player.start()
            player.offer(AccessUnit(8_005_000_000, byteArrayOf(1), true))
            await { decoder.rendered.isNotEmpty() || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(1, decoder.rendered.size)
            assertEquals(1_000_000_000L, now.get())
        } finally { player.close() }
    }

    @Test fun futureVideoPictureIsScheduledAgainstItsPtsWithoutBlockingTheWorker() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get).apply { anchorVideo(8_000_000_000) }
        val decoder = FakeDecoder(block = false)
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code $detail") }, decoder)
        try {
            player.start()
            player.offer(AccessUnit(8_000_050_000, byteArrayOf(1), true))
            await { decoder.rendered.isNotEmpty() || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(listOf(1_050_000_000L), decoder.renderTimes.toList())
            assertEquals(1_000_000_000L, now.get())
        } finally { player.close() }
    }

    @Test fun unsupportedSelectionAndConfigurationFailuresRetainDifferentInitializationCauses() {
        val clock = PlaybackClock()
        val unsupported = assertThrows(VideoPlaybackException::class.java) {
            VideoPlayer(format, clock, { _, _ -> }, factory = { _, _ ->
                throw VideoInitializationFailure(VideoStage.SELECT, PlaybackException("private selector", "UNSUPPORTED_CONFIG"))
            }, generation = 2)
        }
        assertEquals("UNSUPPORTED_CONFIG", unsupported.code)
        assertEquals(VideoFault.UNSUPPORTED, unsupported.diagnostic.fault)
        assertEquals(2L, unsupported.diagnostic.generation)
        val api = assertThrows(VideoPlaybackException::class.java) {
            VideoPlayer(format, clock, { _, _ -> }, factory = { _, _ ->
                throw VideoInitializationFailure(VideoStage.CONFIGURE, IllegalArgumentException("private vendor format"))
            })
        }
        assertEquals("DECODER_FAILED", api.code)
        assertEquals(VideoStage.CONFIGURE, api.diagnostic.stage)
        assertEquals(VideoFault.CODEC_API, api.diagnostic.fault)
        assertFalse(api.message.orEmpty().contains("private"))
    }

    @Test fun latestOutputProvesProgressEvenIfCodecOmittedAnEarlierPictureBeforeStaticScreen() {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get).apply { anchorVideo(8_000_000_000) }
        now.addAndGet(80_000_000)
        val decoder = FakeDecoder(block = false, pictures = { pts, index ->
            if (index == 1) emptyList() else listOf(VideoOutput(index, pts, 1, 0))
        })
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder)
        try {
            player.start()
            player.offer(AccessUnit(8_000_000_000, byteArrayOf(1), true))
            player.offer(AccessUnit(8_000_020_000, byteArrayOf(1)))
            await { decoder.rendered.size == 1 || errors.isNotEmpty() }
            now.addAndGet(4_000_000_000)
            Thread.sleep(25)
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(2, decoder.inputs.size)
        } finally { player.close() }
    }

    @Test fun startupObservationFailureStillReleasesTheOwnedDecoder() {
        val decoder = FakeDecoder(block = false)
        val failure = assertThrows(VideoPlaybackException::class.java) {
            VideoPlayer(format, PlaybackClock(), { _, _ -> }, decoder,
                onPresentation = { throw IllegalStateException("private observer detail") })
        }
        assertTrue(decoder.closed)
        assertEquals(VideoStage.START, failure.diagnostic.stage)
        assertFalse(failure.message.orEmpty().contains("private"))
    }

    @Test fun outputDequeueAndReleaseFailuresKeepTheirActualApiStage() {
        val dequeue = failed(FakeDecoder(block = false, outputFailure = IllegalStateException("private vendor output")))
        assertEquals(VideoStage.OUTPUT_DEQUEUE, dequeue.stage)
        assertEquals(VideoFault.CODEC_API, dequeue.fault)
        val release = failed(FakeDecoder(block = false,
            releaseFailure = VideoCodecFailure(-1010, false, false, IllegalStateException("private vendor release"))),
            advance = true)
        assertEquals(VideoStage.OUTPUT_RELEASE, release.stage)
        assertEquals(-1010, release.codecError)
        assertNotNull(release.delayUs)
    }

    private fun failed(decoder: FakeDecoder, keyFrame: Boolean = true, ptsOffset: Long = 0, advance: Boolean = false): VideoDiagnostic {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get).apply { anchorVideo(8_000_000_000) }
        val errors = ConcurrentLinkedQueue<String>()
        val player = VideoPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, decoder, generation = 3)
        try {
            player.start()
            player.offer(AccessUnit(8_000_000_000 + ptsOffset, byteArrayOf(1), keyFrame))
            if (advance) {
                repeat(12) {
                    if (errors.isEmpty()) { Thread.sleep(5); now.addAndGet(1_000_000_000) }
                }
            }
            await { errors.isNotEmpty() }
            assertEquals(1, errors.size)
            val detail = errors.single()
            assertFalse(detail, detail.contains("private"))
            val diagnostic = checkNotNull(VideoDiagnostic.fromLocalDetail(detail)) { detail }
            assertEquals(3L, diagnostic.generation)
            return diagnostic
        } finally { decoder.resume.countDown(); player.close() }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("Actual video worker made no progress", condition())
    }

    private class FakeDecoder(
        private val block: Boolean = true,
        private val capacity: Int = 1024,
        private val missingInput: Boolean = false,
        private val inputUnavailable: Boolean = false,
        private val inputFailure: Exception? = null,
        private val outputFailure: Exception? = null,
        private val releaseFailure: Exception? = null,
        private val maxCodecBuffered: Int = Int.MAX_VALUE,
        private val observeRendering: Boolean = false,
        private val deliverRenderedCallbacks: Boolean = true,
        private val pictures: (Long, Int) -> List<VideoOutput> = { pts, index -> listOf(VideoOutput(index, pts, 1, 0)) }
    ) : VideoDecoder {
        override val description = "Test decoder"
        override val supportsRenderedStatistics get() = observeRendering
        private var listener: (Long, Long) -> Unit = { _, _ -> }
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { this.listener = listener }
        val outputReady = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val inputs = ConcurrentLinkedQueue<Long>()
        val rendered = ConcurrentLinkedQueue<Int>()
        val renderTimes = ConcurrentLinkedQueue<Long>()
        val presented = ConcurrentLinkedQueue<Int>()
        private val surfaceQueue = ConcurrentLinkedQueue<Pair<Int, Long>>()
        val skipped = ConcurrentLinkedQueue<Int>()
        val maximumOutstanding = AtomicInteger()
        val maximumCodecBuffered = AtomicInteger()
        val maximumSurfaceBuffered = AtomicInteger()
        private val ptsByIndex = java.util.concurrent.ConcurrentHashMap<Int, Long>()
        private val outstanding = AtomicInteger()
        private val outputs = ConcurrentLinkedQueue<VideoOutput>()
        @Volatile var closed = false
        override fun dequeueInput(): Int {
            inputFailure?.let { throw it }
            return if (inputUnavailable || outputs.size + outstanding.get() >= maxCodecBuffered) -1 else 0
        }
        override fun input(index: Int): ByteBuffer? = if (missingInput) null else ByteBuffer.allocate(capacity)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            inputs.add(ptsUs)
            ptsByIndex[inputs.size] = ptsUs
            outputs.addAll(pictures(ptsUs, inputs.size))
            maximumCodecBuffered.updateAndGet { maxOf(it, outputs.size + outstanding.get()) }
        }
        override fun dequeueOutput(): VideoOutput? {
            outputFailure?.let { throw it }
            val result = outputs.poll() ?: return null
            outputReady.countDown()
            if (block) check(resume.await(2, TimeUnit.SECONDS))
            val count = outstanding.incrementAndGet()
            maximumOutstanding.updateAndGet { maxOf(it, count) }
            return result
        }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            releaseFailure?.let { throw it }
            if (renderAtNs != null) {
                surfaceQueue.add(index to renderAtNs)
                maximumSurfaceBuffered.updateAndGet { maxOf(it, surfaceQueue.size) }
                renderTimes.add(renderAtNs)
                rendered.add(index)
            } else skipped.add(index)
            outstanding.decrementAndGet()
        }
        fun presentDue(nowNs: Long) {
            while (surfaceQueue.peek()?.second?.let { it <= nowNs } == true) {
                val (index, atNs) = checkNotNull(surfaceQueue.poll())
                presented.add(index)
                if (observeRendering && deliverRenderedCallbacks) listener(checkNotNull(ptsByIndex[index]), atNs)
            }
        }
        fun dropDue(nowNs: Long) {
            while (surfaceQueue.peek()?.second?.let { it <= nowNs } == true) surfaceQueue.poll()
        }
        override fun close() { closed = true }
    }
}
