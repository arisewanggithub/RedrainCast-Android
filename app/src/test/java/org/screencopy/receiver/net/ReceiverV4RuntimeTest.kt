package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ReceiverV4RuntimeTest {
    @Test(timeout = 20000) fun expiredBlockedVideoConstructorDoesNotBlockAudioOrStop() {
        val now = AtomicLong(1000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)
        val session = 488L
        val audio = Mockito.mock(AudioPlayer::class.java)
        Mockito.`when`(audio.decoderDescription).thenReturn("test audio")
        Mockito.`when`(audio.supportsAudibleProof()).thenReturn(true)
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                timeMilliseconds = { now.get() },
                acquireSession = { AutoCloseable { sessionClosed.countDown() } },
                videoFactory = { format, clock, failed, generation ->
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    VideoPlayer(format, clock, failed, RenderDecoder(), generation)
                }, audioFactory = { _, _, _ -> audio }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 4000
                    fun send(message: Message) = WireV4.write(control.outputStream, message)
                    fun next(): Message {
                        while (true) {
                            val message = WireV4.read(control.inputStream)
                            if (message.type != Type.PING) return message
                            send(Message.json(Type.PONG, JSONObject().put("nonce",
                                message.json().getInt("nonce")), session))
                        }
                    }
                    send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                        .put("versions", JSONArray().put(4)).put("name", "test")
                        .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                        .put("videoClockVersion", 1)
                        .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                    assertEquals(Type.HELLO, next().type)
                    val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250,
                        audioQueueLimitMs = 250), videoEnabled = true, audioEnabled = true)
                    send(Message.json(Type.SESSION_REQUEST, request, session))
                    val token = next().json().getString("mediaToken")
                    fun attach(channel: String, incarnation: Int = 1): Socket =
                        Socket(InetAddress.getLoopbackAddress(), server.listeningPort).also {
                            it.soTimeout = 4000
                            WireV4.write(it.outputStream, Message.json(Type.HELLO, JSONObject()
                                .put("role", "media").put("channel", channel).put("token", token)
                                .put("incarnation", incarnation), session))
                            assertEquals(Type.HELLO, WireV4.read(it.inputStream).type)
                        }
                    attach("video").use { video ->
                        WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                            .put("codec", "h264").put("width", 640).put("height", 360)
                            .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1),
                            session, 1, 1))
                        assertTrue(entered.await(3, TimeUnit.SECONDS))
                        now.addAndGet(11_000)
                        assertEquals(-1, video.inputStream.read())
                        attach("video", 2).use { retry ->
                            WireV4.write(retry.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                                .put("codec", "h264").put("width", 640).put("height", 360)
                                .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 2),
                                session, 1, 1))
                            assertEquals(-1, retry.inputStream.read())
                        }
                        attach("audio").use { audioLane ->
                            WireV4.write(audioLane.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                                .put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", 1),
                                session, 2, 1))
                            val ready = next()
                            assertEquals(Type.STREAM_READY, ready.type)
                            assertEquals(2, ready.track)
                            send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                            assertEquals(Type.SESSION_END, next().type)
                            assertFalse("session ownership must outlive the blocked native constructor",
                                sessionClosed.await(100, TimeUnit.MILLISECONDS))
                            release.countDown()
                            assertTrue(sessionClosed.await(4, TimeUnit.SECONDS))
                        }
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 20000) fun replacementKeepsSourceGenerationAndProvesRenderedKey() {
        val session = 487L
        val retired = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation ->
                if (track == 1 && incarnation == 1) retired.countDown()
            },
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, RenderDecoder(), generation)
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                fun send(message: Message) = WireV4.write(control.outputStream, message)
                fun next(): Message {
                    while (true) {
                        val result = WireV4.read(control.inputStream)
                        if (result.type != Type.PING) return result
                        send(Message.json(Type.PONG, JSONObject().put("nonce",
                            result.json().getInt("nonce")), session))
                    }
                }
                send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                    .put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                    .put("videoClockVersion", 1)
                    .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                assertEquals(Type.HELLO, next().type)
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250),
                    videoEnabled = true, audioEnabled = false)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                val accept = next()
                assertEquals(Type.SESSION_ACCEPT, accept.type)
                val token = accept.json().getString("mediaToken")
                fun lane(incarnation: Int, pts: Long) {
                    Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { media ->
                        media.soTimeout = 5000
                        WireV4.write(media.outputStream, Message.json(Type.HELLO, JSONObject()
                            .put("role", "media").put("channel", "video").put("token", token)
                            .put("incarnation", incarnation), session))
                        assertEquals(incarnation, WireV4.read(media.inputStream).json().getInt("incarnation"))
                        WireV4.write(media.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                            .put("codec", "h264").put("width", 640).put("height", 360)
                            .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", incarnation),
                            session, 1, 1))
                        val ready = next()
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(1L, ready.generation)
                        assertEquals(incarnation, ready.json().getInt("incarnation"))
                        WireV4.write(media.outputStream, Message(Type.VIDEO_FRAME, session = session,
                            track = 1, generation = 1, ptsUs = pts, flags = 1,
                            payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        for (state in listOf("stream-recovery-key", "stream-recovery-complete")) {
                            val proof = next()
                            assertEquals(state, proof.json().getString("state"))
                            assertEquals(incarnation, proof.json().getInt("incarnation"))
                        }
                    }
                }
                lane(1, 1_000_000)
                assertTrue(retired.await(3, TimeUnit.SECONDS))
                lane(2, 1_020_000)
                send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                assertEquals(Type.SESSION_END, next().type)
            }
        }
    }

    private class RenderDecoder : VideoDecoder {
        override val description = "v4 test decoder"
        override val supportsRenderedStatistics = true
        private val outputs = ConcurrentLinkedQueue<VideoOutput>()
        private var rendered: (Long, Long) -> Unit = { _, _ -> }
        private var currentPts = 0L
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { rendered = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(1024)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            outputs.add(VideoOutput(0, ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { currentPts = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) rendered(currentPts, System.nanoTime())
        }
        override fun close() {}
    }
}
