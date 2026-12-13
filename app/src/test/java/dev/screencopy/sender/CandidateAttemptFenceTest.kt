package dev.screencopy.sender

import android.net.Network
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CandidateAttemptFenceTest {
    @Test fun delayedLossCallbackClosesOnlyTheExactSocketCapturedForItsNetwork() {
        val firstNetwork = Mockito.mock(Network::class.java)
        val secondNetwork = Mockito.mock(Network::class.java)
        val fence = CandidateAttemptFence()
        fence.networkAvailable(firstNetwork)
        fence.networkAvailable(secondNetwork)
        val firstSocket = Socket()
        val secondSocket = Socket()
        val firstTarget = ReceiverTarget("192.0.2.1", 41000, network = firstNetwork)
        val secondTarget = ReceiverTarget("192.0.2.2", 41000, network = secondNetwork)
        val firstAttempt = checkNotNull(fence.begin(firstTarget, firstSocket) { true })

        val capturedByLossCallback = checkNotNull(fence.networkLost(firstNetwork))
        assertSame(firstAttempt, capturedByLossCallback)
        fence.finish(firstAttempt)
        val secondAttempt = checkNotNull(fence.begin(secondTarget, secondSocket) { true })

        capturedByLossCallback.socket.close()
        fence.finish(firstAttempt)

        assertTrue(firstSocket.isClosed)
        assertFalse(secondSocket.isClosed)
        assertSame(secondAttempt, fence.networkLost(secondNetwork))
        secondAttempt.socket.close()
    }

    @Test fun retiredNetworkCannotPublishANewCandidateAttempt() {
        val network = Mockito.mock(Network::class.java)
        val fence = CandidateAttemptFence()
        fence.networkAvailable(network)
        val staleTarget = ReceiverTarget("192.0.2.1", 41000, network = network)
        val socket = Socket()

        fence.networkLost(network)

        assertNull(fence.begin(staleTarget, socket) { true })
        socket.close()
    }

    @Test(timeout = 10_000) fun stopDuringNetworkAvailabilityCheckPreventsAttemptPublication() {
        val network = Mockito.mock(Network::class.java)
        val fence = CandidateAttemptFence()
        val outcome = SessionOutcome()
        val socket = Socket()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        fence.networkAvailable(network)
        try {
            val result = executor.submit<Throwable?> {
                runCatching {
                    fence.begin(ReceiverTarget("192.0.2.1", 41000, network = network), socket,
                        { if (outcome.stopping) throw SessionCancelledException() }) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        true
                    }
                }.exceptionOrNull()
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(outcome.requestStop())
            release.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS) is SessionCancelledException)
            assertNull(fence.networkLost(network))
        } finally {
            release.countDown()
            executor.shutdownNow()
            socket.close()
        }
    }
}
