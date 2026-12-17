package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AudioRefillPipelineTest {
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

    @Test fun adaptiveTargetCanRiseDuringStartupAndPacesEncodedBacklogAtThatTarget() {
        Fixture().use { fixture ->
            val startup = AudioPlayer::class.java.getDeclaredField("startupCatchup").apply { isAccessible = true }
            fixture.packet(960)
            fixture.step()
            fixture.output.mix(960)
            for ((delay, pts) in listOf(50_000_000L to 1_020_000L, 50_000_000L to 1_020_020L,
                500_000_000L to 1_020_041L)) {
                fixture.advance(delay)
                fixture.packet(1, pts)
                fixture.step()
                fixture.output.mix(fixture.output.buffered.toInt())
            }
            fixture.advance(500_000_000)
            fixture.step()
            assertTrue(startup.getBoolean(fixture.player))
            assertEquals(3600, fixture.regulation().targetFrames)
            fixture.output.mix(fixture.output.buffered.toInt())
            fixture.output.zeroAfter = fixture.output.calls

            repeat(4) { index ->
                fixture.advance(1_000)
                fixture.packet(960, 1_040_000 + index * 20_000L)
            }
            repeat(3) { fixture.step() }
            assertEquals(2880, fixture.regulation().bufferedFrames)
            assertEquals(1, fixture.player.queuedPackets())
            fixture.step()
            assertEquals(3840, fixture.regulation().bufferedFrames)
            assertEquals(0, fixture.player.queuedPackets())
            assertEquals(0L, fixture.regulation().droppedFrames)
            fixture.output.zeroAfter = Int.MAX_VALUE
            fixture.step()
            assertEquals(3840L, fixture.player.sourceSubmittedFrames - 963)
            fixture.output.mix(1437)
            fixture.step()
            assertTrue("50 ms of source must not end a 75 ms catch-up target",
                startup.getBoolean(fixture.player))
            fixture.output.mix(1200)
            fixture.step()
            assertFalse(startup.getBoolean(fixture.player))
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

    @Test fun adaptiveArrivalBurstsAndNativeStarvationRaiseTargetButResumeBelowIt() {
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
            assertEquals(7200, adapted.targetFrames)
            assertEquals(10800, adapted.limitFrames)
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
            assertEquals(7200, fixture.regulation().targetFrames)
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
        diagnostic: ((String) -> Unit)? = null) : AutoCloseable {
        private val time = AtomicLong(1_000_000_000)
        val output = QuantumOutput(maximumWrite, zeroAfter)
        private val clock = PlaybackClock(time::get) { time.addAndGet(it * 1_000_000) }
            .apply { audioExpected = true }
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), clock,
            { code, detail -> fail("$code: $detail") }, { output }, onServiceDiagnostic = diagnostic)
        private val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        private val regulator = AudioPlayer::class.java.getDeclaredField("regulator").apply { isAccessible = true }
        fun packet(frames: Int, pts: Long = 1_000_000, firstSample: Int = 0) {
            val bytes = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames * 2) { bytes.putShort((firstSample + it).toShort()) }
            player.offer(AccessUnit(pts, bytes.array()))
        }
        fun step() { step.invoke(player) }
        fun regulation() = (regulator.get(player) as AudioRegulator).diagnostic()
        fun advance(ns: Long) { time.addAndGet(ns) }
        override fun close() = player.close()
    }

    private class QuantumOutput(private val maximumWrite: Int, var zeroAfter: Int) : AudioOutput {
        override var underrunCount = 0
        override var playbackActive = false
        var submitted = 0L
        private var consumed = 0L
        val buffered get() = submitted - consumed
        var maximumBuffered = 0L
        var calls = 0
        val samples = mutableListOf<Short>()
        val speedChanges = mutableListOf<Float>()
        override fun play() { playbackActive = true }
        override fun pause() { playbackActive = false }
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            if (calls++ >= zeroAfter) return 0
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
            0, AudioClockSource.TIMESTAMP)
        override fun setSpeed(speed: Float) { speedChanges.add(speed) }
        override fun close() {}
    }
}
