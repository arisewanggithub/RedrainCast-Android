package dev.screencopy.sender

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class SenderV4RuntimeTest {
    @Test fun internalSessionCannotSelectV3Runtime() {
        assertThrows(IllegalArgumentException::class.java) {
            SenderSession(RuntimeEnvironment.getApplication(), Settings(), ReceiverTarget("127.0.0.1", 1),
                status = {}, finished = {}, diagnostic = {}, mandatoryV4 = false)
        }
    }

    @Test fun rawNativeAudioPublishesConfigurationOnlyAfterSourceStarted() {
        org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val nativeStarted = AtomicBoolean()
        val configured = CountDownLatch(1)
        val leaseReturned = CountDownLatch(1)
        val failure = AtomicReference<Exception?>()
        val capture = ProjectionCapture(RuntimeEnvironment.getApplication(),
            Mockito.mock(ProjectionOwner::class.java), { failure.set(it); configured.countDown() },
            trackStarted = { track, _ -> if (track == 2) nativeStarted.set(true) },
            trackFailed = { _, _, error -> failure.set(error); configured.countDown() },
            captureLeaseForTests = { AutoCloseable { leaseReturned.countDown() } })
        try {
            capture.start(Settings().apply { video = false; audioCodec = "raw"; audioSource = "mic" }, 71,
                object : ScrcpyAdapter.Sink {
                    override fun config(track: Int, generation: Int, config: org.json.JSONObject) {
                        if (!nativeStarted.get()) failure.set(java.io.IOException("Configuration preceded native source start"))
                        if (config.has("sourceClockQualified"))
                            failure.set(java.io.IOException("AudioRecord does not prove capture continuity"))
                        configured.countDown()
                    }
                    override fun packet(packet: Wire.Message) { }
                })
            assertTrue(configured.await(3, TimeUnit.SECONDS))
            assertNull(failure.get()?.message, failure.get())
        } finally {
            capture.cancel()
            capture.close()
        }
        assertTrue(leaseReturned.await(2, TimeUnit.SECONDS))
        assertFalse(NativeCaptureSlots.occupied(2))
    }

    @Test fun explicitRuntimeUsesV4ConfigurationAndSubmittedKeyPresentationProofThroughStop() {
        runRuntime(blockAudioAcknowledgement = false)
    }

    @Test fun missingAudioAcknowledgementDoesNotBlockVideoStreamingOrControlStop() {
        runRuntime(blockAudioAcknowledgement = true)
    }

    @Test fun rawConfigStaysUnattestedOverV4EvenWithAudioLedCapablePeer() {
        runRuntime(blockAudioAcknowledgement = false, audioCodec = "raw")
    }

    @Test fun opusConfigStaysUnattestedOverV4EvenWithAudioLedCapablePeer() {
        runRuntime(blockAudioAcknowledgement = false, audioCodec = "opus")
    }

    @Test fun aacConfigStaysUnattestedOverV4EvenWithAudioLedCapablePeer() {
        runRuntime(blockAudioAcknowledgement = false, audioCodec = "aac")
    }

    private fun runRuntime(blockAudioAcknowledgement: Boolean, audioCodec: String? = null) {
        val withAudio = blockAudioAcknowledgement || audioCodec != null
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val sockets = ConcurrentLinkedQueue<Socket>()
            val media = ConcurrentLinkedQueue<CompletableFuture<Void>>()
            val controlWrite = Any()
            val audioHelloReceived = CountDownLatch(if (blockAudioAcknowledgement) 1 else 0)
            val audioConfigReceived = CountDownLatch(if (audioCodec != null) 1 else 0)
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    sockets.add(control)
                    control.soTimeout = 5000
                    val helloOffer = WireV4.read(control.inputStream).json()
                    assertEquals("[4]", helloOffer.getJSONArray("versions").toString())
                    assertFalse(helloOffer.has("audioLedPresentationVersion"))
                    assertFalse(helloOffer.has("compressedAudioLedPresentationVersion"))
                    WireV4.write(control.outputStream, Message.json(Type.HELLO,
                        Wire.obj("role" to "receiver", "name" to "Fixture", "versions" to JSONArray().put(4),
                            "videoRotation" to true, "uncappedFps" to true,
                            "streamRecovery" to true, "streamRecoveryVersion" to 2,
                            "audioRecoveryCommitRevision" to org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION,
                            "videoClockVersion" to 1,
                            "audioLedPresentationVersion" to 1, "compressedAudioLedPresentationVersion" to 1,
                            "receiverOptions" to ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                    val request = WireV4.read(control.inputStream)
                    assertEquals(Type.SESSION_REQUEST, request.type)
                    if (withAudio)
                        assertEquals("independent", request.json().getJSONObject("videoClock").getString("mode"))
                    else assertFalse(request.json().has("videoClock"))
                    if (audioCodec != null) assertEquals(audioCodec, request.json().getJSONObject("audio").getString("codec"))
                    val session = request.session
                    WireV4.write(control.outputStream, Message.json(Type.SESSION_ACCEPT,
                        Wire.obj("tracks" to if (withAudio) JSONArray().put(1).put(2) else JSONArray().put(1),
                            "mediaToken" to "a".repeat(64),
                            "receiverOptions" to request.json().getJSONObject("receiverOptions")), session))
                    repeat(if (withAudio) 2 else 1) {
                        val socket = server.accept()
                        sockets.add(socket)
                        socket.soTimeout = 5000
                        val hello = WireV4.read(socket.inputStream)
                        val channel = hello.json().getString("channel")
                        val incarnation = hello.json().getInt("incarnation")
                        assertEquals(1, incarnation)
                        if (channel == "audio") audioHelloReceived.countDown()
                        media.add(CompletableFuture.runAsync {
                            socket.use {
                                if (channel == "video") {
                                    WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                                        Wire.obj("channel" to channel, "incarnation" to incarnation), session))
                                    val config = WireV4.read(socket.inputStream)
                                    assertEquals(Type.STREAM_CONFIG, config.type)
                                    assertEquals(1L, config.generation)
                                    synchronized(controlWrite) {
                                        WireV4.write(control.outputStream, Message.json(Type.STREAM_READY,
                                            Wire.obj("ok" to true, "incarnation" to incarnation), session, 1, 1))
                                    }
                                    val key = WireV4.read(socket.inputStream)
                                    assertEquals(Type.VIDEO_FRAME, key.type)
                                    assertEquals(1, key.flags)
                                    for (state in listOf("stream-recovery-key", "stream-recovery-complete")) {
                                        synchronized(controlWrite) {
                                            WireV4.write(control.outputStream, Message.json(Type.STATUS,
                                                Wire.obj("state" to state, "track" to 1, "incarnation" to incarnation,
                                                    "generation" to 1, "keyPtsUs" to key.ptsUs.toString()), session))
                                        }
                                    }
                                } else {
                                    assertEquals("audio", channel)
                                    if (audioCodec != null) {
                                        WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                                            Wire.obj("channel" to channel, "incarnation" to incarnation), session))
                                        val config = WireV4.read(socket.inputStream)
                                        assertEquals(Type.STREAM_CONFIG, config.type)
                                        assertEquals(audioCodec, config.json().getString("codec"))
                                        assertFalse(config.json().has("sourceClockQualified"))
                                        assertFalse(config.json().has("sourcePcmOriginUs"))
                                        assertFalse(config.json().has("sourcePrimingFrames"))
                                        audioConfigReceived.countDown()
                                    }
                                }
                                while (socket.inputStream.read() != -1) { }
                            }
                        })
                    }
                    while (true) {
                        val message = WireV4.read(control.inputStream)
                        if (message.type == Type.PING) synchronized(controlWrite) {
                            WireV4.write(control.outputStream, Message.json(Type.PONG,
                                Wire.obj("nonce" to message.json().getInt("nonce")), session))
                        } else {
                            assertEquals(Type.STOP, message.type)
                            synchronized(controlWrite) {
                                WireV4.write(control.outputStream, Message.json(Type.SESSION_END,
                                    Wire.obj("reason" to "stopped"), session))
                            }
                            break
                        }
                    }
                    media.forEach { it.get(3, TimeUnit.SECONDS) }
                }
            }
            val backend = Mockito.mock(ProjectionCapture::class.java)
            val unusedSink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
            val sink = AtomicReference<ScrcpyAdapter.Sink>()
            val session = AtomicLong()
            Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(backend)
                .validate(Mockito.any(Settings::class.java) ?: Settings())
            Mockito.doAnswer {
                session.set(it.getArgument(1))
                sink.set(it.getArgument(2))
                sink.get().config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
                if (audioCodec != null) {
                    val csd = when (audioCodec) {
                        "opus" -> "OpusHead".toByteArray() +
                            byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
                        "aac" -> byteArrayOf(0x11, 0x90.toByte())
                        else -> byteArrayOf()
                    }
                    sink.get().config(2, 1, CodecConfig.audio(audioCodec, csd))
                }
                null
            }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
                Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
            Mockito.doAnswer {
                sink.get().packet(Wire.Message(Wire.VIDEO_FRAME, 1, session.get(), 1, 1,
                    System.nanoTime() / 1000, WireTest.unhex("000000016588")))
                null
            }.`when`(backend).requestKeyFrame()
            val streaming = CountDownLatch(1)
            val finished = CountDownLatch(1)
            val observation = SenderIntakeObservation()
            val statuses = ConcurrentLinkedQueue<String>()
            val diagnostics = ConcurrentLinkedQueue<String>()
            val sender = SenderSession(RuntimeEnvironment.getApplication(),
                Settings().apply {
                    audio = withAudio
                    if (audioCodec != null) this.audioCodec = audioCodec
                },
                ReceiverTarget("127.0.0.1", server.localPort),
                status = { statuses.add(it); if (it == "Streaming") streaming.countDown() },
                finished = { finished.countDown() }, diagnostic = { diagnostics.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend },
                intakeObservation = observation)
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val worker = Thread(sender, "sender-v4-runtime-test").apply { start() }
            try {
                val streamingStarted = streaming.await(4, TimeUnit.SECONDS)
                assertTrue("statuses=$statuses diagnostics=$diagnostics thread=${worker.state} " +
                    "stack=${worker.stackTrace.joinToString(" <- ")}", streamingStarted)
                assertTrue("The fixture must withhold an actual audio HELLO acknowledgement before Stop",
                    audioHelloReceived.await(4, TimeUnit.SECONDS))
                assertTrue("The peer must receive an independent, unattested audio CONFIG",
                    audioConfigReceived.await(4, TimeUnit.SECONDS))
                sender.stop()
                assertTrue(finished.await(4, TimeUnit.SECONDS))
                peer.get(3, TimeUnit.SECONDS)
                assertFalse(statuses.toString(), statuses.any { it.startsWith("Error:") })
                Mockito.verify(backend, Mockito.atLeastOnce()).cancel()
                Mockito.verify(backend, Mockito.atLeastOnce()).close()
            } finally {
                sender.stop()
                sockets.forEach { it.close() }
                worker.join(5000)
            }
            assertFalse(worker.isAlive)
            assertTrue(observation.readerSettlementSucceeded)
            assertTrue(observation.producerCompleted)
            assertFalse(observation.failed)
        }
    }
}
