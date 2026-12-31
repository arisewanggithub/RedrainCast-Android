package org.screencopy.receiver.net

import dev.redrain.cast.diagnostics.RemoteDiagnostics
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.media.AudioOutput
import org.screencopy.receiver.media.AudioOutputTiming
import org.screencopy.receiver.media.AudioClockSource
import org.screencopy.receiver.media.testAudioPlayer
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.protocol.*
import java.net.InetAddress
import java.net.Socket
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ReceiverV4RuntimeTest {
    @Test(timeout = 20000) fun manualVideoRecoveryFencesDependentsUntilFreshConfigurationAndKey() =
        exerciseManualVideoRecovery()

    @Test(timeout = 20000) fun manualVideoRecoveryRejectsMediaFromAnUnconfiguredGeneration() =
        exerciseManualVideoRecovery(unconfiguredGeneration = true)

    private fun exerciseManualVideoRecovery(unconfiguredGeneration: Boolean = false) {
        val session = 486L
        val probingRetiredInput = AtomicBoolean()
        val sawRetiredInput = AtomicBoolean()
        ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
            discoveryEnabled = false,
            beforeMediaValidation = { track ->
                if (track == 1 && probingRetiredInput.get()) sawRetiredInput.set(true)
            },
            videoFactoryWithQueueLimit = { format, clock, failed, generation, queueLimit ->
                val decoder = RenderDecoder()
                VideoPlayer(format, clock, failed, object : VideoDecoder by decoder {
                    override fun dequeueInput() = if (generation == 1L) -1 else decoder.dequeueInput()
                }, generation, videoQueueSpanUs = queueLimit)
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                val hello = V4Fixtures.hello("sender", "test").also(VideoClockProtocol::offerEstimatedAudioLed)
                WireV4.write(control.outputStream, Message.json(Type.HELLO, hello))
                assertTrue(VideoClockProtocol.estimatedAudioLedSupported(V4Fixtures.expect(control, Type.HELLO).json()))
                val request = dev.screencopy.sender.Settings().request()
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250, audioQueueLimitMs = 250),
                    videoEnabled = true, audioEnabled = true)
                VideoClockProtocol.apply(request, true, true, true, audioLed = true, estimated = true)
                WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, session))
                val token = V4Fixtures.expect(control, Type.SESSION_ACCEPT).json().getString("mediaToken")
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { video ->
                    video.soTimeout = 5000
                    fun send(message: Message) = WireV4.write(video.outputStream, message)
                    send(Message.json(Type.HELLO, JSONObject().put("role", "media").put("channel", "video")
                        .put("token", token).put("incarnation", 1), session))
                    V4Fixtures.expect(video, Type.HELLO)
                    fun configure(generation: Long) = send(Message.json(Type.STREAM_CONFIG, JSONObject()
                        .put("codec", "h264").put("width", 640).put("height", 360)
                        .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, generation))
                    fun frame(generation: Long, pts: Long, key: Boolean) = send(Message(Type.VIDEO_FRAME, session, 1,
                        generation, pts, if (key) 1 else 0, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41)))
                    configure(1)
                    assertEquals(1L, V4Fixtures.expect(control, Type.STREAM_READY).generation)
                    repeat(5) { frame(1, 1_000_000L + it * 150_000L, key = it == 0) }
                    val pressure = V4Fixtures.expect(control, Type.STATUS).json()
                    assertEquals(StreamRecoveryProtocol.REQUEST, pressure.getString("state"))
                    assertEquals(1, pressure.getInt("incarnation"))
                    if (unconfiguredGeneration) {
                        frame(2, 2_000_000L, key = true)
                        assertEquals("PROTOCOL", V4Fixtures.expect(control, Type.ERROR).json().getString("code"))
                        return
                    }
                    val recorder = RemoteDiagnostics.recorder
                    recorder.grantConsent()
                    try {
                        val capture = recorder.start("receiver", session, setOf("video.progress"), 10_000, 100)
                            .getString("captureId")
                        probingRetiredInput.set(true)
                        frame(1, 2_000_000L, key = false)
                        configure(2)
                        assertEquals(2L, V4Fixtures.expect(control, Type.STREAM_READY).generation)
                        assertFalse("In-flight media after the missing AU reached old admission", sawRetiredInput.get())
                        probingRetiredInput.set(false)
                        recorder.end(capture)
                        val records = recorder.fetch(capture, 0, 32).getJSONArray("records")
                        val videoStages = (0 until records.length()).mapNotNull { i ->
                            val metrics = records.getJSONObject(i).optJSONObject("data")?.optJSONObject("metrics")
                            metrics?.takeIf { it.optString("lastPtsUs") == "2000000" }
                        }.associateBy { it.getString("videoStage") }
                        assertTrue(videoStages.getValue("received").getString("count").toLong() > 0)
                        assertEquals("stale", videoStages.getValue("rejected").getString("lastReason"))
                    } finally {
                        recorder.revoke()
                    }
                    frame(2, 3_000_000L, key = true)
                    assertEquals(StreamRecoveryProtocol.KEY, V4Fixtures.expect(control, Type.STATUS).json().getString("state"))
                    val complete = V4Fixtures.expect(control, Type.STATUS).json()
                    assertEquals(StreamRecoveryProtocol.COMPLETE, complete.getString("state"))
                    assertEquals(2, complete.getInt("generation"))
                }
            }
        }
    }

    @Test(timeout = 20000) fun pendingAudioCommitDoesNotBlockQueuedPongBeforeReadyWriteSettlement() {
        exercisePendingAudioCommit(false)
    }

    @Test(timeout = 20000) fun retiredAudioCommitSettlementCannotReleaseOrDisableReplacement() {
        exercisePendingAudioCommit(true)
    }

    private fun exercisePendingAudioCommit(replaceBeforeSettlement: Boolean) {
        val readyHeld = CountDownLatch(1)
        val releaseReady = CountDownLatch(1)
        val pongQueued = CountDownLatch(1)
        val oldRetired = CountDownLatch(1)
        val replacementQueued = CountDownLatch(1)
        val writes = Array(2) { CountDownLatch(1) }
        val decodes = Array(2) { java.util.concurrent.atomic.AtomicInteger() }
        val instances = java.util.concurrent.atomic.AtomicInteger()
        val failures = ConcurrentLinkedQueue<String>()
        val peers = mutableListOf<Socket>()
        val session = 489L
        ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
            discoveryEnabled = false, onFailure = { failures.add(it.code) },
            v4ControlWriteForTests = { target, message ->
                WireV4.write(target.outputStream, message)
                if (message.type == Type.STREAM_READY && message.track == 2 &&
                    message.json().getInt("incarnation") == 1) {
                    readyHeld.countDown()
                    check(releaseReady.await(8, TimeUnit.SECONDS))
                }
            },
            controlQueuedForTests = { message ->
                if (message.type == Type.PONG && message.json().getInt("nonce") == 7)
                    pongQueued.countDown()
                if (message.type == Type.STREAM_READY && message.track == 2 &&
                    message.json().getInt("incarnation") == 2) replacementQueued.countDown()
            },
            v4RetiredForTests = { track, incarnation ->
                if (track == 2 && incarnation == 1) oldRetired.countDown()
            },
            audioFactory = { format, clock, failed ->
                val index = instances.getAndIncrement()
                testAudioPlayer(format, clock, failed, { object : AudioOutput {
                    private val frames = AtomicLong()
                    override val underrunCount = 0
                    override fun play() {}
                    override fun pause() {}
                    override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                        frames.addAndGet(count / 2L)
                        if (count > 0) writes[index].countDown()
                        return count
                    }
                    override fun timing(): AudioOutputTiming {
                        val current = frames.get()
                        return AudioOutputTiming(48000, 5760, current, current, current, null,
                            AudioClockSource.HEAD_UNAVAILABLE)
                    }
                    override fun setSpeed(speed: Float) {}
                    override fun close() {}
                } }, opusFactory = { object : org.screencopy.receiver.media.OpusPacketDecoder {
                    override fun decode(packet: ByteArray): ShortArray {
                        decodes[index].incrementAndGet()
                        return ShortArray(1920)
                    }
                    override fun close() {}
                } })
            }).use { server ->
            try {
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    fun send(message: Message) = WireV4.write(control.outputStream, message)
                    send(Message.json(Type.HELLO,
                        V4Fixtures.hello("sender", "test").put("audioOnlyVersion", 1)))
                    V4Fixtures.expect(control, Type.HELLO)
                    val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":0,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(audioQueueLimitMs = 250), false, true)
                    send(Message.json(Type.SESSION_REQUEST, request, session))
                    val token = V4Fixtures.expect(control, Type.SESSION_ACCEPT).json().getString("mediaToken")
                    fun attach(incarnation: Int): Socket =
                        Socket(InetAddress.getLoopbackAddress(), server.listeningPort).also { audio ->
                            peers.add(audio)
                            audio.soTimeout = 5000
                            WireV4.write(audio.outputStream, Message.json(Type.HELLO, JSONObject()
                                .put("role", "media").put("channel", "audio").put("token", token)
                                .put("incarnation", incarnation), session))
                            V4Fixtures.expect(audio, Type.HELLO)
                        }
                    fun configure(audio: Socket, incarnation: Int) {
                        val config = dev.screencopy.sender.CodecConfig.audio("opus",
                            dev.screencopy.sender.WireTest.unhex("4f707573486561640102380180bb0000000000"))
                            .put("incarnation", incarnation).put("audioRecovery", "deferred-v1")
                        WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG, config, session, 2, 1))
                    }
                    fun packet(audio: Socket, marker: Long) = WireV4.write(audio.outputStream,
                        Message(Type.AUDIO_PACKET, session, 2, 1, marker, 0, byteArrayOf(0xf8.toByte(), 1, 2)))
                    fun commit(ready: Message, incarnation: Int, marker: Long) =
                        send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                            .put("incarnation", incarnation).put("readyNonce", ready.json().getString("readyNonce"))
                            .put("recoveryPtsUs", marker.toString())
                            .put("bootstrap", if (incarnation == 1) "initial" else "midstream"), session, 2, 1))
                    val first = attach(1)
                    configure(first, 1)
                    val ready = V4Fixtures.expect(control, Type.STREAM_READY)
                    assertTrue(readyHeld.await(1, TimeUnit.SECONDS))
                    val cancelledReady = if (replaceBeforeSettlement) {
                        val active = ReceiverServer::class.java.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as java.util.concurrent.atomic.AtomicReference<*>
                        val owner = checkNotNull(active.get())
                        fun field(name: String) = owner.javaClass.getDeclaredField(name)
                            .apply { isAccessible = true }.get(owner)
                        val locks = listOf("mediaLock", "retirementLock", "playbackLock", "fatalAdmissionLock").map(::field) +
                            (field("trackPlaybackState") as Array<*>).toList() +
                            (field("trackPlaybackOperations") as Array<*>).toList() +
                            (field("trackControlPublications") as Array<*>).toList()
                        val lanes = checkNotNull(field("v4Lanes"))
                        val slots = lanes.javaClass.getDeclaredField("slots")
                            .apply { isAccessible = true }.get(lanes) as Array<*>
                        val slot = checkNotNull(slots[1])
                        val state = checkNotNull(slot.javaClass.getDeclaredField("current")
                            .apply { isAccessible = true }.get(slot))
                        val slotLock = slot.javaClass.getDeclaredField("lock")
                            .apply { isAccessible = true }.get(slot)
                        @Suppress("UNCHECKED_CAST")
                        val readyWrite = state.javaClass.getDeclaredField("readyWrite")
                            .apply { isAccessible = true }.get(state) as java.util.concurrent.CompletableFuture<Boolean>
                        readyWrite.thenAccept { written ->
                            assertFalse(written)
                            (locks + slotLock).forEach { lock ->
                                assertFalse("READY cancellation must release every owner-state lock", Thread.holdsLock(lock))
                            }
                        }
                    } else null
                    packet(first, 1_000_000)
                    commit(ready, 1, 1_000_000)
                    send(Message.json(Type.PING, JSONObject().put("nonce", 7), session))
                    assertTrue("control reader must enqueue PONG before READY callback release",
                        pongQueued.await(1, TimeUnit.SECONDS))
                    assertEquals(0, decodes[0].get())
                    assertEquals(1L, writes[0].count)
                    val current = if (replaceBeforeSettlement) {
                        val replacement = attach(2)
                        cancelledReady?.get(3, TimeUnit.SECONDS)
                        assertTrue(oldRetired.await(3, TimeUnit.SECONDS))
                        configure(replacement, 2)
                        assertTrue(replacementQueued.await(2, TimeUnit.SECONDS))
                        replacement
                    } else first
                    releaseReady.countDown()
                    var freshReady: Message? = null
                    var earlyComplete: JSONObject? = null
                    var pongSeen = false
                    while (!pongSeen || replaceBeforeSettlement && freshReady == null) {
                        val next = WireV4.read(control.inputStream)
                        when (next.type) {
                            Type.PONG -> {
                                assertEquals(7, next.json().getInt("nonce"))
                                pongSeen = true
                            }
                            Type.STREAM_READY -> {
                                assertTrue(replaceBeforeSettlement)
                                assertEquals(2, next.json().getInt("incarnation"))
                                freshReady = next
                            }
                            Type.STATUS -> {
                                assertFalse(replaceBeforeSettlement)
                                assertEquals(StreamRecoveryProtocol.COMPLETE, next.json().getString("state"))
                                earlyComplete = next.json()
                            }
                            else -> fail("Unexpected control packet before current audio: ${next.type}")
                        }
                    }
                    val marker = if (replaceBeforeSettlement) 1_200_000L else 1_000_000L
                    if (replaceBeforeSettlement) {
                        packet(current, marker)
                        commit(checkNotNull(freshReady), 2, marker)
                    }
                    for (index in 1..9) packet(current, marker + index * 20_000)
                    val complete = earlyComplete ?: V4Fixtures.expect(control, Type.STATUS).json()
                    val owner = if (replaceBeforeSettlement) 1 else 0
                    assertTrue(writes[owner].await(3, TimeUnit.SECONDS))
                    assertEquals(StreamRecoveryProtocol.COMPLETE, complete.getString("state"))
                    assertEquals(owner + 1, complete.getInt("incarnation"))
                    assertEquals(marker.toString(), complete.getString("audioPtsUs"))
                    assertEquals((freshReady ?: ready).json().getString("readyNonce"),
                        complete.getString("readyNonce"))
                    if (replaceBeforeSettlement) {
                        assertEquals(0, decodes[0].get())
                        assertEquals(1L, writes[0].count)
                    }
                    assertTrue(failures.toString(), failures.isEmpty())
                }
            } finally {
                releaseReady.countDown()
                peers.forEach(Socket::close)
            }
        }
    }

    @Test(timeout = 20000) fun ordinaryOpusInitialAndMidstreamRecoveryCompleteAfterDecodedDigitalSilenceWrite() {
        val writes = java.util.concurrent.LinkedBlockingQueue<Int>()
        val failures = ConcurrentLinkedQueue<String>()
        val decodes = java.util.concurrent.atomic.AtomicInteger()
        val instances = java.util.concurrent.atomic.AtomicInteger()
        val firstAudioRetired = CountDownLatch(1)
        val session = 490L
        ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
            discoveryEnabled = false, onFailure = { failures.add(it.code) },
            v4RetiredForTests = { track, incarnation -> if (track == 2 && incarnation == 1) firstAudioRetired.countDown() },
            audioFactory = { format, clock, failed ->
                val owner = instances.incrementAndGet()
                testAudioPlayer(format, clock, failed, { object : AudioOutput {
                    private val frames = AtomicLong()
                    override val underrunCount = 0
                    override fun play() {}
                    override fun pause() {}
                    override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                        assertTrue(samples.copyOfRange(offset, offset + count).all { it == 0.toShort() })
                        frames.addAndGet(count / 2L)
                        if (count > 0) writes.add(owner)
                        return count
                    }
                    override fun timing(): AudioOutputTiming {
                        val current = frames.get()
                        return AudioOutputTiming(48000, 5760, current, current, current, null,
                            AudioClockSource.HEAD_UNAVAILABLE)
                    }
                    override fun setSpeed(speed: Float) {}
                    override fun close() {}
                } }, opusFactory = { object : org.screencopy.receiver.media.OpusPacketDecoder {
                    override fun decode(packet: ByteArray): ShortArray {
                        decodes.incrementAndGet()
                        return ShortArray(1920)
                    }
                    override fun close() {}
                } })
            }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                WireV4.write(control.outputStream, Message.json(Type.HELLO,
                    V4Fixtures.hello("sender", "test").put("audioOnlyVersion", 1)))
                V4Fixtures.expect(control, Type.HELLO)
                val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":0,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(audioQueueLimitMs = 250), false, true)
                WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, session))
                val token = V4Fixtures.expect(control, Type.SESSION_ACCEPT).json().getString("mediaToken")
                val peers = mutableListOf<Socket>()
                try {
                    for (incarnation in 1..2) {
                        val audio = Socket(InetAddress.getLoopbackAddress(), server.listeningPort)
                        peers.add(audio)
                        audio.soTimeout = 5000
                        WireV4.write(audio.outputStream, Message.json(Type.HELLO, JSONObject().put("role", "media")
                            .put("channel", "audio").put("token", token).put("incarnation", incarnation), session))
                        V4Fixtures.expect(audio, Type.HELLO)
                        val config = dev.screencopy.sender.CodecConfig.audio("opus",
                            dev.screencopy.sender.WireTest.unhex("4f707573486561640102380180bb0000000000"))
                            .put("incarnation", incarnation).put("audioRecovery", "deferred-v1")
                        WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG, config, session, 2, 1))
                        val ready = V4Fixtures.expect(control, Type.STREAM_READY)
                        val marker = 1_000_000L + (incarnation - 1) * 200_000L
                        val before = decodes.get()
                        WireV4.write(audio.outputStream, Message(Type.AUDIO_PACKET, session, 2, 1, marker, 0,
                            byteArrayOf(0xf8.toByte(), 1, 2)))
                        assertEquals(before, decodes.get())
                        WireV4.write(control.outputStream, Message.json(Type.AUDIO_RECOVERY_COMMIT,
                            JSONObject().put("incarnation", incarnation).put("readyNonce", ready.json().getString("readyNonce"))
                                .put("recoveryPtsUs", marker.toString())
                                .put("bootstrap", if (incarnation == 1) "initial" else "midstream"), session, 2, 1))
                        for (index in 1..9) WireV4.write(audio.outputStream,
                            Message(Type.AUDIO_PACKET, session, 2, 1, marker + index * 20_000L, 0,
                                byteArrayOf(0xf8.toByte(), 1, 2)))
                        val complete = V4Fixtures.expect(control, Type.STATUS).json()
                        assertEquals(StreamRecoveryProtocol.COMPLETE, complete.getString("state"))
                        assertEquals(marker.toString(), complete.getString("audioPtsUs"))
                        assertEquals(ready.json().getString("readyNonce"), complete.getString("readyNonce"))
                        assertTrue(writes.contains(incarnation))
                        assertTrue(decodes.get() > before)
                        if (incarnation == 1) {
                            audio.close()
                            assertTrue("The first native Opus owner did not retire",
                                firstAudioRetired.await(3, TimeUnit.SECONDS))
                        }
                    }
                } finally {
                    peers.forEach(Socket::close)
                }
                assertTrue(failures.toString(), failures.isEmpty())
            }
        }
    }

    @Test(timeout = 20000) fun optionalFeatureOffersNegotiateImplementedV4CutsWithoutPreventingAcceptance() {
        for (revision in listOf(null, 1, 2)) {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    val hello = V4Fixtures.hello("sender", "test")
                        .put("sessionTelemetry", SessionTelemetryProtocol.capability())
                        .put("liveDiagnostics", 1)
                    if (revision != null) hello.put("optionalFeatures", JSONObject().put("version", revision)
                        .put("supported", JSONArray(OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS +
                            "future.feature.v1")))
                    WireV4.write(control.outputStream, Message.json(Type.HELLO, hello))
                    val reply = V4Fixtures.expect(control, Type.HELLO)
                    val expected = if (revision == 1) OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS
                        else emptySet()
                    assertEquals(expected, OptionalFeatureProtocol.supported(reply.json()))
                    val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                    request.put("sessionTelemetry", SessionTelemetryProtocol.capability())
                        .put("liveDiagnostics", 1)
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250),
                        videoEnabled = true, audioEnabled = false)
                    WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 491))
                    assertEquals(expected,
                        OptionalFeatureProtocol.supported(V4Fixtures.expect(control, Type.SESSION_ACCEPT).json()))
                }
            }
        }
    }

    @Test(timeout = 15000) fun sessionFeaturesRequireSelectedLiveDiagnostics() {
        val offered = setOf("diagnostic.video.queueDrop.v1", "unknown.feature.v1")
        for (selectLive in listOf(false, true)) {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    val hello = V4Fixtures.hello("sender", "test")
                        .put("sessionTelemetry", SessionTelemetryProtocol.capability())
                        .put("liveDiagnostics", 1)
                    OptionalFeatureProtocol.apply(hello, offered)
                    WireV4.write(control.outputStream, Message.json(Type.HELLO, hello))
                    assertEquals(setOf("diagnostic.video.queueDrop.v1"),
                        OptionalFeatureProtocol.supported(V4Fixtures.expect(control, Type.HELLO).json()))
                    val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250), true, false)
                    if (selectLive) request.put("sessionTelemetry", SessionTelemetryProtocol.capability())
                        .put("liveDiagnostics", 1)
                    WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 492))
                    val expected = if (selectLive) setOf("diagnostic.video.queueDrop.v1") else emptySet()
                    assertEquals(expected,
                        OptionalFeatureProtocol.supported(V4Fixtures.expect(control, Type.SESSION_ACCEPT).json()))
                }
            }
        }
    }

    @Test(timeout = 15000) fun audioOnlySessionDoesNotSelectVideoCuts() {
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                val hello = V4Fixtures.hello("sender", "test").put("audioOnlyVersion", 1)
                    .put("sessionTelemetry", SessionTelemetryProtocol.capability()).put("liveDiagnostics", 1)
                OptionalFeatureProtocol.apply(hello, OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS)
                WireV4.write(control.outputStream, Message.json(Type.HELLO, hello))
                assertEquals(OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS,
                    OptionalFeatureProtocol.supported(V4Fixtures.expect(control, Type.HELLO).json()))
                val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":0,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                    .put("sessionTelemetry", SessionTelemetryProtocol.capability()).put("liveDiagnostics", 1)
                ReceiverOptionProtocol.apply(request, ReceiverOptions(audioQueueLimitMs = 250), false, true)
                WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 493))
                assertTrue(OptionalFeatureProtocol.supported(
                    V4Fixtures.expect(control, Type.SESSION_ACCEPT).json()).isEmpty())
            }
        }
    }

    @Test(timeout = 15000) fun malformedFutureOptionalFeatureOfferIsAnExplicitProtocolError() {
        for (envelope in listOf(
            """{"version":2,"supported":["same","same"]}""",
            """{"version":2,"version":2,"supported":[]}""",
            """{"version":2,"supported":[true]}"""
        )) {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    val hello = V4Fixtures.hello("sender", "test")
                    val raw = hello.toString().dropLast(1) + ",\"optionalFeatures\":$envelope}"
                    // The raw frame writer lets malformed JSON reach the receiver's strict ingress.
                    Wire.write(control.outputStream, Message.json(Type.HELLO, hello)
                        .copy(payload = raw.toByteArray(Charsets.UTF_8)))
                    val error = V4Fixtures.expect(control, Type.ERROR)
                    assertEquals("PROTOCOL", error.json().getString("code"))
                }
            }
        }
    }

    @Test fun testFactoryCannotSelectV3Runtime() {
        assertThrows(IllegalArgumentException::class.java) {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 3)
        }
    }

    @Test(timeout = 15000) fun receiverRejectsV3FramingAndNonexclusiveV4Hello() {
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
            server.start()
            for ((versions, v3Header) in listOf(
                    JSONArray().put(3) to true, JSONArray().put(3) to false,
                    JSONArray().put(3).put(4) to false, JSONArray().put(4).put(3) to false)) {
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 3000
                    val bytes = ByteArrayOutputStream().also {
                        WireV4.write(it, Message.json(Type.HELLO, JSONObject().put("role", "sender")
                            .put("versions", versions).put("name", "test")))
                    }.toByteArray()
                    if (v3Header) bytes[5] = 3
                    control.outputStream.write(bytes)
                    control.outputStream.flush()
                    val error = WireV4.read(control.inputStream)
                    assertEquals(Type.ERROR, error.type)
                    assertEquals("VERSION", error.json().getString("code"))
                }
            }
        }
    }

    @Test(timeout = 15000) fun acceptedV4ControlWithoutProgressTimesOut() {
        val clock = AtomicLong(1_000_000_000)
        val failure = java.util.concurrent.LinkedBlockingQueue<String>()
        val session = 485L
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            v4ControlTimeForTests = { clock.get() }, onFailure = { failure.add(it.code) }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 5000
                fun send(message: Message) = WireV4.write(control.outputStream, message)
                send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                    .put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                    .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
                    .put("videoClockVersion", 1)
                    .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                assertEquals(Type.HELLO, WireV4.read(control.inputStream).type)
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250),
                    videoEnabled = true, audioEnabled = false)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                assertEquals(Type.SESSION_ACCEPT, WireV4.read(control.inputStream).type)
                clock.addAndGet(11_000_000_000)
                assertEquals("TIMEOUT", failure.poll(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test(timeout = 20000) fun unauthenticatedAttachAndEofAreIsolatedButActiveMalformedIdentityIsFatal() {
        val session = 486L
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false).use { server ->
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
                val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250),
                    videoEnabled = true, audioEnabled = false)
                send(Message.json(Type.SESSION_REQUEST, request, session))
                val token = next().json().getString("mediaToken")
                fun attach(value: String, incarnation: Int): Socket =
                    Socket(InetAddress.getLoopbackAddress(), server.listeningPort).also {
                        it.soTimeout = 5000
                        WireV4.write(it.outputStream, Message.json(Type.HELLO, JSONObject()
                            .put("role", "media").put("channel", "video").put("token", value)
                            .put("incarnation", incarnation), session))
                    }
                attach("b".repeat(64), 1).use { rejected ->
                    try { while (rejected.inputStream.read() >= 0) { } }
                    catch (_: java.net.SocketException) { }
                }
                attach(token, 1).use { first ->
                    assertEquals(Type.HELLO, WireV4.read(first.inputStream).type)
                }
                attach(token, 2).use { active ->
                    assertEquals(Type.HELLO, WireV4.read(active.inputStream).type)
                    WireV4.write(active.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                        .put("codec", "raw").put("incarnation", 2), session, 2, 1))
                    val error = next()
                    assertEquals(Type.ERROR, error.type)
                    assertEquals("PROTOCOL", error.json().getString("code"))
                }
            }
        }
    }

    @Test(timeout = 20000) fun expiredBlockedVideoConstructorDoesNotBlockAudioOrStop() {
        val now = AtomicLong(1000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)
        val session = 488L
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                timeMilliseconds = { now.get() },
                acquireSession = { AutoCloseable { sessionClosed.countDown() } },
                videoFactory = { format, clock, failed, generation ->
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    VideoPlayer(format, clock, failed, RenderDecoder(), generation)
                }, audioFactory = { format, clock, failed ->
                    testAudioPlayer(format, clock, failed, { object : AudioOutput {
                        override val underrunCount = 0
                        override fun play() {}
                        override fun pause() {}
                        override fun write(samples: ShortArray, offset: Int, count: Int) = count
                        override fun timing() = AudioOutputTiming(48000, 5760, 0, 0, 0, null,
                            AudioClockSource.HEAD_UNAVAILABLE)
                        override fun setSpeed(speed: Float) {}
                        override fun close() {}
                    } })
                }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 4000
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
                fun next() = V4Fixtures.readControl(control)
                send(Message.json(Type.HELLO, JSONObject().put("role", "sender")
                    .put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                    .put("audioRecoveryCommitRevision", AudioRecoveryCommit.REVISION)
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

    @Test(timeout = 20000) fun sameLaneVideoAdvanceRetiresOldOwnerAndKeepsAudioAndFreshProofs() {
        exerciseSameLaneVideoAdvance(false)
    }

    @Test(timeout = 20000) fun sameLaneVideoAdvanceCannotReplaceFailedNativeCleanup() {
        exerciseSameLaneVideoAdvance(true)
    }

    @Test(timeout = 20000) fun sameLaneVideoAdvanceTimeoutRetainsOwnerUntilRealLateCleanup() {
        exerciseSameLaneVideoAdvance(false, timeoutCleanup = true)
    }

    @Test(timeout = 10000) fun nativeSlotIsolationWaitsForEarlierOwnerCleanup() {
        val attempts = ReceiverV4NativeAttempts()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempt = checkNotNull(attempts.tryAcquire(2, AutoCloseable {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
        }))
        val cleanup = CompletableFuture.runAsync { attempt.finish {} }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val isolation = CompletableFuture.supplyAsync { nativeAttemptSlots(attempts) }
            assertThrows(TimeoutException::class.java) { isolation.get(100, TimeUnit.MILLISECONDS) }
            assertTrue(attempts.occupied())
            assertFalse(attempt.settled())
            release.countDown()
            cleanup.get(2, TimeUnit.SECONDS)
            assertTrue(isolation.get(2, TimeUnit.SECONDS).all { it.get() == null })
            assertTrue(attempt.succeeded())
        } finally {
            release.countDown()
            cleanup.get(2, TimeUnit.SECONDS)
        }
    }

    @Test fun nativeSlotIsolationRejectsEarlierFailedCleanup() {
        val attempts = ReceiverV4NativeAttempts()
        val attempt = checkNotNull(attempts.tryAcquire(1, AutoCloseable {}))
        assertThrows(IllegalStateException::class.java) {
            attempt.finish { throw IllegalStateException("synthetic earlier cleanup failure") }
        }
        assertThrows(AssertionError::class.java) { nativeAttemptSlots(attempts) }
        assertTrue(attempt.settled())
        assertFalse(attempt.succeeded())
        assertNull(attempts.tryAcquire(1, AutoCloseable {}))
    }

    private fun nativeAttemptSlots(
        attempts: ReceiverV4NativeAttempts = ReceiverV4NativeAttempts.process
    ): Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>> {
        val slotsField = ReceiverV4NativeAttempts::class.java.getDeclaredField("slots").also {
            it.isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val slots = slotsField.get(attempts) as Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>>
        slots.forEach { slot ->
            // Server close can finish before its native retirement executors.
            slot.get()?.let { attempt ->
                val retired = attempt.await(TimeUnit.SECONDS.toNanos(3))
                assertTrue("Earlier native owner did not retire: track=${attempt.track} " +
                    "failure=${attempt.cleanupFailure()}", retired)
            }
            assertNull("test must not replace an active native owner", slot.get())
        }
        return slots
    }

    private fun exerciseSameLaneVideoAdvance(failCleanup: Boolean, timeoutCleanup: Boolean = false) {
        val session = 492L
        val cleanupEntered = CountDownLatch(1)
        val cleanupRelease = CountDownLatch(1)
        val cleanupFailed = CountDownLatch(1)
        val firstAudioWrite = CountDownLatch(1)
        val secondAudioWrite = CountDownLatch(1)
        val audioInstances = java.util.concurrent.atomic.AtomicInteger()
        val mediaFailures = ConcurrentLinkedQueue<String>()
        val players = ConcurrentLinkedQueue<VideoPlayer>()
        val failures = ConcurrentLinkedQueue<(String, String) -> Unit>()
        val retired = java.util.concurrent.atomic.AtomicInteger()
        val nativeRetired = CountDownLatch(1)
        val sessionClosed = CountDownLatch(1)
        val configurationBoundaries = ConcurrentLinkedQueue<Triple<String, Long, Boolean>>()
        val replacementTracePublished = CountDownLatch(1)
        val slots = nativeAttemptSlots()
        val originalSlots = slots.toList()
        slots.indices.forEach { slots[it] = java.util.concurrent.atomic.AtomicReference() }
        try {
            ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                configurationBoundaryForTests = { stage, generation, locked ->
                    configurationBoundaries.add(Triple(stage, generation, locked))
                    if (stage == "initial-trace-publish" && generation == 2L)
                        replacementTracePublished.countDown()
                },
                acquireSession = { AutoCloseable { sessionClosed.countDown() } },
                onDiscoveryDiagnostic = {
                    if (it.contains("event=V4_NATIVE_RETIRE_FAILED")) cleanupFailed.countDown()
                },
                onFailure = { mediaFailures.add(it.code) },
                v4RetiredForTests = { track, _ -> if (track == 1) {
                    retired.incrementAndGet()
                    nativeRetired.countDown()
                } },
                videoFactory = { format, clock, failed, generation ->
                    failures.add(failed)
                    VideoPlayer(format, clock, failed,
                        RenderDecoder(render = generation != 1L, onClose = {
                            if (generation == 1L) {
                                cleanupEntered.countDown()
                                check(cleanupRelease.await(8, TimeUnit.SECONDS))
                                if (failCleanup) throw IllegalStateException("synthetic video cleanup failure")
                            }
                        }), generation).also { players.add(it) }
                },
                audioFactory = { format, clock, failed ->
                    audioInstances.incrementAndGet()
                    testAudioPlayer(format, clock, failed, { object : AudioOutput {
                        private val frames = AtomicLong()
                        override val underrunCount = 0
                        override fun play() {}
                        override fun pause() {}
                        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                            frames.addAndGet(count / 2L)
                            if (count > 0 && samples[offset] == 1.toShort()) firstAudioWrite.countDown()
                            if (count > 0 && samples[offset] == 2.toShort()) secondAudioWrite.countDown()
                            return count
                        }
                        override fun timing(): AudioOutputTiming {
                            val current = frames.get()
                            return AudioOutputTiming(48000, 5760, current, current, current, null,
                                AudioClockSource.HEAD_UNAVAILABLE)
                        }
                        override fun setSpeed(speed: Float) {}
                        override fun close() {}
                    } })
                }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 5000
                    WireV4.write(control.outputStream, Message.json(Type.HELLO, V4Fixtures.hello("sender", "test")))
                    V4Fixtures.expect(control, Type.HELLO)
                    val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                    ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250,
                        audioQueueLimitMs = 250), videoEnabled = true, audioEnabled = true)
                    WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, session))
                    val token = V4Fixtures.expect(control, Type.SESSION_ACCEPT).json().getString("mediaToken")
                    fun attach(channel: String): Socket =
                        Socket(InetAddress.getLoopbackAddress(), server.listeningPort).also {
                            it.soTimeout = 5000
                            WireV4.write(it.outputStream, Message.json(Type.HELLO, JSONObject()
                                .put("role", "media").put("channel", channel).put("token", token)
                                .put("incarnation", 1), session))
                            V4Fixtures.expect(it, Type.HELLO)
                        }
                    attach("video").use { video ->
                        attach("audio").use { audio ->
                            fun configureVideo(generation: Long) {
                                WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                                    .put("codec", "h264").put("width", 640).put("height", 360)
                                    .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1),
                                    session, 1, generation))
                            }
                            configureVideo(1)
                            assertEquals(1L, V4Fixtures.expect(control, Type.STREAM_READY).generation)
                            WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                                .put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", 1),
                                session, 2, 1))
                            assertEquals(2, V4Fixtures.expect(control, Type.STREAM_READY).track)
                            fun frame(generation: Long, pts: Long) =
                                WireV4.write(video.outputStream, Message(Type.VIDEO_FRAME, session = session,
                                    track = 1, generation = generation, ptsUs = pts, flags = 1,
                                    payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                            frame(1, 1_000_000)
                            assertEquals(StreamRecoveryProtocol.KEY,
                                V4Fixtures.expect(control, Type.STATUS).json().getString("state"))
                            configureVideo(2)
                            assertTrue("same-lane gen2 must reach native retirement", cleanupEntered.await(3, TimeUnit.SECONDS))
                            assertTrue("same-lane gen2 must not fail the session: $mediaFailures", mediaFailures.isEmpty())
                            assertTrue(configurationBoundaries.none { it.third })
                            assertTrue(configurationBoundaries.any { it.first == "initial-ready-prepare" })
                            assertTrue(configurationBoundaries.any { it.first == "v4-ready-prepare" })
                            assertTrue(configurationBoundaries.any { it.first == "initial-trace-prepare" })
                            assertTrue(configurationBoundaries.any { it.first == "initial-trace-publish" })
                            assertEquals(1, players.size)
                            val old = players.peek()
                            old.onDecoded(1_000_000)
                            old.onRendered(1_000_000)
                            failures.peek().invoke("INTERNAL", "late old generation callback")
                            fun audioPacket(pts: Long, marker: Int) =
                                WireV4.write(audio.outputStream, Message(Type.AUDIO_PACKET, session = session,
                                    track = 2, generation = 1, ptsUs = pts,
                                    payload = ByteArray(3840) { if (it % 2 == 0) marker.toByte() else 0 }))
                            audioPacket(1_000_000, 1)
                            assertTrue("audio must submit during video cleanup", firstAudioWrite.await(1, TimeUnit.SECONDS))
                            WireV4.write(control.outputStream,
                                Message.json(Type.PING, JSONObject().put("nonce", 6), session))
                            assertEquals("old worker callbacks must not publish proof",
                                Type.PONG, V4Fixtures.readControl(control).type)
                            assertEquals(1, audioInstances.get())
                            val previousAttempt = checkNotNull(slots[0].get())
                            if (timeoutCleanup) {
                                assertEquals(-1, video.inputStream.read())
                                assertFalse(previousAttempt.current())
                                assertFalse(previousAttempt.settled())
                                assertFalse(previousAttempt.succeeded())
                                assertSame(previousAttempt, slots[0].get())
                                assertEquals(0, retired.get())
                                assertEquals(1, players.size)
                                assertEquals(1L, sessionClosed.count)
                            }
                            cleanupRelease.countDown()
                            if (timeoutCleanup) {
                                assertTrue("real native cleanup must settle", nativeRetired.await(3, TimeUnit.SECONDS))
                                assertTrue(previousAttempt.settled())
                                assertTrue(previousAttempt.succeeded())
                                assertNull(slots[0].get())
                                old.onRendered(1_000_000)
                                failures.peek().invoke("INTERNAL", "late cleanup callback")
                                WireV4.write(control.outputStream,
                                    Message.json(Type.PING, JSONObject().put("nonce", 7), session))
                                assertEquals("late cleanup must not publish READY or proof",
                                    Type.PONG, V4Fixtures.readControl(control).type)
                                assertEquals("late cleanup cannot construct a replacement", 1, players.size)
                            } else if (failCleanup) {
                                assertTrue(cleanupFailed.await(3, TimeUnit.SECONDS))
                                assertEquals(-1, video.inputStream.read())
                                assertEquals(1, players.size)
                                assertEquals(0, retired.get())
                                val attempt = checkNotNull(slots[0].get())
                                assertTrue(attempt.settled())
                                assertFalse(attempt.succeeded())
                                assertNotNull(attempt.cleanupFailure())
                            } else {
                                val ready = V4Fixtures.expect(control, Type.STREAM_READY)
                                assertEquals(1, ready.track)
                                assertEquals(2L, ready.generation)
                                assertEquals(1, ready.json().getInt("incarnation"))
                                assertTrue(replacementTracePublished.await(3, TimeUnit.SECONDS))
                                for (stage in listOf("initial-ready-prepare", "v4-ready-prepare",
                                    "initial-trace-prepare", "initial-trace-publish"))
                                    assertTrue(configurationBoundaries.any {
                                        it.first == stage && it.second == 2L && !it.third
                                    })
                                assertTrue(configurationBoundaries.none { it.third })
                                assertTrue(previousAttempt.succeeded())
                                assertTrue(nativeRetired.await(3, TimeUnit.SECONDS))
                                assertEquals(1, retired.get())
                                frame(2, 1_020_000)
                                for (state in listOf(StreamRecoveryProtocol.KEY, StreamRecoveryProtocol.COMPLETE)) {
                                    val proof = V4Fixtures.expect(control, Type.STATUS).json()
                                    assertEquals(state, proof.getString("state"))
                                    assertEquals(2, proof.getInt("generation"))
                                    assertEquals(1, proof.getInt("incarnation"))
                                    assertEquals("1020000", proof.getString("keyPtsUs"))
                                }
                            }
                            audioPacket(1_020_000, 2)
                            assertTrue("original audio must still submit", secondAudioWrite.await(1, TimeUnit.SECONDS))
                            assertEquals(1, audioInstances.get())
                            WireV4.write(control.outputStream,
                                Message.json(Type.STOP, JSONObject().put("reason", "done"), session))
                            V4Fixtures.expect(control, Type.SESSION_END)
                            if (failCleanup) assertEquals(1L, sessionClosed.count)
                        }
                    }
                }
            }
        } finally {
            cleanupRelease.countDown()
            slots.indices.forEach { index ->
                slots[index].get()?.let { attempt ->
                    attempt.await(TimeUnit.SECONDS.toNanos(3))
                    check(attempt.settled()) { "Synthetic native owner did not actually settle" }
                }
                slots[index] = originalSlots[index]
            }
        }
    }

    private class RenderDecoder(
        private val render: Boolean = true,
        private val onClose: () -> Unit = {}
    ) : VideoDecoder {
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
            if (render && renderAtNs != null) rendered(currentPts, System.nanoTime())
        }
        override fun close() { onClose() }
    }
}
