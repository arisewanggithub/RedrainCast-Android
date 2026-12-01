package dev.screencopy.sender

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProjectionCaptureWatchdogTest {
    private class Fixture {
        val now = AtomicLong(TimeUnit.SECONDS.toNanos(1))
        val failure = AtomicReference<Exception?>()
        val leaseReturns = AtomicInteger()
        val retired = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val enteredNative = CountDownLatch(1)
        val releaseNative = CountDownLatch(1)
        val blockNative = AtomicBoolean()
        val stop = AtomicBoolean()
        val tasks = LinkedBlockingQueue<() -> Unit>()
        val codec = Mockito.mock(MediaCodec::class.java)
        lateinit var output: EncodedOutput
        val capture: ProjectionCapture

        init {
            Mockito.doAnswer {
                if (blockNative.get()) {
                    enteredNative.countDown()
                    releaseNative.await()
                }
                MediaCodec.INFO_TRY_AGAIN_LATER
            }.`when`(codec).dequeueOutputBuffer(any(MediaCodec.BufferInfo::class.java), anyLong())
            lateinit var current: ProjectionCapture
            current = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java),
                { failure.set(it) },
                videoStartForTests = { _, _, sink ->
                    output = EncodedOutput(1, "h264", 1, sink, progress = current::progress)
                    current.markStarted(1)
                    output.configure(BackendTest().sps(640, 480))
                    ready.countDown()
                    while (!stop.get()) tasks.take().invoke()
                },
                captureLeaseForTests = { AutoCloseable { leaseReturns.incrementAndGet(); retired.countDown() } },
                nativeProgressTimeoutMillis = 10_000,
                closeTimeoutMillis = 100,
                clockNanosForTests = now::get,
                scheduleDeadlinesForTests = false)
            capture = current
            capture.start(Settings().apply { audio = false }, 1, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(ready.await(2, TimeUnit.SECONDS))
        }

        fun run(action: () -> Unit) {
            val done = CountDownLatch(1)
            val error = AtomicReference<Throwable?>()
            tasks.put {
                try { action() } catch (e: Throwable) { error.set(e) } finally { done.countDown() }
            }
            assertTrue(done.await(2, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError(it) }
        }

        fun advance(seconds: Long) { now.addAndGet(TimeUnit.SECONDS.toNanos(seconds)) }
        fun deadline() = capture.checkNativeDeadlineForTests(1)
        fun frame(pts: Long) = run { output.packet(WireTest.unhex("000000016588"), pts, true) }
        fun drain() = run { output.drain(codec, 10_000) }

        fun close() {
            stop.set(true)
            releaseNative.countDown()
            tasks.offer {}
            capture.cancel()
            capture.close()
        }
    }

    @Test fun initializedStaticVideoMakesWorkerProgressAcrossSixtySecondRepeat() {
        val settings = Settings().apply { videoOptions = "repeat-previous-frame-after:long=60000000" }
        val format = ProjectionCapture.videoEncoderFormat(settings, VideoSize(640, 480))
        assertEquals(60_000_000L, format.getLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER))
        val fixture = Fixture()
        try {
            fixture.frame(0)
            for (second in 1..70) {
                fixture.advance(1)
                fixture.drain()
                if (second == 60) fixture.frame(60_000_000)
                fixture.deadline()
                assertNull(fixture.failure.get())
            }
            assertFalse(NativeCaptureSlots.quarantined(1))
        } finally { fixture.close() }
    }

    @Test fun noFirstFrameStillTimesOutDespiteResponsiveIdleDrains() {
        val fixture = Fixture()
        try {
            fixture.advance(9)
            fixture.drain()
            fixture.deadline()
            assertNull(fixture.failure.get())
            fixture.advance(1)
            fixture.drain()
            fixture.deadline()
            assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(fixture.failure.get())))
        } finally { fixture.close() }
    }

    @Test fun blockedDrainTimesOutAndKeepsNativeOwnerUntilWorkerReturns() {
        val fixture = Fixture()
        try {
            fixture.frame(0)
            fixture.blockNative.set(true)
            fixture.tasks.put { fixture.output.drain(fixture.codec, 10_000) }
            assertTrue(fixture.enteredNative.await(2, TimeUnit.SECONDS))
            fixture.advance(10)
            fixture.deadline()
            assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(fixture.failure.get())))
            assertTrue(NativeCaptureSlots.occupied(1))
            assertTrue(NativeCaptureSlots.quarantined(1))
            assertEquals(0, fixture.leaseReturns.get())
            val replacement = Any()
            assertFalse(NativeCaptureSlots.claim(1, replacement))
            fixture.stop.set(true)
            fixture.releaseNative.countDown()
            assertTrue(fixture.retired.await(2, TimeUnit.SECONDS))
            fixture.capture.close()
            assertFalse(NativeCaptureSlots.occupied(1))
            assertEquals(1, fixture.leaseReturns.get())
        } finally { fixture.close() }
    }

    @Test fun restartedEncoderRequiresAFirstFrameAgain() {
        val fixture = Fixture()
        try {
            fixture.frame(0)
            fixture.run { fixture.output.restart() }
            fixture.advance(9)
            fixture.drain()
            fixture.deadline()
            assertNull(fixture.failure.get())
            fixture.advance(1)
            fixture.drain()
            fixture.deadline()
            assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(fixture.failure.get())))
        } finally { fixture.close() }
    }

    @Test fun emptyAudioDrainDoesNotCountAsProgress() {
        val codec = Mockito.mock(MediaCodec::class.java)
        Mockito.doReturn(MediaCodec.INFO_TRY_AGAIN_LATER).`when`(codec)
            .dequeueOutputBuffer(any(MediaCodec.BufferInfo::class.java), anyLong())
        val progress = AtomicInteger()
        val output = EncodedOutput(2, "raw", 1, Mockito.mock(ScrcpyAdapter.Sink::class.java),
            progress = { progress.incrementAndGet() })
        output.configure(byteArrayOf())
        output.packet(ByteArray(4), 0, false)
        val before = progress.get()
        output.drain(codec, 0)
        assertEquals(before, progress.get())
    }
}
