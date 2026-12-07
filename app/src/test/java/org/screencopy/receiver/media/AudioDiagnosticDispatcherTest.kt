package org.screencopy.receiver.media

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AudioDiagnosticDispatcherTest {
    @Test fun concurrentProducersAreBoundedAndPreserveAcceptedPerProducerOrder() {
        val idle = CountDownLatch(1)
        val wake = CountDownLatch(1)
        val dispatcher = AudioDiagnosticDispatcher(64, beforeFirstParkForTest = {
            idle.countDown()
            check(wake.await(10, TimeUnit.SECONDS))
        })
        val rows = CopyOnWriteArrayList<Pair<Int, Int>>()
        val accepted = Array(8) { mutableListOf<Int>() }
        lateinit var delivered: CountDownLatch
        val start = CountDownLatch(1)
        try {
            assertTrue(idle.await(3, TimeUnit.SECONDS))
            val producers = (0 until 8).map { producer ->
                Thread {
                    start.await()
                    repeat(40) { index ->
                        if (dispatcher.publishAction { rows.add(producer to index); delivered.countDown() })
                            accepted[producer].add(index)
                    }
                }.apply { start() }
            }
            start.countDown()
            producers.forEach { it.join(3000); assertFalse(it.isAlive) }
            val count = accepted.sumOf { it.size }
            assertTrue(count <= 64)
            assertEquals(320L - count, dispatcher.dropped())
            delivered = CountDownLatch(count)
            wake.countDown()
            assertTrue(delivered.await(3, TimeUnit.SECONDS))
            repeat(8) { producer ->
                assertEquals(accepted[producer], rows.filter { it.first == producer }.map { it.second })
            }
        } finally { start.countDown(); wake.countDown(); dispatcher.shutdownForTest() }
    }

    @Test fun stalledTypedCallbackDoesNotBlockProducersAndCountsOverflow() {
        val dispatcher = AudioDiagnosticDispatcher(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(dispatcher.publishAction {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            executor.submit {
                assertTrue(dispatcher.publishAction { delivered.countDown() })
                assertFalse(dispatcher.publishAction { fail("overflow delivered") })
            }.get(2, TimeUnit.SECONDS)
            assertEquals(1L, dispatcher.dropped())
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
            dispatcher.shutdownForTest()
        }
    }

    @Test fun stalledConsumerBoundsLossAndRetainsAcceptedEpochOrderAfterRetirement() {
        val idle = CountDownLatch(1)
        val wake = CountDownLatch(1)
        val dispatcher = AudioDiagnosticDispatcher(2, beforeFirstParkForTest = {
            idle.countDown()
            check(wake.await(10, TimeUnit.SECONDS))
        })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val newerRelease = CountDownLatch(1)
        val finished = CountDownLatch(3)
        val oldAndNew = CountDownLatch(2)
        val rows = CopyOnWriteArrayList<String>()
        fun history(pts: Long): AudioDiagnosticSnapshot {
            val value = AudioEventHistory()
            value.start(0)
            value.record(1, "receive", pts, 1)
            return checkNotNull(value.capture(2, 1))
        }
        fun finalWindow(): AudioDiagnosticSnapshot {
            val value = AudioServiceDiagnostic(48000)
            value.start(0, 0)
            return checkNotNull(value.capture(10, 0, true))
        }
        val old: (String) -> Unit = { line ->
            rows.add("session=1 epoch=1 $line")
            if (line.contains("event=AUDIO_UNDERRUN_HISTORY")) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            if (line.contains("event=AUDIO_SERVICE_WINDOW")) { oldAndNew.countDown(); finished.countDown() }
        }
        val newer: (String) -> Unit = { line ->
            rows.add("session=1 epoch=2 $line")
            if (line.contains("event=AUDIO_SERVICE_WINDOW")) {
                oldAndNew.countDown()
                finished.countDown()
                check(newerRelease.await(10, TimeUnit.SECONDS))
            }
        }
        val nextSession: (String) -> Unit = { line ->
            rows.add("session=2 epoch=1 $line")
            finished.countDown()
        }
        try {
            assertTrue(idle.await(3, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish(history(10), old))
            wake.countDown()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            // The old epoch is retired while its callback is in flight.
            assertTrue(dispatcher.publish(finalWindow(), old))
            assertTrue(dispatcher.publish(finalWindow(), newer))
            assertFalse(dispatcher.publish(finalWindow(), newer))
            assertEquals(1L, dispatcher.dropped())
            release.countDown()
            // Wait for the accepted old/new reports before submitting the next session.
            assertTrue(oldAndNew.await(3, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish(finalWindow(), nextSession))
            newerRelease.countDown()
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            val windows = rows.filter { it.contains("event=AUDIO_SERVICE_WINDOW") }
            assertTrue(windows[0].startsWith("session=1 epoch=1 "))
            assertTrue(windows[1].startsWith("session=1 epoch=2 "))
            assertTrue(windows[2].startsWith("session=2 epoch=1 "))
            assertTrue(windows.all { it.contains("dispatcher_dropped_total=1") })
        } finally {
            wake.countDown()
            release.countDown()
            newerRelease.countDown()
            dispatcher.shutdownForTest()
        }
    }

    @Test fun callbackFailureIsReportedAndDoesNotStopFollowingReports() {
        val errors = CopyOnWriteArrayList<Throwable>()
        val idle = CountDownLatch(1)
        val wake = CountDownLatch(1)
        val errorEntered = CountDownLatch(1)
        val errorRelease = CountDownLatch(1)
        val dispatcher = AudioDiagnosticDispatcher(2, beforeFirstParkForTest = {
            idle.countDown()
            check(wake.await(10, TimeUnit.SECONDS))
        }) {
            errors.add(it)
            errorEntered.countDown()
            check(errorRelease.await(10, TimeUnit.SECONDS))
        }
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        try {
            assertTrue(idle.await(3, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish(AudioDiagnosticSnapshot { listOf("first") }) {
                first.countDown()
                throw IllegalStateException("private details")
            })
            wake.countDown()
            assertTrue(first.await(3, TimeUnit.SECONDS))
            assertTrue(errorEntered.await(3, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish(AudioDiagnosticSnapshot { listOf("second") }) {
                assertTrue(it.contains("dispatcher_failed_total=1"))
                second.countDown()
            })
            errorRelease.countDown()
            assertTrue(second.await(3, TimeUnit.SECONDS))
            assertEquals(1L, dispatcher.failed())
            assertEquals(1, errors.size)
        } finally { wake.countDown(); errorRelease.countDown(); dispatcher.shutdownForTest() }
    }

    @Test fun errorsPropagateToTheWorkerUncaughtHandler() {
        val idle = CountDownLatch(1)
        val wake = CountDownLatch(1)
        val uncaught = CountDownLatch(1)
        val received = AtomicReference<Throwable>()
        val handled = AtomicInteger()
        val dispatcher = AudioDiagnosticDispatcher(1, beforeFirstParkForTest = {
            Thread.currentThread().uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure ->
                received.set(failure)
                uncaught.countDown()
            }
            idle.countDown()
            check(wake.await(10, TimeUnit.SECONDS))
        }, error = { handled.incrementAndGet() })
        try {
            assertTrue(idle.await(3, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish(AudioDiagnosticSnapshot { listOf("summary") }) {
                throw AssertionError("injected")
            })
            wake.countDown()
            assertTrue(uncaught.await(3, TimeUnit.SECONDS))
            assertTrue(received.get() is AssertionError)
            assertEquals(0, handled.get())
            assertEquals(0L, dispatcher.failed())
        } finally { wake.countDown(); dispatcher.shutdownForTest() }
    }
}
