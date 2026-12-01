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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ReceiverV4AvRuntimeTest {
    @Test(timeout = 20000) fun queuedAudioOnlyUiCallbackIsFencedByLaneRetirement() {
        val session = 495L
        val tickets = LinkedBlockingQueue<Triple<Long, Long, Long>>()
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val writes = LinkedBlockingQueue<Int>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            onAudioSubmittedForTests = { id, owner, epoch -> tickets.add(Triple(id, owner, epoch)) },
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(writes) })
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
                    .put("videoClockVersion", 1).put("audioOnlyVersion", 1)
                    .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                assertEquals(Type.HELLO, next().type)
                val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(audioQueueLimitMs = 250),
                    videoEnabled = false, audioEnabled = true)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                val token = next().json().getString("mediaToken")
                fun attach(incarnation: Int): Socket {
                    val lane = Socket(InetAddress.getLoopbackAddress(), server.listeningPort)
                    lane.soTimeout = 5000
                    WireV4.write(lane.outputStream, Message.json(Type.HELLO, JSONObject()
                        .put("role", "media").put("channel", "audio").put("token", token)
                        .put("incarnation", incarnation), session))
                    assertEquals(Type.HELLO, WireV4.read(lane.inputStream).type)
                    WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                        .put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                        .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", incarnation),
                        session, 2, 1))
                    assertEquals(Type.STREAM_READY, next().type)
                    WireV4.write(lane.outputStream, Message(Type.AUDIO_PACKET, session = session,
                        track = 2, generation = 1, ptsUs = System.nanoTime() / 1000, payload = ByteArray(3840)))
                    assertEquals("stream-recovery-complete", next().json().getString("state"))
                    return lane
                }
                attach(1).use { first ->
                    val ticket = checkNotNull(tickets.poll(3, TimeUnit.SECONDS))
                    assertTrue(server.audioSubmissionCurrent(ticket.first, ticket.second, ticket.third))
                    first.close()
                    assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                    assertFalse(server.audioSubmissionCurrent(ticket.first, ticket.second, ticket.third))
                    attach(2).use {
                        val replacement = checkNotNull(tickets.poll(3, TimeUnit.SECONDS))
                        assertNotEquals(ticket.third, replacement.third)
                        assertFalse(server.audioSubmissionCurrent(ticket.first, ticket.second, ticket.third))
                        assertTrue(server.audioSubmissionCurrent(replacement.first, replacement.second, replacement.third))
                        send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                        assertEquals(Type.SESSION_END, next().type)
                    }
                }
            }
        }
    }

    @Test(timeout = 25000) fun expiredAudioConstructorDoesNotStopVideoAndCanRetry() {
        val session = 494L
        val time = AtomicLong(1000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val rendered = LinkedBlockingQueue<Long>()
        val writes = LinkedBlockingQueue<Int>()
        val creates = AtomicLong()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                timeMilliseconds = { time.get() },
                v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
                videoFactory = { format, clock, failed, generation ->
                    VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation)
                }, audioFactory = { format, clock, failed ->
                    if (creates.incrementAndGet() == 1L) {
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    testAudioPlayer(format, clock, failed, { AudibleOutput(writes) })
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
                    val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250,
                        audioQueueLimitMs = 250), videoEnabled = true, audioEnabled = true)
                    send(Message.json(Type.SESSION_REQUEST, request, session))
                    val token = next().json().getString("mediaToken")
                    fun attach(track: Int, incarnation: Int): Socket {
                        val lane = Socket(InetAddress.getLoopbackAddress(), server.listeningPort)
                        lane.soTimeout = 5000
                        WireV4.write(lane.outputStream, Message.json(Type.HELLO, JSONObject()
                            .put("role", "media").put("channel", if (track == 1) "video" else "audio")
                            .put("token", token).put("incarnation", incarnation), session))
                        assertEquals(Type.HELLO, WireV4.read(lane.inputStream).type)
                        val config = if (track == 1) JSONObject().put("codec", "h264")
                            .put("width", 640).put("height", 360).put("csd", JSONArray().put("AAAAAWdkACg="))
                        else JSONObject().put("codec", "raw").put("sampleRate", 48000)
                            .put("channels", 2).put("sampleFormat", "s16le").put("csd", JSONArray())
                        config.put("incarnation", incarnation)
                        WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, session, track, 1))
                        return lane
                    }
                    fun frame(lane: Socket, key: Boolean): Long {
                        val pts = System.nanoTime() / 1000
                        WireV4.write(lane.outputStream, Message(Type.VIDEO_FRAME, session = session,
                            track = 1, generation = 1, ptsUs = pts, flags = if (key) 1 else 0,
                            payload = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                        return pts
                    }
                    attach(1, 1).use { video ->
                        assertEquals(Type.STREAM_READY, next().type)
                        frame(video, true)
                        assertEquals("stream-recovery-key", next().json().getString("state"))
                        assertEquals("stream-recovery-complete", next().json().getString("state"))
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        attach(2, 1).use { stalled ->
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            time.addAndGet(11_000)
                            assertEquals(-1, stalled.inputStream.read())
                            rendered.clear()
                            val nextPts = frame(video, false)
                            assertEquals(nextPts, rendered.poll(3, TimeUnit.SECONDS))
                            attach(2, 2).use { retry -> assertEquals(-1, retry.inputStream.read()) }
                            release.countDown()
                            assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                            attach(2, 3).use { audio ->
                                val ready = next()
                                assertEquals(Type.STREAM_READY, ready.type)
                                assertEquals(3, ready.json().getInt("incarnation"))
                                WireV4.write(audio.outputStream, Message(Type.AUDIO_PACKET, session = session,
                                    track = 2, generation = 1, ptsUs = System.nanoTime() / 1000,
                                    payload = ByteArray(3840)))
                                val completion = next()
                                assertEquals("stream-recovery-complete", completion.json().getString("state"))
                                assertEquals(3, completion.json().getInt("incarnation"))
                                assertNotNull(writes.poll(3, TimeUnit.SECONDS))
                                send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                                assertEquals(Type.SESSION_END, next().type)
                            }
                        }
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 25000) fun eachTrackRecoversWithoutStoppingTheOther() {
        val session = 493L
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val rendered = LinkedBlockingQueue<Long>()
        val audioWrites = LinkedBlockingQueue<Int>()
        val audioCreates = AtomicLong()
        val videoCreates = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            videoFactory = { format, clock, failed, generation ->
                videoCreates.incrementAndGet()
                VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation)
            }, audioFactory = { format, clock, failed ->
                audioCreates.incrementAndGet()
                testAudioPlayer(format, clock, failed, { AudibleOutput(audioWrites) })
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
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250,
                    audioQueueLimitMs = 250), videoEnabled = true, audioEnabled = true)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                val token = next().json().getString("mediaToken")
                fun attach(track: Int, incarnation: Int, cutoff: Long? = null): Socket {
                    val lane = Socket(InetAddress.getLoopbackAddress(), server.listeningPort)
                    lane.soTimeout = 5000
                    try {
                        WireV4.write(lane.outputStream, Message.json(Type.HELLO, JSONObject()
                            .put("role", "media").put("channel", if (track == 1) "video" else "audio")
                            .put("token", token).put("incarnation", incarnation), session))
                        assertEquals(Type.HELLO, WireV4.read(lane.inputStream).type)
                        val config = if (track == 1) JSONObject().put("codec", "h264")
                            .put("width", 640).put("height", 360).put("csd", JSONArray().put("AAAAAWdkACg="))
                        else JSONObject().put("codec", "raw").put("sampleRate", 48000)
                            .put("channels", 2).put("sampleFormat", "s16le").put("csd", JSONArray())
                        config.put("incarnation", incarnation)
                        if (cutoff != null) config.put("recoveryPtsUs", cutoff.toString())
                        WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, session, track, 1))
                        val ready = next()
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(track, ready.track)
                        assertEquals(incarnation, ready.json().getInt("incarnation"))
                        return lane
                    } catch (error: Throwable) {
                        lane.close()
                        throw error
                    }
                }
                fun video(lane: Socket, key: Boolean): Long {
                    val pts = System.nanoTime() / 1000
                    WireV4.write(lane.outputStream, Message(Type.VIDEO_FRAME, session = session,
                        track = 1, generation = 1, ptsUs = pts, flags = if (key) 1 else 0,
                        payload = byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                    return pts
                }
                fun audio(lane: Socket, pts: Long = System.nanoTime() / 1000) {
                    WireV4.write(lane.outputStream, Message(Type.AUDIO_PACKET, session = session,
                        track = 2, generation = 1, ptsUs = pts, payload = ByteArray(3840)))
                }
                fun proof(track: Int, incarnation: Int, state: String) {
                    val result = next()
                    assertEquals(Type.STATUS, result.type)
                    assertEquals(state, result.json().getString("state"))
                    assertEquals(track, result.json().getInt("track"))
                    assertEquals(incarnation, result.json().getInt("incarnation"))
                }
                var videoLane: Socket? = null
                var audioLane: Socket? = null
                try {
                    videoLane = attach(1, 1)
                    video(videoLane, true)
                    proof(1, 1, "stream-recovery-key")
                    proof(1, 1, "stream-recovery-complete")
                    assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                    audioLane = attach(2, 1)
                    audio(audioLane)
                    proof(2, 1, "stream-recovery-complete")
                    assertNotNull(audioWrites.poll(3, TimeUnit.SECONDS))

                    WireV4.write(audioLane.outputStream, Message(Type.AUDIO_PACKET, session = session,
                        track = 2, generation = 2, ptsUs = System.nanoTime() / 1000, payload = ByteArray(4)))
                    assertEquals(-1, audioLane.inputStream.read())
                    assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                    rendered.clear()
                    val videoPts = video(videoLane, false)
                    assertEquals(videoPts, rendered.poll(3, TimeUnit.SECONDS))
                    assertEquals(1L, videoCreates.get())

                    val cutoff = System.nanoTime() / 1000
                    audioLane = attach(2, 2, cutoff)
                    audio(audioLane, cutoff + 20_000)
                    proof(2, 2, "stream-recovery-complete")
                    assertEquals(2L, audioCreates.get())

                    videoLane.close()
                    assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                    audioWrites.clear()
                    audio(audioLane, maxOf(cutoff + 40_000, System.nanoTime() / 1000))
                    assertNotNull(audioWrites.poll(3, TimeUnit.SECONDS))
                    assertEquals(2L, audioCreates.get())

                    videoLane = attach(1, 2)
                    video(videoLane, true)
                    proof(1, 2, "stream-recovery-key")
                    proof(1, 2, "stream-recovery-complete")
                    assertEquals(2L, videoCreates.get())
                    send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                    assertEquals(Type.SESSION_END, next().type)
                } finally {
                    videoLane?.close()
                    audioLane?.close()
                }
            }
        }
    }

    private class AudibleOutput(private val writes: LinkedBlockingQueue<Int>) : AudioOutput {
        private val frames = AtomicLong()
        override val underrunCount = 0
        override val playbackActive = true
        override fun play() {}
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            frames.addAndGet(count / 2L)
            writes.offer(count)
            return count
        }
        override fun timing(): AudioOutputTiming {
            val current = frames.get()
            return AudioOutputTiming(48000, 5760, current, current, current, 0,
                AudioClockSource.TIMESTAMP, qualifiedTimestampFrames = current)
        }
        override fun setSpeed(speed: Float) {}
        override fun close() {}
    }

    private class RenderDecoder(private val rendered: LinkedBlockingQueue<Long>) : VideoDecoder {
        override val description = "v4 A/V test decoder"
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
                rendered.add(pts)
                listener(pts, System.nanoTime())
            }
        }
        override fun close() {}
    }
}
