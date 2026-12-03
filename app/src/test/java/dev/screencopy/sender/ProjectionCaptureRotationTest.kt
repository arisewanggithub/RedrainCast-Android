package dev.screencopy.sender

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.ArrayDeque

class ProjectionCaptureRotationTest {
    private fun anyAction(): () -> Unit = Mockito.any<() -> Unit>() ?: {}

    @Test fun displayEventReconcilesAStaleSnapshotThroughPendingVideoWithoutRepeatedResize() {
        val settings = Settings().apply { audio = false }
        val initial = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        val corrected = initial.copy(width = 1920, height = 1080, rotation = 1)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val renderer = Mockito.mock(ProjectionRenderer::class.java)
        val gl = ArrayDeque<() -> Unit>()
        val native = ArrayDeque<() -> Unit>()
        Mockito.`when`(owner.postVideo(anyAction())).thenAnswer {
            native.addLast(it.getArgument(0)); true
        }
        Mockito.`when`(renderer.postResize(anyAction())).thenAnswer {
            gl.addLast(it.getArgument(0)); true
        }
        val sink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val scheduler = SourceRotationReconcilerTest.Scheduler()
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        var source = initial
        var reads = 0
        var readCompletesAt: Long? = null
        fun field(name: String) = ProjectionCapture::class.java.getDeclaredField(name).apply { isAccessible = true }
        val refresh = ProjectionCapture::class.java.declaredMethods.single { it.name == "refreshSource" }
            .apply { isAccessible = true }
        val consume = ProjectionCapture::class.java.declaredMethods.single { it.name == "updatePendingVideo" }
            .apply { isAccessible = true }
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { failure.set(it) },
            videoStartForTests = { _, session, _ ->
                try {
                    val attempt = checkNotNull((field("currentAttempt").get(capture) as ThreadLocal<*>).get())
                    val checks = attempt.javaClass.getDeclaredField("sourceChecks")
                        .apply { isAccessible = true }.get(attempt) as SourceRotationReconciler
                    val output = EncodedOutput(1, settings.videoCodec, session, sink)
                    ProjectionCapture::class.java.declaredMethods.single { it.name == "bindVideoResize" }
                        .apply { isAccessible = true }.invoke(capture, attempt, initial, renderer)
                    fun consumePending() {
                        consume.invoke(capture, settings, sink, output, attempt)
                        if (native.isNotEmpty()) native.removeFirst().invoke()
                        consume.invoke(capture, settings, sink, output, attempt)
                    }

                    // This is the display-event entry point, with no second event after correction.
                    refresh.invoke(capture, attempt, null, null)
                    scheduler.advanceTo(0)
                    consumePending()
                    assertEquals(initial, field("videoSource").get(capture))
                    assertNull(checks.claim())
                    Mockito.verifyNoInteractions(renderer)
                    Mockito.verify(owner, Mockito.never()).resize(Mockito.anyInt(), Mockito.anyInt())

                    source = corrected
                    scheduler.advanceTo(100)
                    consumePending()
                    assertEquals(initial, field("videoSource").get(capture))
                    Mockito.verify(owner, Mockito.never()).resize(Mockito.anyInt(), Mockito.anyInt())
                    gl.removeFirst().invoke()
                    Mockito.verify(renderer).resizeOnGl(corrected)
                    Mockito.verify(owner, Mockito.never()).resize(Mockito.anyInt(), Mockito.anyInt())
                    consumePending()
                    assertEquals(corrected, field("videoSource").get(capture))
                    Mockito.verify(renderer).postResize(anyAction())
                    Mockito.verify(owner).resize(1920, 1080)

                    // Later identical snapshots are read, but cannot enqueue another native resize.
                    for (time in 200L..1100L step 100) {
                        scheduler.advanceTo(time)
                        assertNull(checks.claim())
                        consumePending()
                    }
                    assertEquals(12, reads)
                    assertTrue(scheduler.jobs.isEmpty())
                    scheduler.advanceTo(20_000)
                    consumePending()
                    assertEquals(12, reads)
                    Mockito.mockStatic(android.util.Log::class.java).use { logs ->
                        refresh.invoke(capture, attempt, null, null)
                        scheduler.advanceTo(20_000)
                        consumePending()
                        source = initial
                        readCompletesAt = 30_001
                        scheduler.advanceTo(30_100)
                        assertNull(checks.claim())
                        consumePending()
                        assertEquals(corrected, field("videoSource").get(capture))
                        assertEquals(14, reads)
                        assertTrue(scheduler.jobs.any { !it.cancelled })
                        scheduler.advanceTo(40_000)
                        assertTrue(reads > 14)
                        assertFalse(scheduler.jobs.any { !it.cancelled })
                        logs.verify { android.util.Log.w(Mockito.anyString(), Mockito.anyString()) }
                        logs.verifyNoMoreInteractions()
                    }
                    // A callback invalidates unclaimed metadata immediately, even before its read runs.
                    refresh.invoke(capture, attempt, null, null)
                    scheduler.advanceTo(40_000)
                    source = corrected
                    refresh.invoke(capture, attempt, null, null)
                    consumePending()
                    assertEquals(corrected, field("videoSource").get(capture))
                    scheduler.advanceTo(40_000)
                    consumePending()
                    Mockito.verify(renderer, Mockito.times(1)).resizeOnGl(corrected)
                    Mockito.verify(owner, Mockito.times(1)).resize(Mockito.anyInt(), Mockito.anyInt())
                    Mockito.verifyNoMoreInteractions(renderer)
                    Mockito.verifyNoInteractions(sink)
                    source = initial
                    refresh.invoke(capture, attempt, null, null)
                    scheduler.advanceTo(40_000)
                    consumePending()
                    assertEquals(1, gl.size)
                    capture.cancel()
                    gl.removeFirst().invoke()
                    Mockito.verify(renderer, Mockito.times(2)).postResize(anyAction())
                    Mockito.verify(renderer, Mockito.never()).resizeOnGl(initial)
                    Mockito.verify(owner, Mockito.times(1)).resize(Mockito.anyInt(), Mockito.anyInt())
                    Mockito.verifyNoMoreInteractions(renderer)
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    completed.countDown()
                }
            },
            cleanupForTests = { CaptureRetirement() },
            clockNanosForTests = { scheduler.now * 1_000_000 },
            scheduleDeadlinesForTests = false,
            sourceReadForTests = {
                reads++
                source.also {
                    readCompletesAt?.let { scheduler.now = it }
                    readCompletesAt = null
                }
            },
            sourceSchedulerForTests = scheduler)
        field("videoSource").set(capture, initial)
        field("videoGeometry").set(capture, ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(initial))))
        field("renderer").set(capture, renderer)
        try {
            capture.start(settings, 1, sink)
            assertTrue("Capture integration test did not complete", completed.await(5, TimeUnit.SECONDS))
        } finally {
            capture.close()
        }
        failure.get()?.let { throw AssertionError("Capture integration test failed", it) }
    }

    @Test fun fixedNaturalRotationResizesCaptureWithoutQueryingOrRestartingEncoder() {
        val settings = Settings()
        val initial = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val renderer = Mockito.mock(ProjectionRenderer::class.java)
        val sink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        val gl = ArrayDeque<() -> Unit>()
        val native = ArrayDeque<() -> Unit>()
        Mockito.`when`(owner.postVideo(anyAction())).thenAnswer {
            native.addLast(it.getArgument(0)); true
        }
        Mockito.`when`(renderer.postResize(anyAction())).thenAnswer {
            gl.addLast(it.getArgument(0)); true
        }
        val completed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        lateinit var capture: ProjectionCapture
        capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { failure.set(it) },
            videoStartForTests = { _, _, _ ->
                try {
                    fun field(name: String) = ProjectionCapture::class.java.getDeclaredField(name).apply { isAccessible = true }
                    val attempt = checkNotNull((field("currentAttempt").get(capture) as ThreadLocal<*>).get())
                    ProjectionCapture::class.java.declaredMethods.single { it.name == "bindVideoResize" }
                        .apply { isAccessible = true }.invoke(capture, attempt, initial, renderer)
                    val helper = attempt.javaClass.getDeclaredField("resize").apply { isAccessible = true }
                        .get(attempt) as AtomicReference<*>
                    val update = ProjectionCapture::class.java.getDeclaredMethod("updateVideo",
                        Settings::class.java, CaptureDisplay::class.java, EncodedOutput::class.java).apply { isAccessible = true }
                    val output = EncodedOutput(1, "h265", 1, sink)
                    var previous = initial
                    for (rotation in listOf(1, 2, 3, 0)) {
                        val turned = if (rotation % 2 == 0) initial.copy(rotation = rotation)
                            else initial.copy(width = 1920, height = 1080, rotation = rotation)
                        update.invoke(capture, settings, turned, output)
                        assertEquals(previous, field("videoSource").get(capture))
                        gl.removeFirst().invoke()
                        assertEquals(previous, field("videoSource").get(capture))
                        (helper.get() as ProjectionResize).drain()
                        native.removeFirst().invoke()
                        (helper.get() as ProjectionResize).drain()
                        assertEquals(turned, field("videoSource").get(capture))
                        Mockito.verify(renderer).resizeOnGl(turned)
                        previous = turned
                    }
                    Mockito.verify(renderer, Mockito.times(4)).postResize(anyAction())
                    Mockito.verify(owner, Mockito.times(2)).resize(1920, 1080)
                    Mockito.verify(owner, Mockito.times(2)).resize(1080, 1920)
                    Mockito.verify(owner, Mockito.times(4)).postVideo(anyAction())
                    Mockito.verify(owner, Mockito.atLeastOnce()).retired
                    Mockito.verifyNoMoreInteractions(owner, renderer)
                    Mockito.verifyNoInteractions(sink)
                } catch (error: Throwable) { failure.set(error) }
                finally { completed.countDown() }
            }, cleanupForTests = { CaptureRetirement() }, scheduleDeadlinesForTests = false)
        fun field(name: String) = ProjectionCapture::class.java.getDeclaredField(name).apply { isAccessible = true }
        field("videoSource").set(capture, initial)
        field("videoGeometry").set(capture, ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(initial))))
        field("renderer").set(capture, renderer)
        try {
            capture.start(settings.apply { audio = false }, 1, sink)
            assertTrue("Capture integration test did not complete", completed.await(5, TimeUnit.SECONDS))
        } finally { capture.close() }
        failure.get()?.let { throw AssertionError("Capture integration test failed", it) }
    }

    @Test fun rotationStillRejectsCropOutsideUpdatedNaturalDisplayBeforeResizing() {
        val settings = Settings().apply {
            fullscreen = false
            cropWidth = 1080
            cropHeight = 1920
        }
        val initial = CaptureDisplay(0, "Main", 1080, 1920, 0, 1)
        val owner = Mockito.mock(ProjectionOwner::class.java)
        val renderer = Mockito.mock(ProjectionRenderer::class.java)
        val capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, { throw AssertionError(it) })
        fun set(name: String, value: Any) = ProjectionCapture::class.java.getDeclaredField(name)
            .apply { isAccessible = true }.set(capture, value)
        set("videoSource", initial)
        set("videoGeometry", ScrcpyVideoSizing.calculate(settings, DisplayInventory(listOf(initial))))
        set("renderer", renderer)
        val update = ProjectionCapture::class.java.getDeclaredMethod("updateVideo",
            Settings::class.java, CaptureDisplay::class.java, EncodedOutput::class.java).apply { isAccessible = true }
        try {
            val error = assertThrows(InvocationTargetException::class.java) {
                update.invoke(capture, settings, initial.copy(width = 1280, height = 720, rotation = 1),
                    EncodedOutput(1, "h265", 1, Mockito.mock(ScrcpyAdapter.Sink::class.java)))
            }
            assertTrue(error.cause?.message.orEmpty().contains("Crop rectangle exceeds natural display bounds"))
            Mockito.verifyNoInteractions(owner, renderer)
        } finally { capture.close() }
    }
}
