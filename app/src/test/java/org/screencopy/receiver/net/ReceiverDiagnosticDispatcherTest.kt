package org.screencopy.receiver.net

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ReceiverDiagnosticDispatcherTest {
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
