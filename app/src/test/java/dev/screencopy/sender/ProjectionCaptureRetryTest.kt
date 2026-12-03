package dev.screencopy.sender

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.ThreadPoolExecutor

class ProjectionCaptureRetryTest {
    @Test fun deferredResizeCleanupResumesCaptureOnceAfterRetiredEncoderTaskReturns() {
        deferredResizeRecovery("late")
    }

    @Test fun cleanupBeforeRetiredEncoderTaskExitQueuesRatherThanLosingOrInliningRetry() {
        deferredResizeRecovery("early")
    }

    @Test fun cancelledRetiredOwnerAndUnsafeDeferredCleanupNeverRestartCapture() {
        for (mode in listOf("cancel", "owner", "unsafe", "early-cancel", "early-owner")) deferredResizeRecovery(mode)
    }

    private fun deferredResizeRecovery(mode: String) {
        val context = Mockito.mock(Context::class.java)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val ownerRetired = AtomicBoolean()
        Mockito.`when`(owner.retired).thenAnswer { ownerRetired.get() }
        val native = NativeVideoWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleanupQueued = CountDownLatch(1)
        val cleanupComplete = CountDownLatch(1)
        val allowEncoderExit = CountDownLatch(1)
        val retryStarted = CountDownLatch(1)
        val retryRelease = CountDownLatch(1)
        val oldTaskReturned = CountDownLatch(1)
        val failures = AtomicInteger()
        val starts = AtomicInteger()
        val started = AtomicInteger()
        val cleanupCalls = AtomicInteger()
        val leaseReturns = AtomicInteger()
        val posts = AtomicInteger()
        val now = AtomicLong()
        val oldAttempt = AtomicReference<Any>()
        val captureThread = AtomicReference<Thread>()
        val cleanupThread = AtomicReference<Thread>()
        val unexpected = AtomicReference<Throwable?>()
        val timeout = AtomicReference<Exception>()
        val cleanupAction = AtomicReference<() -> Unit>()
        Mockito.`when`(owner.postVideo(Mockito.any<() -> Unit>() ?: {})).thenAnswer { invocation ->
            val action = invocation.getArgument<() -> Unit>(0)
            if (posts.incrementAndGet() == 1) native.post(action)
            else {
                cleanupAction.set(action)
                val accepted = native.post {
                    Mockito.mockStatic(android.util.Log::class.java).use {
                        try { action() } finally { cleanupComplete.countDown() }
                    }
                }
                cleanupQueued.countDown()
                if (mode.startsWith("early")) awaitNative(allowEncoderExit)
                accepted
            }
        }
        val initial = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        val turned = initial.copy(width = 1920, height = 1080, rotation = 1)
        fun field(name: String) = ProjectionCapture::class.java.getDeclaredField(name).apply { isAccessible = true }
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(context, owner, { unexpected.set(it) },
            videoStartForTests = { _, _, _ ->
                if (starts.get() == 1) {
                    captureThread.set(Thread.currentThread())
                    val attempt = checkNotNull((field("currentAttempt").get(capture) as ThreadLocal<*>).get())
                    oldAttempt.set(attempt)
                    var gl: (() -> Unit)? = null
                    val resize = ProjectionResize(initial, { true }, { gl = it; true }, {}, {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }, { unexpected.set(AssertionError("Timed-out source must not commit")) }, timeout::set,
                        now::get, 100, owner::postVideo)
                    @Suppress("UNCHECKED_CAST")
                    val slot = attempt.javaClass.getDeclaredField("resize").apply { isAccessible = true }
                        .get(attempt) as AtomicReference<ProjectionResize?>
                    slot.set(resize)
                    capture.markStarted(1)
                    resize.offer(turned)
                    gl!!()
                    resize.drain()
                    check(entered.await(2, TimeUnit.SECONDS))
                    repeat(100) { resize.drain() }
                    now.set(100)
                    resize.drain()
                    throw checkNotNull(timeout.get())
                } else {
                    assertEquals(2, starts.get())
                    assertSame(captureThread.get(), Thread.currentThread())
                    assertNotSame(cleanupThread.get(), Thread.currentThread())
                    assertEquals(1, leaseReturns.get())
                    capture.markStarted(1)
                    retryStarted.countDown()
                    retryRelease.await()
                }
            },
            trackStarting = { track, epoch ->
                assertEquals(1, track)
                assertEquals(starts.incrementAndGet().toLong(), epoch)
            },
            trackStarted = { _, epoch -> assertEquals(started.incrementAndGet().toLong(), epoch) },
            trackFailed = { _, _, error ->
                failures.incrementAndGet()
                assertEquals("TIMEOUT", SessionOutcome.errorCode(error))
            },
            captureLeaseForTests = { AutoCloseable { leaseReturns.incrementAndGet() } },
            cleanupForTests = {
                if (cleanupCalls.incrementAndGet() == 1) {
                    cleanupThread.set(Thread.currentThread())
                    if (mode == "unsafe") CaptureRetirement().apply {
                        required { throw IOException("native cleanup failed") }
                    } else CaptureRetirement()
                } else CaptureRetirement()
            },
            retryMinMillis = 1, retryMaxMillis = 2,
            clockNanosForTests = now::get, scheduleDeadlinesForTests = false)
        try {
            capture.start(Settings().apply { audio = false }, 909, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(cleanupQueued.await(3, TimeUnit.SECONDS))
            assertTrue(NativeCaptureSlots.quarantined(1))
            assertEquals(0, leaseReturns.get())
            val state = (field("tracks").get(capture) as Array<*>)[1]!!
            @Suppress("UNCHECKED_CAST")
            val executor = (state.javaClass.getDeclaredField("executor").apply { isAccessible = true }
                .get(state) as AtomicReference<ThreadPoolExecutor?>).get()!!
            if (!mode.startsWith("early")) {
                executor.execute { oldTaskReturned.countDown() }
                assertTrue(oldTaskReturned.await(2, TimeUnit.SECONDS))
            }
            if (mode == "cancel") {
                capture.cancel()
                capture.close()
            }
            if (mode == "owner") ownerRetired.set(true)
            release.countDown()
            assertTrue(cleanupComplete.await(2, TimeUnit.SECONDS))
            if (mode.startsWith("early")) {
                cleanupAction.get().invoke()
                assertEquals(1L, retryStarted.count)
                assertEquals(1, starts.get())
                if (mode == "early-cancel") capture.cancel()
                if (mode == "early-owner") ownerRetired.set(true)
                allowEncoderExit.countDown()
            }
            if (mode == "late" || mode == "early") {
                assertTrue(retryStarted.await(2, TimeUnit.SECONDS))
                assertEquals(2, starts.get())
                assertEquals(2, started.get())
                cleanupAction.get().invoke()
                assertEquals(1, failures.get())
                assertEquals(1, cleanupCalls.get())
                assertEquals(1, (field("workers").get(capture) as List<*>).size)
            } else {
                assertEquals(1, starts.get())
                if (mode == "unsafe") {
                    assertEquals(0, leaseReturns.get())
                    assertTrue(NativeCaptureSlots.quarantined(1))
                    assertThrows(IOException::class.java) { capture.close() }
                } else {
                    capture.close()
                    assertEquals(1, leaseReturns.get())
                    assertFalse(NativeCaptureSlots.occupied(1))
                }
            }
            assertNull(unexpected.get())
        } finally {
            capture.cancel()
            allowEncoderExit.countDown()
            release.countDown()
            retryRelease.countDown()
            try { capture.close() } catch (error: IOException) {
                if (mode != "unsafe") throw error
            } finally {
                oldAttempt.get()?.let { NativeCaptureSlots.release(1, it) }
                native.close()
            }
        }
    }

    @Test fun staleOwnerCannotQuarantineOrReleaseReplacement() {
        val old = Any()
        val replacement = Any()
        try {
            assertTrue(NativeCaptureSlots.claim(1, old))
            NativeCaptureSlots.release(1, old)
            assertTrue(NativeCaptureSlots.claim(1, replacement))
            NativeCaptureSlots.quarantine(1, old)
            NativeCaptureSlots.release(1, old)
            assertTrue(NativeCaptureSlots.occupied(1))
            assertFalse(NativeCaptureSlots.quarantined(1))
        } finally {
            NativeCaptureSlots.release(1, old)
            NativeCaptureSlots.release(1, replacement)
        }
    }

    private fun awaitNative(gate: CountDownLatch) {
        while (gate.count != 0L) {
            try { gate.await() } catch (_: InterruptedException) { }
        }
    }

    @Test fun delayedVideoTeardownKeepsSlotAndLeaseUntilCompletion() {
        val entered = CountDownLatch(1)
        val cleanupEntered = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val nextStarted = CountDownLatch(1)
        val nextRelease = CountDownLatch(1)
        val leases = AtomicInteger()
        val dependentRelease = AtomicInteger()
        lateinit var old: ProjectionCapture
        old = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java), {},
            videoStartForTests = { _, _, _ -> old.markStarted(1); entered.countDown() },
            trackFailed = { _, _, _ -> }, captureLeaseForTests = { AutoCloseable { leases.incrementAndGet() } },
            closeTimeoutMillis = 50,
            cleanupForTests = {
                lateinit var gl: Thread
                awaitGpuCleanup(
                    post = { action ->
                        gl = Thread { cleanupEntered.countDown(); awaitNative(allowCleanup); action() }
                        gl.start()
                        true
                    },
                    cleanup = {}, quit = {}, join = { gl.join() })
                dependentRelease.incrementAndGet()
                CaptureRetirement()
            })
        lateinit var next: ProjectionCapture
        next = ProjectionCapture(Mockito.mock(Context::class.java), Mockito.mock(ProjectionOwner::class.java), {},
            videoStartForTests = { _, _, _ ->
                assertEquals(1, dependentRelease.get())
                assertEquals(1, leases.get())
                next.markStarted(1)
                nextStarted.countDown()
                awaitNative(nextRelease)
            },
            trackFailed = { _, epoch, _ -> if (epoch == 0L) busy.countDown() },
            captureLeaseForTests = { AutoCloseable {} }, retryMinMillis = 1, retryMaxMillis = 10)
        try {
            old.start(Settings().apply { audio = false }, 81, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(cleanupEntered.await(2, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { old.close() }
            next.start(Settings().apply { audio = false }, 82, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(busy.await(2, TimeUnit.SECONDS))
            assertEquals(0, leases.get())
            assertEquals(0, dependentRelease.get())
            assertTrue(NativeCaptureSlots.quarantined(1))
            allowCleanup.countDown()
            assertTrue(nextStarted.await(2, TimeUnit.SECONDS))
            old.close()
            old.close()
            assertTrue(NativeCaptureSlots.occupied(1))
            assertEquals(1, leases.get())
        } finally {
            allowCleanup.countDown()
            nextRelease.countDown()
            old.close()
            next.close()
        }
        assertFalse(NativeCaptureSlots.occupied(1))
    }

    @Test fun audioRetriesOnlyAfterLeaseAndResourcesReturnWhileVideoProceeds() {
        val attempts = AtomicInteger()
        val returned = AtomicIntegerArray(3)
        val retryEntered = CountDownLatch(1)
        val videoEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java),
            Mockito.mock(ProjectionOwner::class.java), { throw AssertionError(it) },
            audioStartForTests = { _, _, _ ->
                if (attempts.incrementAndGet() == 1) throw IOException("AUDIO_FAILED: first attempt")
                assertEquals(1, returned.get(2))
                capture.markStarted(2)
                retryEntered.countDown()
                awaitNative(release)
            },
            videoStartForTests = { _, _, _ ->
                capture.markStarted(1)
                videoEntered.countDown()
                awaitNative(release)
            },
            trackFailed = { _, _, _ -> },
            captureLeaseForTests = { track -> AutoCloseable { returned.incrementAndGet(track) } },
            retryMinMillis = 1, retryMaxMillis = 10)
        try {
            capture.start(Settings(), 71, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(videoEntered.await(2, TimeUnit.SECONDS))
            assertTrue(retryEntered.await(2, TimeUnit.SECONDS))
            assertEquals(2, attempts.get())
        } finally {
            capture.cancel()
            release.countDown()
            capture.close()
        }
        assertEquals(2, returned.get(2))
        assertEquals(1, returned.get(1))
        assertFalse(NativeCaptureSlots.occupied(1))
        assertFalse(NativeCaptureSlots.occupied(2))
    }

    @Test fun expiredBlockedAudioRetainsSlotAndLeaseButAnotherProjectionCanStartVideo() {
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val timedOut = CountDownLatch(1)
        val oldLeaseReturned = AtomicInteger()
        val newVideo = CountDownLatch(1)
        val busyAudio = CountDownLatch(1)
        val newAudio = CountDownLatch(1)
        val newRelease = CountDownLatch(1)
        val newAudioAttempts = AtomicInteger()
        val old = ProjectionCapture(Mockito.mock(Context::class.java),
            Mockito.mock(ProjectionOwner::class.java), { throw AssertionError(it) },
            audioStartForTests = { _, _, _ -> oldEntered.countDown(); awaitNative(oldRelease) },
            trackFailed = { track, epoch, error ->
                assertEquals(2, track)
                assertEquals(1L, epoch)
                assertEquals("TIMEOUT", SessionOutcome.errorCode(error))
                timedOut.countDown()
            },
            captureLeaseForTests = { AutoCloseable { oldLeaseReturned.incrementAndGet() } },
            nativeStartupTimeoutMillis = 100,
            closeTimeoutMillis = 100)
        lateinit var next: ProjectionCapture
        next = ProjectionCapture(Mockito.mock(Context::class.java),
            Mockito.mock(ProjectionOwner::class.java), { throw AssertionError(it) },
            audioStartForTests = { _, _, _ ->
                assertEquals(1, oldLeaseReturned.get())
                newAudioAttempts.incrementAndGet()
                next.markStarted(2)
                newAudio.countDown()
                awaitNative(newRelease)
            },
            videoStartForTests = { _, _, _ ->
                next.markStarted(1)
                newVideo.countDown()
                awaitNative(newRelease)
            },
            trackFailed = { track, epoch, _ ->
                if (track == 2 && epoch == 0L) busyAudio.countDown()
            },
            captureLeaseForTests = { AutoCloseable {} },
            retryMinMillis = 1, retryMaxMillis = 10)
        try {
            old.start(Settings().apply { video = false }, 72, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(oldEntered.await(2, TimeUnit.SECONDS))
            assertTrue(timedOut.await(2, TimeUnit.SECONDS))
            next.start(Settings(), 73, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(newVideo.await(2, TimeUnit.SECONDS))
            assertTrue(busyAudio.await(2, TimeUnit.SECONDS))
            assertEquals(0, newAudioAttempts.get())
            assertEquals(0, oldLeaseReturned.get())
            assertTrue(NativeCaptureSlots.quarantined(2))
            val start = System.nanoTime()
            assertThrows(IOException::class.java) { old.close() }
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1))
            assertEquals(0, oldLeaseReturned.get())
            oldRelease.countDown()
            assertTrue(newAudio.await(2, TimeUnit.SECONDS))
            old.close()
            assertEquals(1, newAudioAttempts.get())
        } finally {
            old.cancel()
            next.cancel()
            oldRelease.countDown()
            newRelease.countDown()
            old.close()
            next.close()
        }
        assertFalse(NativeCaptureSlots.occupied(1))
        assertFalse(NativeCaptureSlots.occupied(2))
    }
}
