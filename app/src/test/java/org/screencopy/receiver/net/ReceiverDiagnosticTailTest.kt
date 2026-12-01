package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.AdmittedLiveDiagnosticSource
import dev.redrain.cast.diagnostics.DiagnosticRecorder
import dev.redrain.cast.diagnostics.LiveTrackApplicability
import dev.redrain.cast.diagnostics.ReceiverLiveDiagnosticBridge
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Wire
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ReceiverDiagnosticTailTest {
    private fun exercise(action: (ReceiverDiagnosticTail, Socket, AtomicBoolean, CountDownLatch) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { client ->
                listener.accept().use { socket ->
                    client.soTimeout = 2_000
                    val recorder = DiagnosticRecorder { 10L }
                    recorder.sessionStarted("receiver", 44)
                    val owner = AtomicBoolean(true)
                    val ready = CountDownLatch(1)
                    val closed = CountDownLatch(1)
                    val bridge = ReceiverLiveDiagnosticBridge(owner::get, {
                        AdmittedLiveDiagnosticSource.attach(recorder, 44, owner::get, setOf("session"),
                            LiveTrackApplicability("disabled", "disabled"), null, null)
                    }, { _, _ -> ready.countDown() })
                    try {
                        assertTrue(bridge.request(JSONObject().put("state", "live-diagnostic-request")
                            .put("message", "metadata").put("run", "a".repeat(32))
                            .put("requestId", "q1").put("after", "0").put("sequence", JSONObject.NULL)
                            .put("offset", 0)))
                        assertTrue(ready.await(2, TimeUnit.SECONDS))
                        val tail = ReceiverDiagnosticTail(socket, 44, bridge, owner::get,
                            { Wire.read(socket.inputStream) }, closed::countDown, timeoutMs = 250)
                        assertTrue(tail.start())
                        action(tail, client, owner, closed)
                        assertTrue(closed.await(2, TimeUnit.SECONDS))
                        assertFalse(tail.current())
                        assertEquals(-1, client.inputStream.read())
                    } finally { bridge.close() }
                }
            }
        }
    }

    @Test fun timeoutClosesAndFencesTail() = exercise { _, _, _, _ -> }

    @Test fun cancellationClosesAndFencesTail() = exercise { tail, _, _, _ -> tail.close() }

    @Test fun replacementFencesBeforeClosingTransport() = exercise { tail, _, owner, _ ->
        owner.set(false)
        assertFalse(tail.current())
        tail.close()
    }

    @Test fun transportFailureRetiresTail() = exercise { _, client, _, _ ->
        client.shutdownOutput()
    }
}
