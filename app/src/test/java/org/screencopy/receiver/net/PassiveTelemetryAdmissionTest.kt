package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.DiagnosticKind
import dev.redrain.cast.diagnostics.DiagnosticPoint
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.Socket

class PassiveTelemetryAdmissionTest {
    @Test(timeout = 15_000) fun ordinaryCastPublishesFinalTransportEvidenceBeforeTerminal() {
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { peer ->
                peer.soTimeout = 3000
                val session = 77L
                fun send(type: Type, json: JSONObject, owner: Long = session) =
                    WireV4.write(peer.outputStream, Message.json(type, json, owner))
                var final: SessionTelemetryProtocol.Batch? = null
                fun expect(type: Type): Message {
                    while (true) {
                        val message = WireV4.read(peer.inputStream)
                        if (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry") {
                            val batch = SessionTelemetryProtocol.parse(message.payload)
                            if (batch.final) final = batch
                        } else {
                            assertEquals(type, message.type)
                            return message
                        }
                    }
                }
                val capability = SessionTelemetryProtocol.capability()
                send(Type.HELLO, V4Fixtures.hello("sender", "Phone").put("sessionTelemetry", capability), 0)
                val hello = expect(Type.HELLO).json()
                assertTrue(SessionTelemetryProtocol.supported(hello))
                assertFalse(hello.has("diagnostics"))
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250), true, false)
                send(Type.SESSION_REQUEST, request.put("sessionTelemetry", capability))
                val acceptance = WireV4.read(peer.inputStream)
                assertEquals(Type.SESSION_ACCEPT, acceptance.type)
                assertEquals(session, acceptance.session)
                val accept = acceptance.json()
                assertTrue(SessionTelemetryProtocol.supported(accept))
                assertFalse(accept.has("diagnostic"))
                repeat(7) { nonce ->
                    send(Type.PING, JSONObject().put("nonce", nonce))
                    expect(Type.PONG)
                }
                send(Type.STOP, JSONObject().put("reason", "done"))
                val terminal = expect(Type.SESSION_END).json()
                val batch = checkNotNull(final)
                assertEquals(batch.sequence.toString(), terminal.getString("finalSeq"))
                val read = batch.state.single { row ->
                    row.kind == DiagnosticKind.TRANSPORT_HEALTH.ordinal + 1 && row.track == 0 &&
                        row.detail[3] == DiagnosticPoint.READ.ordinal.toLong()
                }
                assertTrue(read.detail[4] > 0)
            }
        }
    }
}
