package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AudioOutputClockPipelineTest {
    @Test(timeout = 8000) fun idleAudioPumpsPublishProgressAndBlockedNativeTimingCannotOwnTheSharedClock() {
        val now = AtomicLong(1_000_000_000)
        val submitted = AtomicLong()
        val presented = AtomicLong()
        val queries = AtomicInteger()
        val block = AtomicBoolean()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val outputClosed = AtomicBoolean()
        val output = object : AudioOutput {
            override val underrunCount = 0
            override fun play() {}
            override fun pause() {}
            override fun setSpeed(speed: Float) {}
            override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                submitted.addAndGet(count / 2L)
                return count
            }
            override fun timing(): AudioOutputTiming {
                check(!outputClosed.get()) { "Native timing queried after close" }
                queries.incrementAndGet()
                if (block.get()) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                }
                val frames = minOf(presented.get(), submitted.get())
                return AudioOutputTiming(48000, 6240, submitted.get(), frames, frames, 0,
                    AudioClockSource.TIMESTAMP)
            }
            override fun close() { outputClosed.set(true) }
        }
        val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }
            .apply { audioExpected = true }
        val player = testAudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), clock,
            { code, detail -> fail("$code: $detail") }, { output })
        val step = AudioPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
        val workers = Executors.newFixedThreadPool(2)
        var closed = false
        try {
            player.offer(AccessUnit(1_000_000, ByteArray(3840)))
            step.invoke(player)
            assertEquals(960L, player.sourceSubmittedFrames)
            presented.set(480)
            now.addAndGet(10_000_000)
            step.invoke(player)
            assertEquals("Queued native audio progresses even with no new encoded packet", 1_010_000L, clock.currentUs())
            assertEquals(10_000L, player.sourcePositionUs())
            val observation = checkNotNull(clock.cachedPlayedAudioObservation())
            now.addAndGet(300_000_000)
            block.set(true)
            val pumping = workers.submit { step.invoke(player) }
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val beforeReads = queries.get()
            workers.submit {
                repeat(100) {
                    assertEquals(1_010_000L, clock.currentUs())
                    assertEquals(10_000L, player.sourcePositionUs())
                    clock.beginAudioRecovery()
                }
            }.get(1, TimeUnit.SECONDS)
            assertEquals("Other workers cannot add native output queries", beforeReads, queries.get())
            assertSame("Reads cannot make stalled native timing look fresh", observation, clock.cachedPlayedAudioObservation())
            release.countDown()
            pumping.get(1, TimeUnit.SECONDS)
            player.close()
            closed = true
            assertTrue(outputClosed.get())
            val afterClose = queries.get()
            clock.currentUs()
            player.sourcePositionUs()
            assertEquals("Closed output must not remain reachable through clock readers", afterClose, queries.get())
        } finally {
            release.countDown()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(1, TimeUnit.SECONDS))
            if (!closed) player.close()
        }
    }

    @Test fun preparedOutputWith129msHardwareTransitDoesNotTreatDacLatencyAsClientOccupancy() = stream(false)

    @Test fun timestampReturningTrueButStaleDoesNotHideAdvancingClientConsumption() = stream(true)

    @Test fun aTrueClientOutputStallStillCancelsSharingExplicitly() = stream(false, stall = true)

    @Test fun stalledOutputDiagnosticDoesNotStopPlayback() = stream(false, stallCallback = true)

    @Test fun sharedClockFailureObservedByVideoWorkerRetainsAudioCodeAndNumericCause() {
        val now = AtomicLong(1_000_000_000)
        var head = 480
        val position = AudioPosition(48000, 6240, now::get, { null }, { head })
        position.written(6240)
        position.current()
        val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }
        clock.awaitAudioStart(1_000_000) { true }
        clock.anchorAudio(1_000_000) { position.current().presentedUs }
        clock.audioWritten(130_000)
        head = 0
        val failed = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<Pair<String, String>>()
        val worker = object : TrackWorker("test-video-clock", 1024, { code, detail ->
            failures.add(code to detail); failed.countDown()
        }, track = 1) {
            override fun step() { clock.currentUs() }
            override fun release() {}
        }
        try {
            worker.start()
            assertTrue(failed.await(2, TimeUnit.SECONDS))
            val error = failures.single()
            assertEquals("AUDIO_FAILED", error.first)
            assertTrue(error.second, error.second.startsWith("Audio stage=OUTPUT_CLOCK exception=AudioClockException:"))
            assertTrue(error.second.contains("clock_reason=HEAD_REGRESSION"))
            assertTrue(error.second.contains("head_delta_frames=-480"))
        } finally { worker.close() }
    }

    private fun stream(stale: Boolean, stall: Boolean = false, stallCallback: Boolean = false) {
        val now = AtomicLong(1_000_000_000)
        val format = AudioFormat("pcm", 48000, 2, byteArrayOf())
        val native = TraceTrack(now, stale, stall)
        val platform = object : AudioOutputPlatform {
            override fun minimumBytes(format: AudioFormat) = 5760 * 4
            override fun create(format: AudioFormat, bytes: Int, failure: (String, String) -> Unit): RateAudioTrack {
                assertEquals(AudioOutputPreparation.plan(format, 5760 * 4).bytes, bytes)
                return native
            }
        }
        val errors = ConcurrentLinkedQueue<String>()
        val clock = PlaybackClock(now::get) { now.addAndGet(it * 1_000_000) }
            .apply { audioExpected = true }
        val output = PlatformAudioOutput(format, { code, detail -> errors.add("$code: $detail") }, platform)
        val readings = ConcurrentLinkedQueue<AudioOutputTiming>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val player = testAudioPlayer(format, clock, { code, detail -> errors.add("$code: $detail") }, { output },
            onOutputTiming = {
                if (stallCallback && first.compareAndSet(true, false)) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                readings.add(it)
            })
        try {
            player.start()
            repeat(60) { index ->
                now.addAndGet(21_333_333)
                // AAC-sized decoded PCM, including the reported first correction at 48,128 frames.
                player.offer(AccessUnit(8_000_000_000 + index * 1024_000_000L / 48000, ByteArray(4096)))
                await {
                    if (stall) now.addAndGet(1_000_000)
                    player.sourceSubmittedFrames >= (index + 1) * 1024L || errors.isNotEmpty()
                }
                if (errors.isNotEmpty() && stall) {
                    assertEquals(1, errors.size)
                    assertTrue(errors.single(), errors.single().contains("stage=OUTPUT_WRITE") &&
                        errors.single().contains("Audio output stalled for 250 ms"))
                    return
                }
                assertTrue(errors.toString(), errors.isEmpty())
            }
            assertFalse("A genuine stall must not become clock recovery or silent audio disable", stall)
            if (stallCallback) {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertEquals(61_440L, player.sourceSubmittedFrames)
                release.countDown()
            }
            await { readings.isNotEmpty() || errors.isNotEmpty() }
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(61_440L, player.sourceSubmittedFrames)
            assertTrue(native.maximumQueued <= 6240)
            val first = readings.first()
            assertTrue(first.submittedFrames >= 47_000)
            assertTrue(first.bufferedUs <= 130_000)
            if (stale) assertEquals(AudioClockSource.HEAD_STALE, first.clockSource)
            else {
                assertEquals(AudioClockSource.TIMESTAMP, first.clockSource)
                assertEquals(6192L, first.consumedFrames - first.presentedFrames)
                assertTrue(first.consumedFrames > first.presentedFrames)
            }
            assertEquals("Only nominal native preparation may set playback parameters", listOf(1f), native.speeds.toList())
            val presented = player.sourcePositionUs()
            assertEquals(8_000_000_000 + presented, clock.currentUs())
        } finally { release.countDown(); player.close() }
        assertTrue(native.closed)
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("Actual audio worker made no progress", condition())
    }

    private class TraceTrack(private val now: AtomicLong, private val stale: Boolean, private val stall: Boolean) : RateAudioTrack {
        override val initialized = true
        override val sampleRate = 48000
        override val channels = 2
        override val pcm16 = true
        override val bufferFrames = 6240
        override val capacityFrames = 6240
        override val pitch = 1f
        override val failOnUnsupported = true
        override var isPlaying = false
        private var actualSpeed = 1f
        override val speed get() = actualSpeed
        override val underrunCount = 0
        val written = AtomicLong()
        val speeds = ConcurrentLinkedQueue<Float>()
        @Volatile var maximumQueued = 0L
        @Volatile var closed = false
        private var startNs = 0L
        private val position = AudioPosition(sampleRate, bufferFrames, now::get, {
            if (stale) FrameTimestamp(0, startNs)
            else FrameTimestamp((consumed() - 6192).coerceAtLeast(0), now.get())
        }, { consumed().toInt() })
        private fun consumed() = minOf(written.get(), if (stall) 24000L else Long.MAX_VALUE,
            ((now.get() - startNs) * sampleRate / 1_000_000_000).coerceAtLeast(0))
        override fun play() { startNs = now.get(); isPlaying = true }
        override fun pause() { isPlaying = false }
        override fun write(samples: ShortArray, offset: Int, count: Int): Int = synchronized(position) {
            val available = (bufferFrames - (written.get() - consumed())).toInt()
            if (available == 0) { now.addAndGet(1_000_000); return 0 }
            val frames = minOf(count / channels, available)
            written.addAndGet(frames.toLong())
            position.written(frames)
            maximumQueued = maxOf(maximumQueued, written.get() - consumed())
            frames * channels
        }
        override fun positionUs() = position.current().presentedUs
        override fun timing() = position.current()
        override fun setSpeed(speed: Float) { require(speed in 0.98f..1.02f); actualSpeed = speed; speeds.add(speed) }
        override fun close() { closed = true }
    }
}
