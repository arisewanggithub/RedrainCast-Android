package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.RunnableScheduledFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class TelemetryRegistryRetirementTest {
    private class Expiry(val action: Runnable) : FutureTask<Unit>(Callable { action.run() }),
        RunnableScheduledFuture<Unit> {
        override fun isPeriodic() = false
        override fun getDelay(unit: TimeUnit) = unit.convert(10, TimeUnit.SECONDS)
        override fun compareTo(other: Delayed) = getDelay(TimeUnit.NANOSECONDS)
            .compareTo(other.getDelay(TimeUnit.NANOSECONDS))
    }

    private class LifecycleWorker : ScheduledThreadPoolExecutor(1) {
        val pending = ConcurrentLinkedQueue<Runnable>()
        val expiries = mutableListOf<Expiry>()
        override fun execute(command: Runnable) { pending.add(command) }
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            Expiry(command).also { expiries.add(it) }

        fun drain() {
            repeat(8) { pending.poll()?.run() ?: return }
            assertTrue("Retirement must not keep retrying", pending.isEmpty())
        }
    }

    private class SaturatedCleanup : AutoCloseable {
        private val release = CountDownLatch(1)
        private val drained = CountDownLatch(1)
        init {
            val entered = CountDownLatch(1)
            TelemetryRegistry.tailCleanup.execute {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            check(entered.await(2, TimeUnit.SECONDS))
            repeat(3) { TelemetryRegistry.tailCleanup.execute {} }
            TelemetryRegistry.tailCleanup.execute { drained.countDown() }
        }
        override fun close() {
            release.countDown()
            check(drained.await(2, TimeUnit.SECONDS))
        }
    }

    private fun attach(recorder: DiagnosticRecorder, session: Long) =
        AdmittedLiveDiagnosticSource.attach(recorder, session, { true }, setOf("session"),
            LiveTrackApplicability("disabled", "disabled"), null, null, role = "sender")

    private fun retainedTail(): Any? =
        (TelemetryRegistry::class.java.getDeclaredField("senderTail").apply { isAccessible = true }
            .get(null) as AtomicReference<*>).get()

    @Test(timeout = 10_000) fun saturatedRetirementFencesImmediatelyThenEndsAndArmsNextWithoutAnotherTrigger() {
        val previous = TelemetryRegistry.tailWorker
        val lifecycle = LifecycleWorker()
        TelemetryRegistry.tailWorker = lifecycle
        val recorder = DiagnosticRecorder { 100L }
        recorder.sessionStarted("sender", 980)
        val source = attach(recorder, 980)
        val releaseRecorder = CountDownLatch(1)
        val enteredRecorder = CountDownLatch(1)
        val holder = Thread {
            synchronized(recorder) {
                enteredRecorder.countDown()
                check(releaseRecorder.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            SaturatedCleanup().use {
                holder.start()
                assertTrue(enteredRecorder.await(2, TimeUnit.SECONDS))
                val finished = AtomicInteger()
                try {
                    TelemetryRegistry.endLiveSender(recorder, 980) {
                        assertEquals(0, recorder.status().getJSONArray("sessions").length())
                        val terminal = recorder.liveLaneSnapshot(source.captureId, 0, 32).records
                            .map { JSONObject(String(it, Charsets.UTF_8)) }
                        assertEquals(1, terminal.count { it.optString("kind") == "LIVE_SUMMARY" &&
                            it.getJSONObject("data").optBoolean("final") })
                        val stopped = terminal.single { it.optString("kind") == "diagnostic_stopped" }
                        assertEquals("session_ended", stopped.getJSONObject("data").getString("reason"))
                        finished.incrementAndGet()
                    }
                    assertEquals(0, finished.get())
                    assertFalse(source.current())
                    assertEquals(1, lifecycle.pending.size)
                    assertTrue(ShadowLog.getLogsForTag("RemoteDiagnostics")
                        .any { it.msg == "live_tail_retirement_queue_full" })
                } finally {
                    releaseRecorder.countDown()
                    holder.join(2000)
                }
                // A diagnostic tick can observe the fence before the deferred drain starts.
                // It must retain terminal metadata without reopening producer/delivery admission.
                recorder.status()
                assertFalse(source.current())
                assertEquals(0, finished.get())
                val duplicateFinished = AtomicInteger()
                try {
                    TelemetryRegistry.endLiveSender(recorder, 980) { duplicateFinished.incrementAndGet() }
                    fail("An extra observer must be rejected, never acknowledged before finalization")
                } catch (error: RejectedExecutionException) {
                    assertEquals("live_tail_retirement_observer_busy", error.message)
                }
                assertEquals(0, duplicateFinished.get())
                lifecycle.drain()
                assertEquals(1, finished.get())
                assertEquals(0, recorder.status().getJSONArray("sessions").length())
                val records = recorder.liveLaneSnapshot(source.captureId, 0, 32).records
                    .map { JSONObject(String(it, Charsets.UTF_8)) }
                assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
                    it.getJSONObject("data").optBoolean("final") })
                assertTrue(records.any { it.optString("kind") == "diagnostic_stopped" })
                source.cleanup()
                val protocol = DiagnosticProtocol(recorder)
                try {
                    protocol.handle(JSONObject().put("v", 2).put("id", "hello").put("op", "HELLO")
                        .put("args", JSONObject()).toString().toByteArray())
                    val response = protocol.handle(JSONObject().put("v", 2).put("id", "next")
                        .put("op", "LIVE_ARM").put("args", JSONObject().put("waitMs", 30_000))
                        .toString().toByteArray())
                    assertTrue(response.toString(), response.getBoolean("ok"))
                    assertEquals("armed", response.getJSONObject("result").getString("status"))
                } finally { protocol.closeLiveRecords() }
            }
        } finally {
            releaseRecorder.countDown()
            source.cleanup()
            TelemetryRegistry.tailWorker = previous
            lifecycle.shutdownNow()
        }
    }

    @Test(timeout = 10_000) fun rapidRejectedReplacementsCoalesceWithoutEndingOrDiscardingSuccessor() {
        val previous = TelemetryRegistry.tailWorker
        val lifecycle = LifecycleWorker()
        TelemetryRegistry.tailWorker = lifecycle
        val recorder = DiagnosticRecorder { 100L }
        recorder.sessionStarted("sender", 1)
        val oldSource = attach(recorder, 1)
        try {
            SaturatedCleanup().use {
                TelemetryRegistry.endLiveSender(recorder, 1)
                oldSource.retireAsync()
                for (session in 1L..100L) {
                    recorder.sessionStarted("sender", session)
                    TelemetryRegistry.endLiveSender(recorder, session)
                    assertEquals(1, lifecycle.pending.size)
                }
                recorder.sessionStarted("sender", 101)
                TelemetryRegistry.endLiveSender(recorder, 1)
                lifecycle.drain()
                assertNull("Cleanup of the earlier capture must not be overwritten", recorder.captureIdentity)
                val successor = attach(recorder, 101)
                oldSource.retireAsync()
                oldSource.cleanup()
                TelemetryRegistry.endLiveSender(recorder, 100)
                lifecycle.drain()
                assertTrue(successor.current())
                assertEquals(successor.captureId, recorder.captureIdentity)
                assertEquals("101", recorder.status().getJSONArray("sessions")
                    .getJSONObject(0).getString("session"))
                TelemetryRegistry.endLiveSender(recorder, 101)
                successor.retireAsync()
                lifecycle.drain()
                assertEquals(0, recorder.status().getJSONArray("sessions").length())
                assertNull(recorder.captureIdentity)
                assertNotNull(recorder.armNextLiveSender(LiveSenderPrearm(), 30_000))
                recorder.revoke()
            }
        } finally {
            oldSource.cleanup()
            TelemetryRegistry.tailWorker = previous
            lifecycle.shutdownNow()
        }
    }

    @Test(timeout = 10_000) fun expiryDetachesOnlyMatchingTailAndNeverWaitsForRecorder() {
        val previous = TelemetryRegistry.tailWorker
        val previousClock = TelemetryRegistry.tailClock
        val lifecycle = LifecycleWorker()
        val now = AtomicLong(100)
        TelemetryRegistry.tailWorker = lifecycle
        TelemetryRegistry.tailClock = now::get
        val first = SenderTelemetrySession(false, {})
        val second = SenderTelemetrySession(false, {})
        val recorder = DiagnosticRecorder { 100L }
        val releaseRecorder = CountDownLatch(1)
        val enteredRecorder = CountDownLatch(1)
        val holder = Thread {
            synchronized(recorder) {
                enteredRecorder.countDown()
                check(releaseRecorder.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            TelemetryRegistry.beginSender(981, first)
            TelemetryRegistry.end("sender", first)
            val oldExpiry = lifecycle.expiries.last()
            TelemetryRegistry.beginSender(982, second)
            recorder.sessionStarted("sender", 982)
            second.configureLiveDiagnostics({}, LiveTrackApplicability("disabled", "disabled")) { null }
            val handle = checkNotNull(TelemetryRegistry.liveSession { true })
            val source = handle.openLocalRecords(recorder)
            recorder.sessionEnded("sender", 982)
            TelemetryRegistry.end("sender", second)
            val newTail = checkNotNull(retainedTail())
            val newExpiry = lifecycle.expiries.last()
            // Invoke the cancelled action itself, as if it had already started before cancel.
            oldExpiry.action.run()
            assertSame(newTail, retainedTail())
            assertTrue(handle.retired())
            holder.start()
            assertTrue(enteredRecorder.await(2, TimeUnit.SECONDS))
            try {
                now.addAndGet(10_000_000_000L)
                newExpiry.action.run()
                assertNull(retainedTail())
                assertFalse(source.current())
                assertTrue(handle.expired())
                assertFalse(handle.current())
                oldExpiry.action.run()
                newExpiry.action.run()
                assertNull(retainedTail())
            } finally {
                releaseRecorder.countDown()
                holder.join(2000)
            }
            TelemetryRegistry.tailCleanup.submit {}.get(2, TimeUnit.SECONDS)
            assertNull(recorder.captureIdentity)
        } finally {
            releaseRecorder.countDown()
            TelemetryRegistry.fenceForNewSender()
            first.finish()
            second.finish()
            lifecycle.drain()
            TelemetryRegistry.tailWorker = previous
            TelemetryRegistry.tailClock = previousClock
            lifecycle.shutdownNow()
        }
    }
}
