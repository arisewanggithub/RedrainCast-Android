package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ProjectionResizeTest {
    private val a = CaptureDisplay(0, "Main", 1080, 2340, 0, 1)
    private val b = a.copy(width = 2340, height = 1080, rotation = 1)
    private val c = a.copy(rotation = 2)

    private inner class Fixture {
        val gl = ArrayDeque<() -> Unit>()
        val native = ArrayDeque<() -> Unit>()
        val events = mutableListOf<String>()
        val failures = mutableListOf<Exception>()
        var current = true
        var now = 0L
        var reject = false
        var postError: Exception? = null
        var bufferError: Exception? = null
        var displayError: Exception? = null
        var duringBuffer: (() -> Unit)? = null
        var duringDisplay: (() -> Unit)? = null
        val controller = ProjectionResize(a, { current }, { action ->
            postError?.let { throw it }
            if (reject) false else { gl.addLast(action); true }
        }, { source ->
            events += "buffer-begin:${source.rotation}"
            duringBuffer?.invoke()
            bufferError?.let { throw it }
            events += "buffer-end:${source.rotation}"
        }, { source ->
            events += "display:${source.rotation}"
            duringDisplay?.invoke()
            displayError?.let { throw it }
        }, { source -> events += "applied:${source.rotation}" },
            failures::add, { now }, timeoutNanos = 100,
            postDisplay = { native.addLast(it); true })
        inner class Driver {
            fun offer(source: CaptureDisplay) = controller.offer(source)
            fun close() = controller.close()
            fun drain() {
                controller.drain()
                if (native.isNotEmpty()) native.removeFirst().invoke()
                controller.drain()
            }
        }
        val resize = Driver()
        fun runGl() = gl.removeFirst().invoke()
    }

    @Test fun displayCannotRunUntilBufferReturnsAndWorkerConsumesItsAcknowledgment() {
        val f = Fixture()
        f.duringBuffer = { f.resize.drain(); assertEquals(listOf("buffer-begin:1"), f.events) }
        f.resize.offer(b)
        f.resize.drain()
        assertTrue(f.events.isEmpty())
        f.runGl()
        assertEquals(listOf("buffer-begin:1", "buffer-end:1"), f.events)
        f.resize.drain()
        assertEquals(listOf("buffer-begin:1", "buffer-end:1", "display:1", "applied:1"), f.events)
    }

    @Test fun rapidPendingRotationsCoalesceWithoutGrowingTheGlQueue() {
        val f = Fixture()
        repeat(10_000) { f.resize.offer(if (it % 2 == 0) b else c) }
        assertEquals(1, f.gl.size)
        f.runGl()
        f.resize.drain()
        assertEquals(listOf("buffer-begin:2", "buffer-end:2", "display:2", "applied:2"), f.events)
        assertTrue(f.gl.isEmpty())
    }

    @Test fun admittedAtoBtoACompletesBothPairsRatherThanSkippingReturnToCommittedA() {
        val f = Fixture()
        f.duringBuffer = {
            f.resize.offer(c)
            f.resize.offer(a)
            f.resize.drain()
        }
        f.resize.offer(b)
        f.runGl()
        f.resize.drain()
        assertEquals(listOf("buffer-begin:1", "buffer-end:1", "display:1", "applied:1"), f.events)
        assertEquals(1, f.gl.size)
        f.duringBuffer = null
        f.runGl()
        f.resize.drain()
        assertEquals(listOf("buffer-begin:1", "buffer-end:1", "display:1", "applied:1",
            "buffer-begin:0", "buffer-end:0", "display:0", "applied:0"), f.events)
    }

    @Test fun newerRequestDuringDisplayCannotStartAnotherGlOperationOrReenterTheCommit() {
        val f = Fixture()
        f.duringDisplay = {
            f.resize.offer(c)
            f.resize.drain()
            assertTrue(f.gl.isEmpty())
        }
        f.resize.offer(b)
        f.runGl()
        f.resize.drain()
        assertEquals(listOf("buffer-begin:1", "buffer-end:1", "display:1", "applied:1"), f.events)
        assertEquals(1, f.gl.size)
        f.duringDisplay = null
        f.runGl()
        f.resize.drain()
        assertEquals("applied:2", f.events.last())
    }

    @Test fun retirementBeforeAdmissionAndDuringBufferCompletionNeverTouchesTheDisplay() {
        for (duringBuffer in listOf(false, true)) {
            val f = Fixture()
            if (duringBuffer) f.duringBuffer = { f.resize.close() }
            f.resize.offer(b)
            if (!duringBuffer) f.resize.close()
            f.runGl()
            f.resize.drain()
            f.resize.offer(c)
            assertFalse(f.events.any { it.startsWith("display") || it.startsWith("applied") })
            assertTrue(f.gl.isEmpty())
            assertTrue(f.failures.isEmpty())
        }
    }

    @Test fun retirementDuringNativeDisplayCallSuppressesCommitAndAnyQueuedNextGeneration() {
        val f = Fixture()
        f.duringDisplay = { f.resize.offer(c); f.resize.close() }
        f.resize.offer(b)
        f.runGl()
        f.resize.drain()
        assertEquals(listOf("buffer-begin:1", "buffer-end:1", "display:1"), f.events)
        assertTrue(f.gl.isEmpty())
        assertTrue(f.failures.isEmpty())
    }

    @Test fun failedBufferAndFailedDisplayNeverCommitOrAdvanceAndReportOnlyOnce() {
        for (buffer in listOf(false, true)) {
            val f = Fixture()
            val error = IOException("native failure")
            if (buffer) f.bufferError = error else f.displayError = error
            f.resize.offer(b)
            f.runGl()
            f.resize.offer(c)
            f.resize.drain()
            f.resize.drain()
            f.resize.offer(a)
            assertEquals(listOf(error), f.failures)
            assertFalse(f.events.any { it.startsWith("applied") })
            if (buffer) assertFalse(f.events.any { it.startsWith("display") })
            assertTrue(f.gl.isEmpty())
        }
    }

    @Test fun rejectedOrThrowingPostCannotLeaveAnUnacknowledgedOperation() {
        for (throws in listOf(false, true)) {
            val f = Fixture()
            if (throws) f.postError = IllegalStateException("looper unavailable") else f.reject = true
            f.resize.offer(b)
            f.resize.drain()
            f.resize.offer(c)
            assertEquals(1, f.failures.size)
            assertTrue(f.events.isEmpty())
            assertTrue(f.gl.isEmpty())
        }
    }

    @Test fun delayedAdmissionAndDelayedAcknowledgmentHaveBoundedDeadlinesAndIgnoreLateWork() {
        for (afterBuffer in listOf(false, true)) {
            val f = Fixture()
            f.resize.offer(b)
            if (afterBuffer) f.runGl()
            f.now = 100
            f.resize.drain()
            if (!afterBuffer) f.runGl()
            f.resize.drain()
            assertEquals(1, f.failures.size)
            assertTrue(f.failures.single().message.orEmpty().startsWith("TIMEOUT:"))
            assertFalse(f.events.any { it.startsWith("display") || it.startsWith("applied") })
        }
    }

    @Test fun staleOrDuplicateGlActionsCannotAffectANewerGenerationOrAttempt() {
        val old = Fixture()
        old.resize.offer(b)
        val oldAction = old.gl.removeFirst()
        oldAction()
        oldAction()
        old.resize.offer(c)
        old.resize.drain()
        oldAction()
        old.runGl()
        old.resize.drain()
        assertEquals(2, old.events.count { it.startsWith("display") })
        assertEquals("applied:2", old.events.last())

        val retired = Fixture()
        retired.resize.offer(b)
        retired.current = false
        val replacement = Fixture()
        replacement.resize.offer(c)
        replacement.runGl()
        replacement.resize.drain()
        retired.runGl()
        retired.resize.drain()
        assertTrue(retired.events.isEmpty())
        assertTrue(retired.failures.isEmpty())
        assertEquals("applied:2", replacement.events.last())
    }

    @Test fun nativeDisplayReturningAfterDeadlineCannotCommitOrStartAnotherGeneration() {
        val f = Fixture()
        f.duringDisplay = { f.resize.offer(c); f.now = 100 }
        f.resize.offer(b)
        f.runGl()
        f.resize.drain()
        assertEquals(1, f.failures.size)
        assertTrue(f.failures.single().message.orEmpty().startsWith("TIMEOUT:"))
        assertEquals(listOf("buffer-begin:1", "buffer-end:1", "display:1"), f.events)
        assertTrue(f.gl.isEmpty())
    }

    @Test fun realGlThreadCompletionHappensBeforeMatchingWorkerDisplayResize() {
        val worker = Thread.currentThread()
        val pool = Executors.newSingleThreadExecutor()
        val native = Executors.newSingleThreadExecutor()
        val nativeTask = AtomicReference<Future<*>?>()
        val began = CountDownLatch(1)
        val release = CountDownLatch(1)
        val task = AtomicReference<Future<*>?>()
        val buffer = AtomicReference(a)
        val applied = mutableListOf<CaptureDisplay>()
        val failures = mutableListOf<Exception>()
        val resize = ProjectionResize(a, { true }, { action ->
            task.set(pool.submit { action() }); true
        }, { source ->
            assertNotSame(worker, Thread.currentThread())
            if (source == b) {
                began.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            }
            buffer.set(source)
        }, { source ->
            assertNotSame(worker, Thread.currentThread())
            assertEquals(source, buffer.get())
        }, applied::add, failures::add,
            postDisplay = { action -> nativeTask.set(native.submit { action() }); true })
        try {
            resize.offer(b)
            assertTrue(began.await(2, TimeUnit.SECONDS))
            resize.offer(c)
            resize.drain()
            assertTrue(applied.isEmpty())
            release.countDown()
            task.get()!!.get(2, TimeUnit.SECONDS)
            resize.drain()
            nativeTask.get()!!.get(2, TimeUnit.SECONDS)
            resize.drain()
            assertEquals(listOf(b), applied)
            task.get()!!.get(2, TimeUnit.SECONDS)
            resize.drain()
            nativeTask.get()!!.get(2, TimeUnit.SECONDS)
            resize.drain()
            assertEquals(listOf(b, c), applied)
            assertTrue(failures.isEmpty())
        } finally {
            release.countDown()
            resize.close()
            pool.shutdownNow()
            native.shutdownNow()
        }
    }

    @Test fun queuedNativeWorkIsFencedBeforeReplacementAndAsyncFailuresSurfaceOnDrain() {
        val f = Fixture()
        f.controller.offer(b)
        f.runGl()
        f.controller.drain()
        assertEquals(1, f.native.size)
        f.controller.close()
        assertFalse(f.controller.nativeInFlight)
        val replacement = Fixture()
        replacement.resize.offer(c)
        replacement.runGl()
        replacement.resize.drain()
        f.native.removeFirst().invoke()
        assertFalse(f.events.any { it.startsWith("display") })
        assertEquals("applied:2", replacement.events.last())

        val error = Fixture()
        error.displayError = IOException("binder")
        error.controller.offer(b)
        error.runGl()
        error.controller.drain()
        error.native.removeFirst().invoke()
        assertTrue(error.failures.isEmpty())
        error.controller.drain()
        assertSame(error.displayError, error.failures.single())
    }

    @Test fun nativeQueueRejectionAndThrowingDispatcherFailOnceWithoutCommitting() {
        for (throwing in listOf(false, true)) {
            val failures = mutableListOf<Exception>()
            var gl: (() -> Unit)? = null
            val resize = ProjectionResize(a, { true }, { gl = it; true }, {}, { fail("Must not resize") },
                { fail("Must not commit") }, failures::add,
                postDisplay = { if (throwing) throw IOException("dispatch") else false })
            resize.offer(b)
            gl!!()
            resize.drain()
            resize.drain()
            assertEquals(1, failures.size)
            assertFalse(resize.nativeInFlight)
        }
    }

    @Test fun heldNativeResizeNeverBlocksEncoderAndTimeoutRetainsFenceUntilItActuallyReturns() {
        val worker = NativeVideoWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val errors = mutableListOf<Exception>()
        val commits = mutableListOf<CaptureDisplay>()
        var now = 0L
        val gl = ArrayDeque<() -> Unit>()
        val resize = ProjectionResize(a, { true }, { gl.add(it); true }, {}, {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }, commits::add, errors::add, { now }, 100, worker::post)
        try {
            resize.offer(b)
            gl.removeFirst()()
            resize.drain()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(1000) { resize.offer(if (it % 2 == 0) a else c); resize.drain() }
            assertTrue(resize.nativeInFlight)
            assertTrue(gl.isEmpty())
            assertTrue(commits.isEmpty())
            now = 100
            resize.drain()
            assertEquals("TIMEOUT", SessionOutcome.errorCode(errors.single()))
            assertTrue(resize.nativeInFlight)
            assertTrue(worker.post { returned.countDown() })
            assertFalse(worker.post { fail("Mailbox must stay bounded") })
            release.countDown()
            assertTrue(returned.await(2, TimeUnit.SECONDS))
            assertFalse(resize.nativeInFlight)
            resize.drain()
            assertTrue(gl.isEmpty())
            assertTrue(commits.isEmpty())
            assertEquals(1, errors.size)
        } finally {
            release.countDown()
            resize.close()
            worker.close()
        }
        assertFalse(worker.post { fail("Closed native worker must reject work") })
    }

    @Test fun successfulSlowNativePairFinishesBeforeLatestCoalescedReturnToA() {
        val worker = NativeVideoWorker()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstReturned = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val secondReturned = CountDownLatch(1)
        val gl = ArrayDeque<() -> Unit>()
        val buffer = AtomicReference(a)
        val displayTargets = mutableListOf<CaptureDisplay>()
        val committed = mutableListOf<CaptureDisplay>()
        val errors = mutableListOf<Exception>()
        val resize = ProjectionResize(a, { true }, { gl.add(it); true }, buffer::set, { source ->
            assertEquals(source, buffer.get())
            displayTargets.add(source)
            if (source == b) {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            } else secondEntered.countDown()
        }, committed::add, errors::add, postDisplay = worker::post)
        try {
            resize.offer(b)
            gl.removeFirst()()
            resize.drain()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            repeat(1000) { resize.offer(if (it % 2 == 0) c else a); resize.drain() }
            assertTrue(gl.isEmpty())
            assertTrue(committed.isEmpty())
            assertTrue(worker.post { firstReturned.countDown() })
            release.countDown()
            assertTrue(firstReturned.await(2, TimeUnit.SECONDS))
            resize.drain()
            assertEquals(listOf(b), committed)
            assertEquals(1, gl.size)
            gl.removeFirst()()
            resize.drain()
            assertTrue(secondEntered.await(2, TimeUnit.SECONDS))
            assertTrue(worker.post { secondReturned.countDown() })
            assertTrue(secondReturned.await(2, TimeUnit.SECONDS))
            resize.drain()
            assertEquals(listOf(b, a), committed)
            assertEquals(listOf(b, a), displayTargets)
            assertTrue(gl.isEmpty())
            assertTrue(errors.isEmpty())
        } finally {
            release.countDown()
            resize.close()
            worker.close()
        }
    }
}
