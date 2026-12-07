package org.screencopy.receiver.net

import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.VideoClockProtocol
import org.screencopy.receiver.protocol.Wire
import java.net.InetAddress
import java.net.Socket

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ProductionVideoClockTest {
    @Test(timeout = 15_000) fun productionReceiverAcknowledgesImplementedVideoClock() {
        ReceiverServer("Receiver", Mockito.mock(Surface::class.java), { _, _ -> },
            { _, _ -> }, {}, port = 0).apply {
            // Keep the production constructor under test without broadcasting on the host LAN.
            ReceiverServer::class.java.getDeclaredField("discoveryEnabled").apply { isAccessible = true }
                .setBoolean(this, false)
        }.use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { owner ->
                owner.soTimeout = 3000
                val hello = JSONObject().put("role", "sender")
                    .put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", StreamRecoveryProtocol.VERSION)
                    .put("videoClockVersion", VideoClockProtocol.VERSION)
                    .put("audioRecoveryCommitRevision", org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION)
                Wire.write(owner.outputStream, Message.json(Type.HELLO, hello))
                val reply = Wire.read(owner.inputStream)
                assertEquals(Type.HELLO, reply.type)
                assertEquals(VideoClockProtocol.VERSION, reply.json().getInt("videoClockVersion"))
            }
        }
    }
}
