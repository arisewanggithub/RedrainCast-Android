package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.AdmittedLiveDiagnosticSource
import dev.redrain.cast.diagnostics.DiagnosticRecorder
import dev.redrain.cast.diagnostics.LiveTrackApplicability
import dev.redrain.cast.diagnostics.ReceiverLiveDiagnosticBridge
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Wire
import org.screencopy.receiver.protocol.Message
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ReceiverDiagnosticTailTest {
    private fun exercise(
        read: (Socket) -> Message = { Wire.read(it.inputStream) },
        action: (ReceiverDiagnosticTail, Socket, AtomicBoolean, CountDownLatch) -> Unit
    ) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { client ->
                listener.accept().use { socket ->
                    client.soTimeout = 2_000
                    val recorder = DiagnosticRecorder { 10L }
                    recorder.sessionStarted("receiver", 44)
                    val owner = AtomicBoolean(true)
                    val ready = CountDownLatch(1)
                    val closed = CountDownLatch(1)
                    val response = AtomicReference<JSONObject>()
                    // Closing a tail notifies its owner before the shared reader necessarily exits.
                    val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1))
                    val bridge = ReceiverLiveDiagnosticBridge(owner::get, {
                        AdmittedLiveDiagnosticSource.attach(recorder, 44, owner::get, setOf("session"),
                            LiveTrackApplicability("disabled", "disabled"), null, null)
                    }, { result, _ -> response.set(result.getJSONObject("result")); ready.countDown() })
                    var tail: ReceiverDiagnosticTail? = null
                    try {
                        assertTrue(bridge.request(JSONObject().put("state", "live-diagnostic-request")
                            .put("message", "metadata").put("run", "a".repeat(32))
                            .put("requestId", "q1").put("after", "0").put("sequence", JSONObject.NULL)
                            .put("offset", 0)))
                        assertTrue(ready.await(2, TimeUnit.SECONDS))
                        assertNotEquals(response.get().toString(), "error", response.get().optString("status"))
                        val activeTail = ReceiverDiagnosticTail(socket, 44, bridge, owner::get,
                            { read(socket) }, closed::countDown, timeoutMs = 250, worker = worker)
                        tail = activeTail
                        val started = activeTail.start()
                        assertTrue("tail start rejected: bridgeOpen=${bridge.isOpen()}, socketClosed=${socket.isClosed}, " +
                            "workerActive=${worker.activeCount}, workerQueued=${worker.queue.size}", started)
                        action(activeTail, client, owner, closed)
                        assertTrue(closed.await(2, TimeUnit.SECONDS))
                        assertFalse(activeTail.current())
                        assertEquals(-1, client.inputStream.read())
                    } finally {
                        tail?.close()
                        bridge.close()
                        worker.shutdown()
                        assertTrue("tail reader did not retire", worker.awaitTermination(2, TimeUnit.SECONDS))
                    }
                }
            }
        }
    }

    @Test fun timeoutClosesAndFencesTail() = exercise { _, _, _, _ -> }

    @Test fun cancellationClosesAndFencesTail() = exercise { tail, _, _, _ -> tail.close() }

    @Test fun closedNotificationDoesNotWaitForReaderRetirement() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        exercise(read = {
            entered.countDown()
            try { assertTrue(release.await(2, TimeUnit.SECONDS)) }
            finally { exited.countDown() }
            throw IOException("test reader released")
        }) { tail, _, _, closed ->
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                tail.close()
                assertTrue(closed.await(2, TimeUnit.SECONDS))
                assertEquals(1, exited.count)
            } finally { release.countDown() }
        }
    }

    @Test fun replacementFencesBeforeClosingTransport() = exercise { tail, _, owner, _ ->
        owner.set(false)
        assertFalse(tail.current())
        tail.close()
    }

    @Test fun transportFailureRetiresTail() = exercise { _, client, _, _ ->
        client.shutdownOutput()
    }
}
