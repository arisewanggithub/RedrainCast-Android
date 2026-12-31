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
import java.util.concurrent.atomic.AtomicReference

class ReceiverV4AvRuntimeTest {
    @Test(timeout = 20000) fun initialRawWrittenCompletionDoesNotClearDeliveredPressureRequest() =
        initialRawWrittenCompletionDoesNotClearDeliveredPressureRequest(2, 3)

    @Test(timeout = 20000) fun recoveryAttributionSurvivesSkippedIncarnationsUntilLaterReplacement() =
        initialRawWrittenCompletionDoesNotClearDeliveredPressureRequest(4, 6)

    private fun initialRawWrittenCompletionDoesNotClearDeliveredPressureRequest(
        firstReplacement: Int, laterReplacement: Int) {
        val session = 500L
        val audioOwner = AtomicReference<AudioPlayer>()
        val writes = LinkedBlockingQueue<Int>()
        val completeOnSocket = CountDownLatch(1)
        val returnWrite = CountDownLatch(1)
        val published = CountDownLatch(1)
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val completionClock = ThreadLocal<Int>()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                supportsPlaybackStatistics = true,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
                timeMilliseconds = {
                    when (completionClock.get()) {
                        1 -> completionClock.set(2)
                        2 -> {
                            completionClock.remove()
                            published.countDown()
                        }
                    }
                    1000L
                },
                v4ControlWriteForTests = { socket, message ->
                    WireV4.write(socket.outputStream, message)
                    if (message.type == Type.STATUS &&
                        message.json().optString("state") == StreamRecoveryProtocol.COMPLETE &&
                        message.json().optInt("track") == 2) {
                        completeOnSocket.countDown()
                        check(returnWrite.await(3, TimeUnit.SECONDS))
                        completionClock.set(1)
                    }
                },
                audioFactory = { format, clock, failed ->
                    testAudioPlayer(format, clock, failed, { AudibleOutput(writes) }).also(audioOwner::set)
                }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    fun send(message: Message) = WireV4.write(control.outputStream, message)
                    fun next() = V4Fixtures.readControl(control)
                    send(Message.json(Type.HELLO, V4Fixtures.hello("sender", "test").put("audioOnlyVersion", 1)))
                    assertEquals(Type.HELLO, next().type)
                    val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(
                        playbackStats = true, audioQueueLimitMs = 250),
                        videoEnabled = false, audioEnabled = true)
                    send(Message.json(Type.SESSION_REQUEST, request, session))
                    val accepted = next()
                    assertEquals("SESSION_ACCEPT required before testing owner races: ${accepted.json()}",
                        Type.SESSION_ACCEPT, accepted.type)
                    val token = accepted.json().getString("mediaToken")
                    Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { audio ->
                        audio.soTimeout = 5000
                        WireV4.write(audio.outputStream, Message.json(Type.HELLO, JSONObject()
                            .put("role", "media").put("channel", "audio").put("token", token)
                            .put("incarnation", 1), session))
                        assertEquals(Type.HELLO, WireV4.read(audio.inputStream).type)
                        WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                            .put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", 1),
                            session, 2, 1))
                        assertEquals(Type.STREAM_READY, next().type)
                        server.showPlaybackStatistics(true)
                        val owner = (ReceiverServer::class.java.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get()!!
                        val registry = owner.javaClass.getDeclaredField("v4Lanes")
                            .apply { isAccessible = true }.get(owner) as ReceiverV4Lanes
                        val slots = ReceiverV4Lanes::class.java.getDeclaredField("slots")
                            .apply { isAccessible = true }.get(registry) as Array<*>
                        val slot = checkNotNull(slots[1])
                        val lock = checkNotNull(slot.javaClass.getDeclaredField("lock")
                            .apply { isAccessible = true }.get(slot))
                        val current = slot.javaClass.getDeclaredField("current").apply { isAccessible = true }
                        val state = current.get(slot)!!
                        val lease = state.javaClass.getDeclaredField("lease")
                            .apply { isAccessible = true }.get(state) as ReceiverV4Lanes.Lease
                        val worker = checkNotNull(audioOwner.get())
                        assertTrue(registry.current(lease, 1, worker))
                        WireV4.write(audio.outputStream, Message(Type.AUDIO_PACKET, session, 2, 1,
                            System.nanoTime() / 1000, 0, ByteArray(3840)))
                        assertTrue(completeOnSocket.await(3, TimeUnit.SECONDS))
                        assertNotNull("COMPLETE requires genuine positive PCM output", writes.poll(3, TimeUnit.SECONDS))
                        synchronized(lock) {
                            returnWrite.countDown()
                            assertTrue(published.await(3, TimeUnit.SECONDS))
                            val writtenState = current.get(slot)!!
                            val gate = writtenState.javaClass.getDeclaredField("audioWrite")
                                .apply { isAccessible = true }.get(writtenState) as AtomicReference<*>
                            assertTrue("Hold only settlement, not successful writer publication",
                                gate.get() is ReceiverV4Lanes.AudioWriteState.Written)
                            assertTrue(registry.current(lease, 1, worker))
                            // Exercise the production callback installed for this exact live worker.
                            worker.onRecoveryPressure(QueuePressure(2, QueueLimit.BYTES,
                                1, 512 * 1024, 2, 516 * 1024L, 0, 256, 512 * 1024, 250_000,
                                encodedBytes = 3840, retainedDecodedBytes = 524_288,
                                reservationPressure = true))
                            assertEquals(1000L, slot.javaClass.getDeclaredField("unresolvedAt")
                                .apply { isAccessible = true }.get(slot))
                        }
                        val complete = next()
                        assertEquals(StreamRecoveryProtocol.COMPLETE, complete.json().getString("state"))
                        val delivered = next()
                        assertEquals(StreamRecoveryProtocol.REQUEST, delivered.json().getString("state"))
                        assertEquals(2, delivered.json().getInt("track"))
                        assertEquals(1, delivered.json().getInt("generation"))
                        assertEquals(lease.identity.incarnation, delivered.json().getInt("incarnation"))
                        assertEquals(StreamRecoveryProtocol.RecoveryCause.RETAINED_RESERVATION_BYTES.code,
                            delivered.json().getInt("recoveryCause"))
                        assertEquals(524_288, delivered.json().getJSONObject("recoveryDetail")
                            .getInt("retainedDecodedBytes"))
                        fun sample() = owner.javaClass.getDeclaredMethod("sampleStatistics", Long::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(owner, 2000L)
                        sample()
                        assertEquals(AudioRecoveryStatistics("receiver", "retained_reservation_bytes"),
                            checkNotNull(server.playbackStatistics).input.audioRecovery)
                        assertTrue(registry.current(lease, 1, worker))
                        synchronized(lock) {
                            assertEquals("Initial COMPLETE settlement must preserve the later delivered REQUEST",
                                1000L, slot.javaClass.getDeclaredField("unresolvedAt")
                                    .apply { isAccessible = true }.get(slot))
                        }
                        fun replacement(incarnation: Int, previous: Int): Socket {
                            val replacement = Socket(InetAddress.getLoopbackAddress(), server.listeningPort)
                            replacement.soTimeout = 5000
                            WireV4.write(replacement.outputStream, Message.json(Type.HELLO, JSONObject()
                                .put("role", "media").put("channel", "audio").put("token", token)
                                .put("incarnation", incarnation), session))
                            assertEquals(Type.HELLO, WireV4.read(replacement.inputStream).type)
                            assertEquals(2 to previous, retired.poll(3, TimeUnit.SECONDS))
                            WireV4.write(replacement.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                                .put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", incarnation),
                                session, 2, 1))
                            assertEquals(Type.STREAM_READY, next().type)
                            return replacement
                        }
                        replacement(firstReplacement, 1).use {
                            sample()
                            assertEquals(AudioRecoveryStatistics("receiver", "retained_reservation_bytes"),
                                checkNotNull(server.playbackStatistics).input.audioRecovery)
                            replacement(laterReplacement, firstReplacement).use {
                                sample()
                                assertNull("A later sender replacement has no receiver-request attribution",
                                    checkNotNull(server.playbackStatistics).input.audioRecovery)
                            }
                        }
                        send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                        assertEquals(Type.SESSION_END, next().type)
                    }
                }
            }
        } finally { returnWrite.countDown() }
    }

    @Test(timeout = 20000) fun aacNativeConstructionFailureWithSuccessfulCleanupRetiresOnlyAudio() {
        aacNativeConstructionFailure(cleanupFails = false)
    }

    @Test(timeout = 20000) fun aacNativeConstructionCleanupFailureRemainsSessionFatal() {
        aacNativeConstructionFailure(cleanupFails = true)
    }

    @Test(timeout = 20000) fun unrelatedAacPlayerFactoryStateFailureRemainsSessionFatal() {
        aacNativeConstructionFailure(cleanupFails = false, boundary = "factory")
    }

    @Test(timeout = 20000) fun unrelatedAacOutputFactoryStateFailureRemainsSessionFatal() {
        aacNativeConstructionFailure(cleanupFails = false, boundary = "output")
    }

    @Test(timeout = 20000) fun unrelatedAacResamplerFactoryStateFailureRemainsSessionFatal() {
        aacNativeConstructionFailure(cleanupFails = false, boundary = "resampler")
    }

    @Test(timeout = 20000) fun aacDecoderConstructionCleanupFailureRemainsSessionFatal() {
        aacNativeConstructionFailure(cleanupFails = false, boundary = "codecCleanup")
    }

    @Test(timeout = 20000) fun aacPlaybackConstructionCleanupFailureRemainsSessionFatal() {
        aacNativeConstructionFailure(cleanupFails = true, boundary = "playback")
        aacNativeConstructionFailure(cleanupFails = false, boundary = "factoryPlayback")
    }

    private fun aacNativeConstructionFailure(cleanupFails: Boolean, boundary: String = "codec") {
        val terminal = cleanupFails || boundary != "codec"
        val session = 499L
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val rendered = LinkedBlockingQueue<Long>()
        val writes = LinkedBlockingQueue<Int>()
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val resamplerCloses = java.util.concurrent.atomic.AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation)
            }, audioFactory = { format, clock, failed ->
                if (boundary == "factory") throw IllegalStateException("Unrelated player factory failure")
                if (boundary == "factoryPlayback") throw PlaybackException("Injected player factory failure")
                    .also { it.addSuppressed(IllegalStateException("Injected factory cleanup failure")) }
                testAudioPlayer(format, clock, failed, {
                    if (boundary == "output") throw IllegalStateException("Unrelated output factory failure")
                    object : AudioOutput by AudibleOutput(writes) {
                        override fun close() {
                            closes.incrementAndGet()
                            if (cleanupFails) throw IllegalStateException("Injected native output cleanup failure")
                        }
                    }
                }, resamplerFactory = { _, channels ->
                    if (boundary == "resampler") throw IllegalStateException("Unrelated resampler factory failure")
                    object : PcmResampler by IdentityPcmResampler(channels) {
                        override fun close() { resamplerCloses.incrementAndGet() }
                    }
                }, aacFactory = {
                    // Same native-construction exception family as MediaCodec.CodecException,
                    // without loading a host Android codec or pretending decoding succeeded.
                    if (boundary == "playback") throw PlaybackException("Injected AAC decoder unavailable")
                    if (boundary == "codecCleanup") throw IllegalStateException("Injected AAC configure failure")
                        .also { it.addSuppressed(IllegalStateException("Injected codec release failure")) }
                    throw IllegalStateException("Injected AAC native decoder construction failure")
                })
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                fun send(message: Message) = WireV4.write(control.outputStream, message)
                fun next() = V4Fixtures.readControl(control)
                send(Message.json(Type.HELLO, V4Fixtures.hello("sender", "test")))
                assertEquals(Type.HELLO, next().type)
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"aac","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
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
                    return lane
                }
                attach(1, 1).use { video ->
                    WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                        .put("codec", "h264").put("width", 640).put("height", 360)
                        .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, 1))
                    assertEquals(Type.STREAM_READY, next().type)
                    fun frame(key: Boolean): Long {
                        val pts = System.nanoTime() / 1000
                        WireV4.write(video.outputStream, Message(Type.VIDEO_FRAME, session, 1, 1, pts,
                            if (key) 1 else 0, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                        return pts
                    }
                    frame(true)
                    assertEquals(StreamRecoveryProtocol.KEY, next().json().getString("state"))
                    assertEquals(StreamRecoveryProtocol.COMPLETE, next().json().getString("state"))
                    assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                    for (incarnation in 1..if (terminal) 1 else 2) {
                        attach(2, incarnation).use { audio ->
                            WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG,
                                dev.screencopy.sender.CodecConfig.audio("aac", byteArrayOf(0x11, 0x90.toByte()))
                                    .put("incarnation", incarnation).put("audioRecovery", AudioRecoveryCommit.MODE),
                                session, 2, 1))
                            assertEquals(-1, audio.inputStream.read())
                            assertEquals(2 to incarnation, retired.poll(3, TimeUnit.SECONDS))
                            assertEquals(if (boundary in setOf("factory", "factoryPlayback", "output")) 0
                                else incarnation, closes.get())
                            assertEquals(if (boundary in setOf("factory", "factoryPlayback", "output", "resampler")) 0
                                else incarnation, resamplerCloses.get())
                            assertTrue("Failed native construction cannot submit PCM", writes.isEmpty())
                            if (terminal) {
                                val error = next()
                                assertEquals(Type.ERROR, error.type)
                                assertTrue("Unrelated failures and failed cleanup must never become retryable",
                                    error.json().getBoolean("fatal"))
                            } else {
                                rendered.clear()
                                assertEquals(frame(false), rendered.poll(3, TimeUnit.SECONDS))
                                send(Message.json(Type.PING, JSONObject().put("nonce", incarnation), session))
                                assertEquals("No audio READY/COMPLETE or fatal ERROR may precede PONG",
                                    Type.PONG, next().type)
                            }
                        }
                    }
                    if (!terminal) {
                        send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                        assertEquals(Type.SESSION_END, next().type)
                    }
                }
            }
        }
    }

    @Test(timeout = 20000) fun compressedConstructorFinishingAtDeadlineFailsOnlyAudio() {
        compressedConstructorCompletion(expired = true, replaced = false)
    }

    @Test(timeout = 20000) fun healthyCompressedConstructorStillCommitsAndProvesOutput() {
        compressedConstructorCompletion(expired = false, replaced = false)
    }

    @Test(timeout = 20000) fun staleCompressedConstructorCannotDisableFreshAudioLane() {
        compressedConstructorCompletion(expired = true, replaced = true)
    }

    private fun compressedConstructorCompletion(expired: Boolean, replaced: Boolean) {
        val session = 498L
        val constructorThread = AtomicReference<Thread?>()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val creates = AtomicLong()
        val closes = LinkedBlockingQueue<Int>()
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val rendered = LinkedBlockingQueue<Long>()
        val writes = LinkedBlockingQueue<Int>()
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                // Maintenance has not been scheduled since CONFIG; only the completing constructor
                // observes the advanced time. No wall-clock race decides who detects expiry first.
                timeMilliseconds = {
                    if (Thread.currentThread() === constructorThread.get())
                        if (expired) 11_000L else 2_000L
                    else 1_000L
                },
                v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
                videoFactory = { format, clock, failed, generation ->
                    VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation)
                }, audioFactory = { format, clock, failed ->
                    val index = creates.incrementAndGet().toInt()
                    val player = testAudioPlayer(format, clock, failed, { AudibleOutput(writes) },
                        opusFactory = { object : OpusPacketDecoder {
                            override fun decode(packet: ByteArray) = ShortArray(1920)
                            override fun close() { closes.add(index) }
                        } })
                    if (index == 1) {
                        entered.countDown()
                        if (replaced) check(release.await(5, TimeUnit.SECONDS))
                        constructorThread.set(Thread.currentThread())
                    }
                    player
                }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    fun send(message: Message) = WireV4.write(control.outputStream, message)
                    fun next() = V4Fixtures.readControl(control)
                    send(Message.json(Type.HELLO, V4Fixtures.hello("sender", "test")))
                    assertEquals(Type.HELLO, next().type)
                    val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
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
                        return lane
                    }
                    fun configureAudio(lane: Socket, incarnation: Int) {
                        val head = "OpusHead".toByteArray() +
                            byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
                        WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG,
                            dev.screencopy.sender.CodecConfig.audio("opus", head)
                                .put("incarnation", incarnation).put("audioRecovery", AudioRecoveryCommit.MODE),
                            session, 2, 1))
                    }
                    fun commitAndProve(lane: Socket, incarnation: Int) {
                        val ready = next()
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(incarnation, ready.json().getInt("incarnation"))
                        val cutoff = System.nanoTime() / 1000 + 100_000
                        send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                            .put("incarnation", incarnation).put("readyNonce", ready.json().getString("readyNonce"))
                            .put("recoveryPtsUs", cutoff.toString()).put("bootstrap", "midstream"), session, 2, 1))
                        repeat(8) { index ->
                            WireV4.write(lane.outputStream, Message(Type.AUDIO_PACKET, session, 2, 1,
                                cutoff + index * 20_000L, 0, byteArrayOf(0xf8.toByte(), 1, 2)))
                        }
                        val complete = next()
                        assertEquals(StreamRecoveryProtocol.COMPLETE, complete.json().getString("state"))
                        assertEquals(incarnation, complete.json().getInt("incarnation"))
                        assertEquals(ready.json().getString("readyNonce"), complete.json().getString("readyNonce"))
                        assertNotNull(writes.poll(3, TimeUnit.SECONDS))
                    }
                    attach(1, 1).use { video ->
                        WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                            .put("codec", "h264").put("width", 640).put("height", 360)
                            .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, 1))
                        assertEquals(Type.STREAM_READY, next().type)
                        fun frame(key: Boolean): Long {
                            val pts = System.nanoTime() / 1000
                            WireV4.write(video.outputStream, Message(Type.VIDEO_FRAME, session, 1, 1, pts,
                                if (key) 1 else 0, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                            return pts
                        }
                        frame(true)
                        assertEquals(StreamRecoveryProtocol.KEY, next().json().getString("state"))
                        assertEquals(StreamRecoveryProtocol.COMPLETE, next().json().getString("state"))
                        assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                        attach(2, 1).use { audio ->
                            configureAudio(audio, 1)
                            assertTrue(entered.await(3, TimeUnit.SECONDS))
                            if (replaced) {
                                attach(2, 2).use { fresh ->
                                    release.countDown()
                                    assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                                    assertEquals(1, closes.poll(3, TimeUnit.SECONDS))
                                    configureAudio(fresh, 2)
                                    commitAndProve(fresh, 2)
                                }
                            } else if (expired) {
                                val error = next()
                                assertEquals("Constructor expiry must be track-scoped, not session-fatal",
                                    false, error.json().getBoolean("fatal"))
                                assertEquals("TIMEOUT", AudioTrackFailure.parse(error).code)
                                assertEquals(1, error.json().getInt("incarnation"))
                                assertEquals(-1, audio.inputStream.read())
                                assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                                assertEquals(1, closes.poll(3, TimeUnit.SECONDS))
                                assertTrue("Expired construction cannot submit audio", writes.isEmpty())
                                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { rejected ->
                                    rejected.soTimeout = 5000
                                    WireV4.write(rejected.outputStream, Message.json(Type.HELLO, JSONObject()
                                        .put("role", "media").put("channel", "audio").put("token", token)
                                        .put("incarnation", 2), session))
                                    assertEquals("TIMEOUT", WireV4.read(rejected.inputStream).json().getString("code"))
                                }
                            } else commitAndProve(audio, 1)
                            rendered.clear()
                            assertEquals(frame(false), rendered.poll(3, TimeUnit.SECONDS))
                            send(Message.json(Type.PING, JSONObject().put("nonce", 903), session))
                            assertEquals(Type.PONG, next().type)
                            send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                            assertEquals(Type.SESSION_END, next().type)
                        }
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 20000) fun retiredAudioCommitWithoutCurrentLeasePreservesVideoAndControl() {
        retiredAudioCommit(replacement = false)
    }

    @Test(timeout = 20000) fun retiredAudioCommitCannotMutateReplacementLease() {
        retiredAudioCommit(replacement = true)
    }

    @Test(timeout = 30000) fun retiredAudioCommitStillRejectsMalformedUnknownAndFutureAttempts() {
        for (invalid in listOf("malformed", "unknown", "future", "wrongNonce"))
            retiredAudioCommit(replacement = false, invalid = invalid)
    }

    private fun retiredAudioCommit(replacement: Boolean, invalid: String? = null) {
        val session = 497L
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val rendered = LinkedBlockingQueue<Long>()
        val writes = LinkedBlockingQueue<Int>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation)
            }, audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(writes) },
                    opusFactory = { object : OpusPacketDecoder {
                        override fun decode(packet: ByteArray) = ShortArray(1920)
                        override fun close() {}
                    } })
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                fun send(message: Message) = WireV4.write(control.outputStream, message)
                fun next() = V4Fixtures.readControl(control)
                send(Message.json(Type.HELLO, V4Fixtures.hello("sender", "test")))
                assertEquals(Type.HELLO, next().type)
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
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
                    return lane
                }
                fun configureAudio(lane: Socket, incarnation: Int): Message {
                    val head = "OpusHead".toByteArray() +
                        byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
                    val config = dev.screencopy.sender.CodecConfig.audio("opus", head)
                        .put("incarnation", incarnation).put("audioRecovery", AudioRecoveryCommit.MODE)
                    WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, session, 2, 1))
                    return next().also { assertEquals(Type.STREAM_READY, it.type) }
                }
                attach(1, 1).use { video ->
                    WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                        .put("codec", "h264").put("width", 640).put("height", 360)
                        .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, 1))
                    assertEquals(Type.STREAM_READY, next().type)
                    fun frame(key: Boolean): Long {
                        val pts = System.nanoTime() / 1000
                        WireV4.write(video.outputStream, Message(Type.VIDEO_FRAME, session, 1, 1, pts,
                            if (key) 1 else 0, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                        return pts
                    }
                    frame(true)
                    assertEquals(StreamRecoveryProtocol.KEY, next().json().getString("state"))
                    assertEquals(StreamRecoveryProtocol.COMPLETE, next().json().getString("state"))
                    assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                    val ready = attach(2, 1).use { audio -> configureAudio(audio, 1) }
                    assertEquals("Audio must be fully retired before control reads COMMIT",
                        2 to 1, retired.poll(3, TimeUnit.SECONDS))
                    val retry = if (replacement) attach(2, 3) else null
                    try {
                        val freshReady = retry?.let { configureAudio(it, 3) }
                        val cutoff = System.nanoTime() / 1000 + 100_000
                        val body = JSONObject().put("incarnation", if (invalid == "unknown") 99 else 1)
                            .put("readyNonce", if (invalid == "wrongNonce") "0".repeat(32)
                                .let { if (it == ready.json().getString("readyNonce")) "1".repeat(32) else it }
                                else ready.json().getString("readyNonce"))
                            .put("recoveryPtsUs", cutoff.toString()).put("bootstrap", "initial")
                        val message = Message.json(Type.AUDIO_RECOVERY_COMMIT, body, session, 2,
                            if (invalid == "future") 2 else 1)
                        if (invalid == "malformed") {
                            val encoded = java.io.ByteArrayOutputStream()
                            WireV4.write(encoded, message)
                            val bytes = encoded.toByteArray()
                            val malformed = body.toString().replace("\"initial\"", "\"unknown\"").toByteArray()
                            assertEquals(message.payload.size, malformed.size)
                            malformed.copyInto(bytes, bytes.size - message.payload.size)
                            control.outputStream.write(bytes)
                            control.outputStream.flush()
                        } else send(message)
                        if (invalid != null) {
                            val error = next()
                            assertEquals(Type.ERROR, error.type)
                            assertEquals("PROTOCOL", error.json().getString("code"))
                            assertTrue(error.json().getBoolean("fatal"))
                            return
                        }
                        if (replacement) {
                            send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject(body.toString())
                                .put("incarnation", 2), session, 2, 1))
                        }
                        send(Message.json(Type.PING, JSONObject().put("nonce", 902), session))
                        assertEquals(Type.PONG, next().type)
                        rendered.clear()
                        assertEquals(frame(false), rendered.poll(3, TimeUnit.SECONDS))
                        assertTrue("Retired COMMIT cannot release audio output", writes.isEmpty())
                        if (retry != null) {
                            send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                                .put("incarnation", 3).put("readyNonce", checkNotNull(freshReady).json()
                                    .getString("readyNonce")).put("recoveryPtsUs", cutoff.toString())
                                .put("bootstrap", "midstream"), session, 2, 1))
                            repeat(8) { index ->
                                WireV4.write(retry.outputStream, Message(Type.AUDIO_PACKET, session, 2, 1,
                                    cutoff + index * 20_000L, 0, byteArrayOf(0xf8.toByte(), 1, 2)))
                            }
                            val complete = next()
                            assertEquals(StreamRecoveryProtocol.COMPLETE, complete.json().getString("state"))
                            assertEquals(3, complete.json().getInt("incarnation"))
                            assertEquals(checkNotNull(freshReady).json().getString("readyNonce"),
                                complete.json().getString("readyNonce"))
                        }
                        send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                        assertEquals(Type.SESSION_END, next().type)
                    } finally { retry?.close() }
                }
            }
        }
    }

    @Test(timeout = 25000) fun deferredOpusTimeoutFailsOnlyAudioWithoutFalseProofOrEchoAndVideoControlContinue() {
        val session = 496L
        val retired = LinkedBlockingQueue<Pair<Int, Int>>()
        val rendered = LinkedBlockingQueue<Long>()
        val skips = LinkedBlockingQueue<Int>()
        val writes = LinkedBlockingQueue<Int>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation)
            }, audioFactory = { format, clock, failed ->
                skips.add(format.preSkip)
                testAudioPlayer(format, clock, failed, { AudibleOutput(writes) },
                    opusFactory = { object : OpusPacketDecoder {
                        override fun decode(packet: ByteArray) = ShortArray(1920)
                        override fun close() {}
                    } })
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 15000
                fun send(message: Message) = WireV4.write(control.outputStream, message)
                fun next() = V4Fixtures.readControl(control)
                send(Message.json(Type.HELLO, V4Fixtures.hello("sender", "test")))
                assertEquals(AudioRecoveryCommit.REVISION, next().json().getInt("audioRecoveryCommitRevision"))
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250,
                    audioQueueLimitMs = 250), videoEnabled = true, audioEnabled = true)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                val token = next().json().getString("mediaToken")
                fun attach(track: Int, incarnation: Int): Socket {
                    val socket = Socket(InetAddress.getLoopbackAddress(), server.listeningPort)
                    socket.soTimeout = 5000
                    WireV4.write(socket.outputStream, Message.json(Type.HELLO, JSONObject()
                        .put("role", "media").put("channel", if (track == 1) "video" else "audio")
                        .put("token", token).put("incarnation", incarnation), session))
                    return socket
                }
                attach(1, 1).use { video ->
                    assertEquals(Type.HELLO, WireV4.read(video.inputStream).type)
                    WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                        .put("codec", "h264").put("width", 640).put("height", 360)
                        .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, 1))
                    assertEquals(Type.STREAM_READY, next().type)
                    fun frame(key: Boolean): Long {
                        val pts = System.nanoTime() / 1000
                        WireV4.write(video.outputStream, Message(Type.VIDEO_FRAME, session, 1, 1, pts,
                            if (key) 1 else 0, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                        return pts
                    }
                    frame(true)
                    assertEquals(StreamRecoveryProtocol.KEY, next().json().getString("state"))
                    assertEquals(StreamRecoveryProtocol.COMPLETE, next().json().getString("state"))
                    assertNotNull(rendered.poll(3, TimeUnit.SECONDS))
                    val head = "OpusHead".toByteArray() +
                        byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
                    val original = dev.screencopy.sender.CodecConfig.audio("opus", head)
                    attach(2, 1).use { audio ->
                        assertEquals(Type.HELLO, WireV4.read(audio.inputStream).type)
                        WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG,
                            JSONObject(original.toString()).put("incarnation", 1)
                                .put("audioRecovery", AudioRecoveryCommit.MODE), session, 2, 1))
                        val ready = next()
                        send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                            .put("incarnation", 1).put("readyNonce", ready.json().getString("readyNonce"))
                            .put("recoveryPtsUs", (System.nanoTime() / 1000).toString())
                            .put("bootstrap", "initial"), session, 2, 1))
                        send(Message.json(Type.PING, JSONObject().put("nonce", 900), session))
                        assertEquals(Type.PONG, next().type)
                        assertEquals(312, skips.poll(3, TimeUnit.SECONDS))
                    }
                    assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                    attach(2, 2).use { audio ->
                        assertEquals(Type.HELLO, WireV4.read(audio.inputStream).type)
                        WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG,
                            JSONObject(original.toString()).put("incarnation", 2)
                                .put("audioRecovery", AudioRecoveryCommit.MODE), session, 2, 1))
                        val ready = next()
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(312, skips.poll(3, TimeUnit.SECONDS))
                        send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                            .put("incarnation", 2).put("readyNonce", ready.json().getString("readyNonce"))
                            .put("recoveryPtsUs", (System.nanoTime() / 1000).toString())
                            .put("bootstrap", "midstream"), session, 2, 1))
                        val error = next()
                        assertEquals("TIMEOUT", AudioTrackFailure.parse(error).code)
                        assertFalse(error.json().getBoolean("fatal"))
                        assertEquals(-1, audio.inputStream.read())
                    }
                    assertEquals(2 to 2, retired.poll(3, TimeUnit.SECONDS))
                    assertTrue(writes.isEmpty())
                    rendered.clear()
                    assertEquals(frame(false), rendered.poll(3, TimeUnit.SECONDS))
                    send(Message.json(Type.PING, JSONObject().put("nonce", 901), session))
                    assertEquals(Type.PONG, next().type)
                    attach(2, 3).use { rejected ->
                        val error = WireV4.read(rejected.inputStream)
                        assertEquals(Type.ERROR, error.type)
                        assertEquals("TIMEOUT", error.json().getString("code"))
                    }
                    send(Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                    assertEquals(Type.SESSION_END, next().type)
                }
            }
        }
    }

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
                fun next() = V4Fixtures.readControl(control)
                send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                    .put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                    .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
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
                    fun next() = V4Fixtures.readControl(control)
                    send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                        .put("versions", JSONArray().put(4)).put("name", "test")
                        .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                        .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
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
        val audioSpans = LinkedBlockingQueue<Long>()
        val videoSpans = LinkedBlockingQueue<Long>()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
            videoFactoryWithQueueLimit = { format, clock, failed, generation, spanUs ->
                VideoPlayer(format, clock, failed, RenderDecoder(rendered), generation, videoQueueSpanUs = spanUs)
                    .also { videoSpans.add(it.queueStatistics().maximumSpanUs) }
            }, audioFactoryWithQueueLimit = { format, clock, failed, spanUs ->
                testAudioPlayer(format, clock, failed, { AudibleOutput(audioWrites) }, audioQueueSpanUs = spanUs)
                    .also { audioSpans.add(it.queueStatistics().maximumSpanUs) }
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                fun send(message: Message) = WireV4.write(control.outputStream, message)
                fun next() = V4Fixtures.readControl(control)
                send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                    .put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                    .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
                    .put("videoClockVersion", 1)
                    .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                assertEquals(Type.HELLO, next().type)
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                val options = ReceiverOptions(videoQueueLimitMs = 2000, audioQueueLimitMs = 2000)
                ReceiverOptionProtocol.apply(request, options)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                val accepted = next()
                assertEquals(Type.SESSION_ACCEPT, accepted.type)
                ReceiverOptionProtocol.accepted(accepted.json(), options, videoEnabled = true, audioEnabled = true)
                val token = accepted.json().getString("mediaToken")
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

                    audioLane.close()
                    assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                    rendered.clear()
                    val videoPts = video(videoLane, false)
                    assertEquals(videoPts, rendered.poll(3, TimeUnit.SECONDS))
                    assertEquals(listOf(2_000_000L), videoSpans.toList())

                    val cutoff = System.nanoTime() / 1000
                    audioLane = attach(2, 2, cutoff)
                    audio(audioLane, cutoff + 20_000)
                    proof(2, 2, "stream-recovery-complete")
                    assertEquals(listOf(2_000_000L, 2_000_000L), audioSpans.toList())

                    videoLane.close()
                    assertEquals(1 to 1, retired.poll(3, TimeUnit.SECONDS))
                    audioWrites.clear()
                    audio(audioLane, maxOf(cutoff + 40_000, System.nanoTime() / 1000))
                    assertNotNull(audioWrites.poll(3, TimeUnit.SECONDS))
                    assertEquals(2, audioSpans.size)

                    videoLane = attach(1, 2)
                    video(videoLane, true)
                    proof(1, 2, "stream-recovery-key")
                    proof(1, 2, "stream-recovery-complete")
                    assertEquals(listOf(2_000_000L, 2_000_000L), videoSpans.toList())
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

    private class RenderDecoder(private val rendered: LinkedBlockingQueue<Long>,
                                private val beforeQueue: (Int) -> Unit = {}) : VideoDecoder {
        override val description = "v4 A/V test decoder"
        override val supportsRenderedStatistics = true
        private val outputs = LinkedBlockingQueue<VideoOutput>()
        private var listener: (Long, Long) -> Unit = { _, _ -> }
        private var pts = 0L
        private var queued = 0
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { this.listener = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(1024)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            beforeQueue(++queued)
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
