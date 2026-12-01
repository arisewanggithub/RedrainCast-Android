package dev.screencopy.sender

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioRecord
import android.media.MediaCodec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class ProjectionRetirementTest {
    @Test fun gpuPostRejectionAndCleanupExceptionAreNotSuccess() {
        assertThrows(IOException::class.java) {
            awaitGpuCleanup(post = { false }, cleanup = {}, quit = {}, join = {})
        }
        val error = assertThrows(IOException::class.java) {
            awaitGpuCleanup(post = { it(); true }, cleanup = { throw IllegalStateException("gpu") },
                quit = {}, join = {})
        }
        assertEquals("gpu", error.cause?.message)
    }

    private fun capture(context: Context = Mockito.mock(Context::class.java)) =
        ProjectionCapture(context, Mockito.mock(ProjectionOwner::class.java), {})

    private fun set(capture: ProjectionCapture, name: String, value: Any) {
        ProjectionCapture::class.java.getDeclaredField(name).apply { isAccessible = true }.set(capture, value)
    }

    private fun retire(capture: ProjectionCapture, method: String): CaptureRetirement =
        ProjectionCapture::class.java.getDeclaredMethod(method).apply { isAccessible = true }
            .invoke(capture) as CaptureRetirement

    @Test fun listenerFailureIsReportedButDoesNotFenceReleasedResources() {
        val context = Mockito.mock(Context::class.java)
        val manager = Mockito.mock(DisplayManager::class.java)
        val listener = Mockito.mock(DisplayManager.DisplayListener::class.java)
        Mockito.`when`(context.getSystemService(DisplayManager::class.java)).thenReturn(manager)
        Mockito.doThrow(IllegalStateException("unregister")).`when`(manager).unregisterDisplayListener(listener)
        val capture = capture(context)
        set(capture, "displayListener", listener)
        val result = retire(capture, "closeVideo")
        assertTrue(result.safe)
        assertEquals("unregister", result.failure?.message)
        assertTrue(retire(capture, "closeVideo").safe)
        Mockito.verify(manager, Mockito.times(1)).unregisterDisplayListener(listener)
    }

    @Test fun audioStopFailureDoesNotHideSuccessfulReleasesOrRepeatThem() {
        val record = Mockito.mock(AudioRecord::class.java)
        val codec = Mockito.mock(MediaCodec::class.java)
        Mockito.`when`(record.recordingState).thenReturn(AudioRecord.RECORDSTATE_RECORDING)
        Mockito.doThrow(IllegalStateException("stop")).`when`(record).stop()
        val capture = capture()
        set(capture, "recorder", record)
        set(capture, "audio", codec)
        set(capture, "audioStarted", true)
        val result = retire(capture, "closeAudio")
        assertTrue(result.safe)
        assertEquals("stop", result.failure?.message)
        retire(capture, "closeAudio")
        Mockito.verify(record, Mockito.times(1)).release()
        Mockito.verify(codec, Mockito.times(1)).release()
    }

    @Test fun nativeReleaseFailureRemainsUnsafe() {
        val record = Mockito.mock(AudioRecord::class.java)
        Mockito.doThrow(IllegalStateException("release")).`when`(record).release()
        val capture = capture()
        set(capture, "recorder", record)
        val result = retire(capture, "closeAudio")
        assertFalse(result.safe)
        assertEquals("release", result.failure?.message)
    }

    @Test fun detachFailureDoesNotReleaseDependentEncoder() {
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val codec = Mockito.mock(MediaCodec::class.java)
        Mockito.doThrow(IllegalStateException("detach")).`when`(owner).detach()
        val capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, {})
        set(capture, "video", codec)
        val result = retire(capture, "closeVideo")
        assertFalse(result.safe)
        Mockito.verify(codec, Mockito.never()).release()
    }

    @Test fun warningReturnsActualOwnerButIsStillReported() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = AtomicInteger()
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java), {},
            videoStartForTests = { _, _, _ ->
                capture.markStarted(1)
                entered.countDown()
                try { release.await() } catch (_: InterruptedException) {}
            }, trackFailed = { _, _, _ -> },
            captureLeaseForTests = { AutoCloseable { returned.incrementAndGet() } },
            cleanupForTests = {
                CaptureRetirement().apply { warning { throw IOException("listener") } }
            })
        try {
            capture.start(Settings().apply { audio = false }, 91, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            release.countDown()
            val error = assertThrows(IOException::class.java) { capture.close() }
            assertEquals("listener", error.cause?.message)
            assertEquals(1, returned.get())
            assertFalse(NativeCaptureSlots.occupied(1))
        } finally { release.countDown() }
    }

    @Test fun failedNativeReleaseKeepsLeaseAndSlotFenced() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = AtomicInteger()
        val fakeOwner = AtomicReference<Any>()
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java), {},
            videoStartForTests = { _, _, _ ->
                capture.markStarted(1)
                entered.countDown()
                try { release.await() } catch (_: InterruptedException) {}
            }, trackFailed = { _, _, _ -> },
            captureLeaseForTests = { AutoCloseable { returned.incrementAndGet() } },
            cleanupForTests = {
                val field = ProjectionCapture::class.java.getDeclaredField("currentAttempt").apply { isAccessible = true }
                fakeOwner.set((field.get(capture) as ThreadLocal<*>).get())
                CaptureRetirement().apply { required { throw IOException("native release") } }
            })
        try {
            capture.start(Settings().apply { audio = false }, 92, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            release.countDown()
            assertThrows(IOException::class.java) { capture.close() }
            assertEquals(0, returned.get())
            assertTrue(NativeCaptureSlots.quarantined(1))
            assertFalse(NativeCaptureSlots.claim(1, Any()))
        } finally {
            release.countDown()
            // Only the test's synthetic resource exists; remove its exact fake owner.
            fakeOwner.get()?.let { NativeCaptureSlots.release(1, it) }
        }
    }
}
