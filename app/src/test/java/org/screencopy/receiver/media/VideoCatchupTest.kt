package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class VideoCatchupTest {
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

    private class Fixture(offsets: List<Long>, indices: List<Int> = offsets.indices.toList()) : AutoCloseable {
        val now = AtomicLong(1_000_000_000)
        val clock = PlaybackClock(now::get)
        val timeline = VideoSchedulingTimeline(now::get)
        val decoder = Decoder(offsets, indices)
        val errors = mutableListOf<String>()
        val rotations = mutableListOf<Int>()
        var onFailure: () -> Unit = {}
        val player = VideoPlayer(VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 50),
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
        val renderTimes = mutableListOf<Long>()
        val skipped = mutableListOf<Int>()
        private val outputs = ArrayDeque<VideoOutput>()
        private val labelsByBuffer = mutableMapOf<Int, Int>()
        private var nextBufferIndex = 0
        private var outstanding = 0
        var maximumOutstanding = 0
        var closed = false
        override fun dequeueInput() = 0
        override fun input(index: Int): ByteBuffer = ByteBuffer.allocate(1)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            inputs.add(ptsUs)
            offsets.forEachIndexed { picture, offset ->
                val bufferIndex = nextBufferIndex++
                outputs.addLast(VideoOutput(bufferIndex, ptsUs + offset, 1, 0))
                labelsByBuffer[bufferIndex] = indices[picture]
            }
        }
        override fun dequeueOutput(): VideoOutput? = outputs.removeFirstOrNull()?.also {
            outstanding++
            maximumOutstanding = maxOf(maximumOutstanding, outstanding)
        }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            val label = checkNotNull(labelsByBuffer.remove(index))
            if (renderAtNs == null) skipped.add(label) else {
                rendered.add(label)
                renderTimes.add(renderAtNs)
            }
            outstanding--
        }
        override fun close() { closed = true }
    }
}
