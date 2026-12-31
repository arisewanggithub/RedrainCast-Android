package org.screencopy.receiver.net

import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ReceiverOptions
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Wire
import java.net.InetAddress
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ProductionTelemetryAdmissionTest {
    @Test(timeout = 15_000) fun productionReceiverKeepsCastingWithoutNegotiatingRemoteDiagnostics() {
            ReceiverServer("Receiver", Mockito.mock(Surface::class.java), { _, _ -> },
                { _, _ -> }, {}, port = 0).apply {
                // Keep the production constructor under test without broadcasting on the host LAN.
                ReceiverServer::class.java.getDeclaredField("discoveryEnabled").apply { isAccessible = true }
                    .setBoolean(this, false)
            }.use { server ->
                server.start()
                assertFalse(JSONObject(String(server.advertisement())).has("diagnostic"))
                fun connect() = Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 3000 }
                fun send(socket: Socket, type: Type, json: JSONObject, session: Long = 0) =
                    Wire.write(socket.outputStream, Message.json(type, json, session))
                connect().use { retiredLane ->
                    send(retiredLane, Type.HELLO, JSONObject().put("role", "diagnostic"))
                    assertEquals(Type.ERROR, Wire.read(retiredLane.inputStream).type)
                }
                connect().use { control ->
                    send(control, Type.HELLO, JSONObject().put("role", "sender")
                        .put("versions", JSONArray().put(4)).put("name", "test").put("audioOnlyVersion", 1)
                        .put("streamRecovery", true).put("streamRecoveryVersion", 2).put("videoClockVersion", 1)
                        .put("audioRecoveryCommitRevision", org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION)
                        .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())
                        .put("sessionTelemetry", dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability())
                        .put("liveSummary", JSONObject().put("version", 1))
                        .put("liveDiagnostics", 1).put("liveDiagnosticTail", 1)
                        .put("diagProxy", JSONObject().put("version", 2)))
                    val hello = Wire.read(control.inputStream)
                    assertEquals(Type.HELLO, hello.type)
                    for (field in listOf("liveSummary", "liveDiagnostics", "liveDiagnosticTail", "diagProxy")) {
                        assertFalse(hello.json().has(field))
                    }
                    assertTrue(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.supported(hello.json()))
                    val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":0,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"playback","codecOptions":""}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(audioQueueLimitMs = 250), false, true)
                    send(control, Type.SESSION_REQUEST, request, 71)
                    val accepted = Wire.read(control.inputStream)
                    assertEquals(Type.SESSION_ACCEPT, accepted.type)
                    val token = accepted.json().getString("mediaToken")
                    connect().use { video ->
                        send(video, Type.HELLO, JSONObject().put("role", "media").put("channel", "video")
                            .put("token", token).put("incarnation", 1), 71)
                        assertEquals(Type.ERROR, Wire.read(video.inputStream).type)
                        connect().use { audio ->
                            send(audio, Type.HELLO, JSONObject().put("role", "media").put("channel", "audio")
                                .put("token", token).put("incarnation", 1), 71)
                            assertEquals(Type.HELLO, Wire.read(audio.inputStream).type)
                            send(control, Type.PING, JSONObject().put("nonce", 12), 71)
                            assertEquals(Type.PONG, Wire.read(control.inputStream).type)
                            send(control, Type.STOP, JSONObject().put("reason", "test"), 71)
                            assertEquals(Type.SESSION_END, Wire.read(control.inputStream).type)
                        }
                    }
                }
            }
    }
}
