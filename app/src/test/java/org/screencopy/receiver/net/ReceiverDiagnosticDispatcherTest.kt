package org.screencopy.receiver.net

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReceiverDiagnosticDispatcherTest {
    @Test fun startupCannotEvictAnAdmittedDiagnosticStart() {
        val dispatcher = ReceiverDiagnosticDispatcher(2)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val admission = CountDownLatch(1)
        val startup = CountDownLatch(1)
        try {
            assertTrue(dispatcher.publishStartup("block") { entered.countDown(); resume.await(3, TimeUnit.SECONDS) })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(dispatcher.publishAdmission { admission.countDown() })
            assertTrue(dispatcher.publishStartup("old") { fail("Evicted report was delivered") })
            assertTrue(dispatcher.publishStartup("new") { startup.countDown() })
            assertFalse(dispatcher.publishAdmission { fail("Excess admission was delivered") })
            resume.countDown()
            assertTrue(admission.await(2, TimeUnit.SECONDS))
            assertTrue(startup.await(2, TimeUnit.SECONDS))
        } finally {
            resume.countDown()
            dispatcher.shutdownForTest()
        }
    }
    @Test fun startupReportCanReplaceQueuedRoutineReportWithoutWaitingForSubscriber() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val dispatcher = ReceiverDiagnosticDispatcher(1)
        try {
            assertTrue(dispatcher.publish("first") {
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(dispatcher.publish("routine") { fail("Routine report should be evicted") })
            assertTrue(dispatcher.publishStartup("startup") { delivered.countDown() })
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            dispatcher.shutdownForTest()
        }
    }

    @Test fun stalledSubscriberCannotBlockProducerAndBacklogRemainsBounded() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(2)
        val producerLock = Any()
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = ReceiverDiagnosticDispatcher(2)
        try {
            assertTrue(dispatcher.publish("first") {
                assertFalse(Thread.holdsLock(producerLock))
                entered.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            executor.submit {
                synchronized(producerLock) {
                    assertTrue(dispatcher.publish("next") { delivered.countDown() })
                    assertTrue(dispatcher.publish("last") { delivered.countDown() })
                    assertFalse(dispatcher.publish("overflow") { fail("Unbounded report backlog") })
                }
            }.get(1, TimeUnit.SECONDS)
            release.countDown()
            assertTrue(delivered.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
            dispatcher.shutdownForTest()
        }
    }
}
