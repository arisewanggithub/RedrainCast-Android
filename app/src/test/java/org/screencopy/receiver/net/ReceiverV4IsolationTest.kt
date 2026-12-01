package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.*
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ReceiverV4IsolationTest {
    @Test(timeout = 25000) fun videoConstructorExpiryKeepsAudioPresentedAndAllowsRetry() {
        val now = AtomicLong(1000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            timeMilliseconds = { now.get() },
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                if (creates.incrementAndGet() == 1L) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
                VideoPlayer(format, clock, failed, Decoder(rendered), generation)
            }).use { server ->
            try {
                server.start()
                Peer(server, 496).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.lane(1, 1).use { video ->
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            now.addAndGet(11_000)
                            assertEquals(-1, video.inputStream.read())
                            presented.clear()
                            peer.audio(audio)
                            assertNotNull("audio did not continue presenting", presented.poll(3, TimeUnit.SECONDS))
                            peer.lane(1, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            release.countDown()
                            assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                            peer.lane(1, 3).use { replacement ->
                                peer.ready(1, 3)
                                peer.video(replacement, true)
                                peer.proof(1, 3, "stream-recovery-key")
                                peer.proof(1, 3, "stream-recovery-complete")
                                assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                                peer.stop()
                            }
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 25000) fun blockedVideoCleanupKeepsAudioAndControlLiveUntilRetry() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        val creates = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                val first = creates.incrementAndGet() == 1L
                VideoPlayer(format, clock, failed, Decoder(rendered) {
                    if (first) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                }, generation)
            }).use { server ->
            try {
                server.start()
                Peer(server, 497).use { peer ->
                    peer.lane(2, 1).use { audio ->
                        peer.ready(2, 1)
                        peer.audio(audio)
                        peer.proof(2, 1, "stream-recovery-complete")
                        assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                        peer.lane(1, 1).use { video ->
                            peer.ready(1, 1)
                            peer.video(video, true)
                            peer.proof(1, 1, "stream-recovery-key")
                            peer.proof(1, 1, "stream-recovery-complete")
                            assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                            video.close()
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            peer.lane(1, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            presented.clear()
                            peer.audio(audio)
                            assertNotNull("audio did not continue presenting", presented.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            release.countDown()
                            assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                            peer.lane(1, 3).use { replacement ->
                                peer.ready(1, 3)
                                peer.video(replacement, true)
                                peer.proof(1, 3, "stream-recovery-key")
                                peer.proof(1, 3, "stream-recovery-complete")
                                peer.stop()
                            }
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 25000) fun blockedAudioCleanupKeepsVideoLiveAndDefersSessionRelease() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)
        val presented = LinkedBlockingQueue<Long>()
        val rendered = LinkedBlockingQueue<Long>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            acquireSession = { AutoCloseable { sessionClosed.countDown() } },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, {
                    AudibleOutput(presented) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                })
            }, videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(rendered), generation)
            }).use { server ->
            try {
                server.start()
                Peer(server, 498).use { peer ->
                    peer.lane(1, 1).use { video ->
                        peer.ready(1, 1)
                        peer.video(video, true)
                        peer.proof(1, 1, "stream-recovery-key")
                        peer.proof(1, 1, "stream-recovery-complete")
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        peer.lane(2, 1).use { audio ->
                            peer.ready(2, 1)
                            peer.audio(audio)
                            peer.proof(2, 1, "stream-recovery-complete")
                            assertNotNull(presented.poll(3, TimeUnit.SECONDS))
                            audio.close()
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            peer.lane(2, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            peer.video(video, false)
                            assertNotNull("video did not continue rendering", rendered.poll(3, TimeUnit.SECONDS))
                            peer.ping()
                            peer.stop()
                            assertEquals("session ownership must outlive blocked cleanup", 1L, sessionClosed.count)
                            release.countDown()
                            assertTrue(sessionClosed.await(4, TimeUnit.SECONDS))
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    private class Peer(server: ReceiverServer, private val session: Long) : AutoCloseable {
        private val control = Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 5000 }
        private val token: String
        init {
            send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                .put("versions", JSONArray().put(4)).put("name", "test")
                .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                .put("videoClockVersion", 1)
                .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
            assertEquals(Type.HELLO, next().type)
            val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
            ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                videoEnabled = true, audioEnabled = true)
            send(Message.json(Type.SESSION_REQUEST, request, session))
            token = next().json().getString("mediaToken")
        }
        fun lane(track: Int, incarnation: Int): Socket {
            val lane = Socket(InetAddress.getLoopbackAddress(), control.port).apply { soTimeout = 5000 }
            WireV4.write(lane.outputStream, Message.json(Type.HELLO, JSONObject().put("role", "media")
                .put("channel", if (track == 1) "video" else "audio").put("token", token)
                .put("incarnation", incarnation), session))
            assertEquals(Type.HELLO, WireV4.read(lane.inputStream).type)
            val config = if (track == 1) JSONObject().put("codec", "h264").put("width", 640)
                .put("height", 360).put("csd", JSONArray().put("AAAAAWdkACg="))
            else JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                .put("sampleFormat", "s16le").put("csd", JSONArray())
            config.put("incarnation", incarnation)
            WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, session, track, 1))
            return lane
        }
        fun ready(track: Int, incarnation: Int) {
            val ready = next()
            assertEquals(Type.STREAM_READY, ready.type)
            assertEquals(track, ready.track)
            assertEquals(incarnation, ready.json().getInt("incarnation"))
        }
        fun proof(track: Int, incarnation: Int, state: String) {
            val proof = next()
            assertEquals(state, proof.json().getString("state"))
            assertEquals(track, proof.json().getInt("track"))
            assertEquals(incarnation, proof.json().getInt("incarnation"))
        }
        fun video(lane: Socket, key: Boolean) = WireV4.write(lane.outputStream,
            Message(Type.VIDEO_FRAME, session = session, track = 1, generation = 1,
                ptsUs = System.nanoTime() / 1000, flags = if (key) 1 else 0,
                payload = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
        fun audio(lane: Socket) = WireV4.write(lane.outputStream,
            Message(Type.AUDIO_PACKET, session = session, track = 2, generation = 1,
                ptsUs = System.nanoTime() / 1000, payload = ByteArray(3840)))
        fun ping() {
            send(Message.json(Type.PING, JSONObject().put("nonce", 123), session))
            assertEquals(Type.PONG, next().type)
        }
        fun stop() {
            send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
            assertEquals(Type.SESSION_END, next().type)
        }
        private fun send(message: Message) = WireV4.write(control.outputStream, message)
        private fun next(): Message {
            while (true) {
                val message = WireV4.read(control.inputStream)
                if (message.type != Type.PING) return message
                send(Message.json(Type.PONG, JSONObject().put("nonce", message.json().getInt("nonce")), session))
            }
        }
        override fun close() = control.close()
    }

    private class AudibleOutput(private val presented: LinkedBlockingQueue<Long>,
                                private val onClose: () -> Unit = {}) : AudioOutput {
        private val frames = AtomicLong()
        private val reported = AtomicLong()
        override val underrunCount = 0
        override val playbackActive = true
        override fun play() {}
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            frames.addAndGet(count / 2L)
            return count
        }
        override fun timing(): AudioOutputTiming {
            val value = frames.get()
            if (value > reported.getAndSet(value)) presented.offer(value)
            return AudioOutputTiming(48000, 5760, value, value, value, 0,
                AudioClockSource.TIMESTAMP, qualifiedTimestampFrames = value)
        }
        override fun setSpeed(speed: Float) {}
        override fun close() = onClose()
    }

    private class Decoder(private val rendered: LinkedBlockingQueue<Long>,
                          private val onClose: () -> Unit = {}) : VideoDecoder {
        override val description = "v4 isolation test decoder"
        override val supportsRenderedStatistics = true
        private val outputs = LinkedBlockingQueue<VideoOutput>()
        private var listener: (Long, Long) -> Unit = { _, _ -> }
        private var pts = 0L
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { this.listener = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(1024)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            outputs.add(VideoOutput(0, ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { pts = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) {
                rendered.offer(pts)
                listener(pts, System.nanoTime())
            }
        }
        override fun close() = onClose()
    }
}
