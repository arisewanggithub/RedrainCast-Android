package dev.screencopy.sender

import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ProtocolException
import org.json.JSONArray
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SenderV4TracksTest {
    @Test fun staleNativeFailureCannotRetireOrReviveAnotherSourceEpoch() {
        SenderV4Tracks(19, ReceiverTarget("127.0.0.1", 1), "a".repeat(64),
            MediaBudget(withVideo = true, withAudio = false), withVideo = true, withAudio = false,
            requestKeyFrame = {}).use { tracks ->
            assertTrue(tracks.sourceStarting(1, 1))
            assertTrue(tracks.sourceStarted(1, 1))
            assertTrue(tracks.sourceFailed(1, 1, java.io.IOException("TIMEOUT: old source")))
            assertFalse(tracks.sourceStarted(1, 1))
            assertTrue(tracks.sourceStarting(1, 2))
            assertTrue(tracks.sourceStarted(1, 2))
            assertFalse(tracks.sourceFailed(1, 1, java.io.IOException("TIMEOUT: late callback")))
            tracks.config(1, 1, Wire.obj("codec" to "h264"))
        }
    }
    @Test fun acceptedTrackAssemblyQueuesConfigAndFencesSourceProofsUntilFreshKeyIsSubmitted() {
        val session = 19L
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val configuration = CompletableFuture<Message>()
            val frame = CompletableFuture<Message>()
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val hello = WireV4.read(socket.inputStream)
                    WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                        Wire.obj("channel" to "video", "incarnation" to hello.json().getInt("incarnation")), session))
                    configuration.complete(WireV4.read(socket.inputStream))
                    frame.complete(WireV4.read(socket.inputStream))
                    assertEquals(-1, socket.inputStream.read())
                }
            }
            val keyRequests = AtomicInteger()
            SenderV4Tracks(session, ReceiverTarget("127.0.0.1", server.localPort), "a".repeat(64),
                MediaBudget(withVideo = true, withAudio = false), withVideo = true, withAudio = false,
                requestKeyFrame = { keyRequests.incrementAndGet() }).use { tracks ->
                tracks.config(1, 1, Wire.obj("codec" to "h264"))
                tracks.start()
                val config = configuration.get(3, TimeUnit.SECONDS)
                assertEquals(Type.STREAM_CONFIG, config.type)
                assertEquals(1L, config.generation)
                val incarnation = config.json().getInt("incarnation")
                assertTrue(tracks.ready(Wire.Message(Wire.STREAM_READY, 0, session, 1, 1, -1,
                    Wire.obj("ok" to true, "incarnation" to incarnation).toString().toByteArray())))
                assertTrue(keyRequests.get() >= 1)
                assertFalse(tracks.isActive(1))
                val pts = System.nanoTime() / 1000
                tracks.packet(Wire.Message(Wire.VIDEO_FRAME, 1, session, 1, 1, pts,
                    byteArrayOf(0, 0, 0, 1, 0x65, 1)))
                assertEquals(pts, frame.get(3, TimeUnit.SECONDS).ptsUs)
                fun proof(state: String, attempt: Int) = Wire.control(Wire.STATUS, session,
                    Wire.obj("state" to state, "track" to 1, "incarnation" to attempt,
                        "generation" to 1, "keyPtsUs" to pts.toString()))
                assertFalse(tracks.status(proof("stream-recovery-key", incarnation + 1)))
                assertTrue(tracks.status(proof("stream-recovery-key", incarnation)))
                assertFalse(tracks.isActive(1))
                assertTrue(tracks.status(proof("stream-recovery-complete", incarnation)))
                assertTrue(tracks.isActive(1))
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

        @Test fun explicitV4ControlAdmitsMediaAndFatalControlLossStopsLaneRetryOwnership() {
            val session = 29L
            ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { control ->
                        assertEquals("[4]", WireV4.read(control.inputStream).json().getJSONArray("versions").toString())
                        WireV4.write(control.outputStream, Message.json(Type.HELLO,
                            Wire.obj("role" to "receiver", "name" to "Fixture", "versions" to JSONArray().put(4),
                                "videoRotation" to true, "streamRecovery" to true, "streamRecoveryVersion" to 2,
                                "videoClockVersion" to 1, "receiverOptions" to ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                        val request = WireV4.read(control.inputStream)
                        assertEquals(Type.SESSION_REQUEST, request.type)
                        WireV4.write(control.outputStream, Message.json(Type.SESSION_ACCEPT,
                            Wire.obj("tracks" to JSONArray().put(1), "mediaToken" to "a".repeat(64),
                                "receiverOptions" to request.json().getJSONObject("receiverOptions")), session))
                        server.accept().use { video ->
                            val hello = WireV4.read(video.inputStream)
                            assertEquals("video", hello.json().getString("channel"))
                            assertEquals(1, hello.json().getInt("incarnation"))
                            WireV4.write(video.outputStream, Message.json(Type.HELLO,
                                Wire.obj("channel" to "video", "incarnation" to 1), session))
                            assertEquals(Type.STREAM_CONFIG, WireV4.read(video.inputStream).type)
                            WireV4.write(control.outputStream, Message.json(Type.STREAM_READY,
                                Wire.obj("ok" to true, "incarnation" to 1), session, 1, 1))
                            control.close()
                            assertEquals(-1, video.inputStream.read())
                        }
                    }
                }
                ReceiverLink.v4Control(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    link.connect()
                    assertTrue(link.usesV4)
                    val settings = Settings().apply { audio = false }
                    val request = settings.request()
                    link.selectReceiverOptions(request, settings, false)
                    link.selectVideoClock(request, settings)
                    link.send(Wire.control(Wire.SESSION_REQUEST, session, request))
                    val tracks = link.prepareV4Media(session, link.receive(), settings,
                        MediaBudget(withVideo = true, withAudio = false), {})
                    tracks.config(1, 1, Wire.obj("codec" to "h264"))
                    tracks.start()
                    assertTrue(tracks.ready(link.receive()))
                    assertThrows(EOFException::class.java) { link.receive() }
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }

        @Test fun explicitV4ControlNeverRetriesPeerAsVersionThree() {
            ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        assertEquals("[4]", WireV4.read(socket.inputStream).json().getJSONArray("versions").toString())
                        Wire.write(socket.outputStream, Wire.control(Wire.HELLO, 0,
                            Wire.obj("role" to "receiver", "name" to "Old", "versions" to JSONArray().put(3))))
                        try { assertEquals(-1, socket.inputStream.read()) }
                        catch (_: java.net.SocketException) { /* Unread v3 body may reset the rejected socket. */ }
                    }
                }
                ReceiverLink.v4Control(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    assertThrows(ProtocolException::class.java) { link.connect() }
                }
                peer.get(3, TimeUnit.SECONDS)
            }
    }
}
