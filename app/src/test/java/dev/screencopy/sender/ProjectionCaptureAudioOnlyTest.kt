package dev.screencopy.sender

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ProjectionCaptureAudioOnlyTest {
    @Test fun audioOnlyStartupCreatesNoVideoEncoderRendererDisplayListenerOrWorker() {
        val context = Mockito.mock(Context::class.java)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val sink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val audioStarted = CountDownLatch(1)
        val capture = ProjectionCapture(context, owner, { throw AssertionError(it) },
            audioStartForTests = { settings, session, actualSink ->
                assertFalse(settings.video)
                assertEquals(51L, session)
                assertSame(sink, actualSink)
                audioStarted.countDown()
            })
        try {
            capture.start(Settings().apply { video = false; audio = true }, 51, sink)
            assertTrue(audioStarted.await(2, TimeUnit.SECONDS))
            fun value(name: String): Any? = ProjectionCapture::class.java.getDeclaredField(name)
                .apply { isAccessible = true }.get(capture)
            assertNull(value("video"))
            assertNull(value("renderer"))
            assertNull(value("input"))
            assertNull(value("displayListener"))
            assertEquals(listOf("projection-audio"), (value("workers") as List<*>).map { (it as Thread).name })
        } finally {
            capture.close()
        }
    }

    @Test fun blockedAudioStartupDoesNotDelayVideoOrCancellationAndKeepsOneResourceOwner() {
        val audioEntered = CountDownLatch(1)
        val releaseAudio = CountDownLatch(1)
        val videoEntered = CountDownLatch(1)
        val audioExited = CountDownLatch(1)
        val capture = ProjectionCapture(Mockito.mock(Context::class.java),
        Mockito.mock(ProjectionOwner::class.java), { throw AssertionError(it) },
        audioStartForTests = { _, _, _ ->
            audioEntered.countDown()
                try {
                // Model a native operation which ignores interruption until it returns.
                while (releaseAudio.count != 0L) {
                    try { releaseAudio.await() } catch (_: InterruptedException) { }
                }
            } finally { audioExited.countDown() }
        },
        videoStartForTests = { _, _, _ -> videoEntered.countDown() },
        closeTimeoutMillis = 100)
        try {
        capture.start(Settings().apply { video = true; audio = true }, 52,
            Mockito.mock(ScrcpyAdapter.Sink::class.java))
        assertTrue(audioEntered.await(2, TimeUnit.SECONDS))
        assertTrue(videoEntered.await(2, TimeUnit.SECONDS))
        capture.cancel()
        try {
            capture.start(Settings(), 52, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            fail("Cancelled capture accepted another start")
        } catch (_: SessionCancelledException) { }
        val started = System.nanoTime()
        try {
                capture.close()
            fail("Blocked owner was reported as cleaned up")
        } catch (_: IOException) { }
        assertTrue(System.nanoTime() - started < 1_000_000_000L)
        assertEquals(1L, audioExited.count)
        } finally {
        releaseAudio.countDown()
        assertTrue(audioExited.await(2, TimeUnit.SECONDS))
        capture.close()
        }
    }
}
