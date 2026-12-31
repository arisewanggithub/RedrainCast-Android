package dev.screencopy.sender

import android.content.Context
import dev.redrain.cast.diagnostics.IncidentEvidence
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.net.ReceiverV4NativeAttempts
import org.screencopy.receiver.protocol.OptionalFeatureProtocol
import java.io.EOFException
import java.io.FilterInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@org.junit.FixMethodOrder(org.junit.runners.MethodSorters.NAME_ASCENDING)
class SenderSessionTeardownTest {
    @Test(timeout = 15_000) fun confirmedAutoEndpointPublishesOnlyAfterHelloAndUsesNumericFallbackPeer() =
        assertConnectedPublication(rejectHello = false)

    @Test(timeout = 15_000) fun rejectedHelloDoesNotPublishAConnectedEndpoint() =
        assertConnectedPublication(rejectHello = true)

    private fun assertConnectedPublication(rejectHello: Boolean) {
        val helloReceived = CountDownLatch(1)
        val replyAllowed = CountDownLatch(1)
        val callbacks = java.util.Collections.synchronizedList(mutableListOf<ReceiverTarget>())
        val actualHost = AtomicReference<String>()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0).use { server ->
                val unavailablePort = ServerSocket(0).use { it.localPort }
                val first = ReceiverTarget("127.0.0.1", unavailablePort,
                    selection = ReceiverSelection.Auto("receiver"))
                val winner = ReceiverTarget("localhost", server.localPort)
                val peer = CompletableFuture.runAsync {
                    server.accept().use { control ->
                        control.soTimeout = 5000
                        actualHost.set(control.localAddress.hostAddress)
                        assertEquals(Wire.HELLO, Wire.read(control.inputStream).type)
                        helloReceived.countDown()
                        check(replyAllowed.await(5, TimeUnit.SECONDS))
                        Wire.write(control.outputStream, if (rejectHello)
                            Wire.control(Wire.REJECT, 0, Wire.obj("code" to "VERSION", "message" to "fixture"))
                        else Wire.control(Wire.HELLO, 0,
                            org.screencopy.receiver.protocol.V4Fixtures.hello("receiver", "Fixture")
                                .put("audioOnlyVersion", 1)))
                        assertEquals(-1, control.inputStream.read())
                    }
                }
                val run = executor.submit {
                    Mockito.mockStatic(android.util.Log::class.java).use {
                        val sender = SenderSession(Mockito.mock(Context::class.java),
                            Settings().apply { video = false }, first, status = {}, finished = {}, diagnostic = {},
                            captureFactory = { _, _, _, _ -> throw java.io.IOException("Fixture ends after HELLO") },
                            onConnected = { callbacks.add(it) }, connectionCandidates = listOf(first, winner))
                        sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                        sender.run()
                    }
                }
                assertTrue("Sender never reached fallback HELLO", helloReceived.await(5, TimeUnit.SECONDS))
                assertTrue("TCP success alone must not publish the peer", callbacks.isEmpty())
                replyAllowed.countDown()
                run.get(5, TimeUnit.SECONDS)
                peer.get(5, TimeUnit.SECONDS)
                if (rejectHello) assertTrue(callbacks.isEmpty())
                else {
                    assertEquals(listOf(winner.copy(host = actualHost.get())), callbacks)
                    assertNotEquals("localhost", callbacks.single().host)
                    assertNotEquals(first.port, callbacks.single().port)
                }
            }
        } finally {
            replyAllowed.countDown()
            executor.shutdownNow()
        }
    }

    private enum class AutoStopPoint { BEFORE_PUBLICATION, CONNECT_FAILURE, CONNECT_SUCCESS }

    @Test(timeout = 30_000) fun stopDuringFirstAutoAttemptPreventsFallbackBeforeAsyncCleanup() =
        assertAutoStop(AutoStopPoint.CONNECT_FAILURE)

    @Test(timeout = 30_000) fun stopBeforeLinkPublicationPreventsAutoAttempts() =
        assertAutoStop(AutoStopPoint.BEFORE_PUBLICATION)

    @Test(timeout = 30_000) fun stopDuringSuccessfulAutoAttemptPreventsOrdinaryHello() =
        assertAutoStop(AutoStopPoint.CONNECT_SUCCESS)

    private fun assertAutoStop(point: AutoStopPoint) {
        val firstConnecting = CountDownLatch(1)
        val failFirst = CountDownLatch(1)
        val beforePublication = CountDownLatch(1)
        val abortEntered = CountDownLatch(1)
        val releaseAbort = CountDownLatch(1)
        val abortFinished = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val firstAttempts = AtomicInteger()
        val fallbackAttempts = AtomicInteger()
        val socketsCreated = AtomicInteger()
        val helloBytes = java.io.ByteArrayOutputStream()
        val senderRef = AtomicReference<SenderSession>()
        val tasks = java.util.concurrent.Executors.newSingleThreadExecutor()
        val statuses = java.util.Collections.synchronizedList(mutableListOf<String>())
        try {
            val run = tasks.submit {
                Mockito.mockStatic(android.util.Log::class.java).use {
                    Mockito.mockConstruction(Socket::class.java) { socket, _ ->
                        val number = socketsCreated.incrementAndGet()
                        if (number == 1) {
                            Mockito.`when`(socket.outputStream).thenReturn(helloBytes)
                            Mockito.doAnswer {
                                firstAttempts.incrementAndGet()
                                firstConnecting.countDown()
                                check(failFirst.await(8, TimeUnit.SECONDS))
                                if (point == AutoStopPoint.CONNECT_FAILURE)
                                    throw java.net.ConnectException("controlled first failure")
                                null
                            }.`when`(socket).connect(Mockito.any(java.net.SocketAddress::class.java), Mockito.anyInt())
                        } else if (number > 3) {
                            Mockito.doAnswer {
                                fallbackAttempts.incrementAndGet()
                                throw java.net.ConnectException("controlled fallback failure")
                            }.`when`(socket).connect(Mockito.any(java.net.SocketAddress::class.java), Mockito.anyInt())
                        }
                    }.use {
                        val first = ReceiverTarget("127.0.0.1", 41001)
                        val second = ReceiverTarget("127.0.0.1", 41002)
                        val sender = SenderSession(Mockito.mock(Context::class.java), Settings(), first,
                            { value ->
                                statuses.add(value)
                                if (value == "ConnectingReceiver" && point == AutoStopPoint.BEFORE_PUBLICATION) {
                                    beforePublication.countDown()
                                    check(failFirst.await(8, TimeUnit.SECONDS))
                                }
                            }, { finished.countDown() }, diagnostic = { line ->
                                if (line.contains("stop_stage=STARTUP_CANCEL")) {
                                    abortEntered.countDown()
                                    check(releaseAbort.await(8, TimeUnit.SECONDS))
                                }
                                if (line.contains("stop_stage=STARTUP_BRIDGE_CLOSE_END")) abortFinished.countDown()
                            }, connectionCandidates = listOf(first, second))
                        sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                        senderRef.set(sender)
                        sender.run()
                    }
                }
            }
            val entered = if (point == AutoStopPoint.BEFORE_PUBLICATION) beforePublication else firstConnecting
            assertTrue("startup did not reach the selected boundary", entered.await(8, TimeUnit.SECONDS))
            checkNotNull(senderRef.get()).stop()
            assertTrue("asynchronous cleanup did not pause", abortEntered.await(8, TimeUnit.SECONDS))
            failFirst.countDown()
            assertTrue("session did not finish while cleanup was paused", finished.await(8, TimeUnit.SECONDS))
            run.get(8, TimeUnit.SECONDS)
            releaseAbort.countDown()
            assertTrue("asynchronous cleanup did not finish", abortFinished.await(8, TimeUnit.SECONDS))
            assertEquals(if (point == AutoStopPoint.BEFORE_PUBLICATION) 0 else 1, firstAttempts.get())
            assertEquals("Stop must not admit a fallback candidate", 0, fallbackAttempts.get())
            assertEquals("Stop must prevent ordinary HELLO", 0, helloBytes.size())
            assertEquals(statuses.toString(), "Idle", statuses.last())
        } finally {
            failFirst.countDown()
            releaseAbort.countDown()
            tasks.shutdownNow()
        }
    }

    @Test(timeout = 20_000) fun savedCompressedSelectionReachesInitialSessionAndConfig() {
        for (codec in listOf("opus")) ServerSocket(0).use { server ->
            val senderRef = AtomicReference<SenderSession>()
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 5000
                    assertEquals(Wire.HELLO, Wire.read(control.inputStream).type)
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
                        org.screencopy.receiver.protocol.V4Fixtures.hello("receiver", "Fixture")
                            .put("audioOnlyVersion", 1)))
                    val request = Wire.read(control.inputStream)
                    assertEquals(Wire.SESSION_REQUEST, request.type)
                    val audio = request.json().getJSONObject("audio")
                    assertEquals(codec, audio.getString("codec"))
                    assertFalse(audio.has("audioOrigin"))
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_ACCEPT, request.session,
                        Wire.obj("tracks" to JSONArray().put(2), "mediaToken" to "a".repeat(64),
                            "receiverOptions" to request.json().getJSONObject("receiverOptions"))))
                    server.accept().use { media ->
                        media.soTimeout = 5000
                        val hello = Wire.read(media.inputStream)
                        assertEquals("audio", hello.json().getString("channel"))
                        val incarnation = hello.json().getInt("incarnation")
                        Wire.write(media.outputStream, Wire.control(Wire.HELLO, request.session,
                            Wire.obj("channel" to "audio", "incarnation" to incarnation)))
                        val config = Wire.read(media.inputStream)
                        assertEquals(Wire.STREAM_CONFIG, config.type)
                        assertEquals(codec, config.json().getString("codec"))
                        assertEquals("deferred-v1", config.json().getString("audioRecovery"))
                        assertFalse(config.json().has("audioOrigin"))
                        Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, request.session,
                            2, config.generation, -1,
                            Wire.obj("ok" to true, "incarnation" to incarnation,
                                "readyNonce" to "b".repeat(32)).toString().toByteArray()))
                        checkNotNull(senderRef.get()).stop()
                        assertEquals(Wire.STOP, terminal(control, request.session).type)
                        assertEquals("Config-only startup cancellation closes after STOP without awaiting SESSION_END",
                            -1, control.inputStream.read())
                    }
                }
            }
            val saved = Settings().apply { audioCodec = codec; video = false }.saved()
            val settings = Settings.from(saved)
            val statuses = mutableListOf<String>()
            val context = Mockito.mock(Context::class.java)
            Mockito.`when`(context.getString(Mockito.anyInt())).thenReturn("fixture")
            val unusedSink = object : ScrcpyAdapter.Sink {
                override fun config(track: Int, generation: Int, config: JSONObject) = Unit
                override fun packet(packet: Wire.Message) = Unit
            }
            Mockito.mockConstruction(ProjectionCapture::class.java) { capture, _ ->
                Mockito.`when`(capture.validate(Mockito.any(Settings::class.java) ?: Settings()))
                    .thenAnswer { it.arguments[0] }
                Mockito.doAnswer { invocation ->
                    val sink = invocation.arguments[2] as ScrcpyAdapter.Sink
                    val csd = if (codec == "opus") WireTest.unhex("4f707573486561640102380180bb0000000000")
                        else byteArrayOf(0x11, 0x90.toByte())
                    sink.config(2, 1, CodecConfig.audio(codec, csd))
                    null
                }.`when`(capture).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
                    Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
            }.use {
                Mockito.mockStatic(android.util.Log::class.java).use {
                    val sender = SenderSession(context, settings,
                        ReceiverTarget("127.0.0.1", server.localPort), statuses::add, {}, diagnostic = {})
                    senderRef.set(sender)
                    sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                    sender.run()
                }
            }
            peer.get(3, TimeUnit.SECONDS)
            assertEquals(statuses.toString(), "Idle", statuses.last())
            assertEquals("Saved selection must not be overwritten", saved.toString(), settings.saved().toString())
        }
    }

    @Test(timeout = 20_000) fun explicitPcmUsesAcceptedRawConfigReadyAndCapturedPcmOrigin() {
        ServerSocket(0).use { server ->
            val origin = AtomicLong()
            val requestedCodec = AtomicReference<String>()
            val statuses = java.util.Collections.synchronizedList(mutableListOf<String>())
            val streaming = CountDownLatch(1)
            val senderRef = AtomicReference<SenderSession>()
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 5000
                    assertEquals(Wire.HELLO, Wire.read(control.inputStream).type)
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
                        org.screencopy.receiver.protocol.V4Fixtures.hello("receiver", "Fixture")
                            .put("audioOnlyVersion", 1)))
                    val request = Wire.read(control.inputStream)
                    assertEquals(Wire.SESSION_REQUEST, request.type)
                    val audio = request.json().getJSONObject("audio")
                    requestedCodec.set(audio.getString("codec"))
                    assertTrue(audio.getBoolean("enabled"))
                    assertEquals("raw", audio.getString("codec"))
                    assertEquals("", audio.getString("encoder"))
                    assertEquals("", audio.getString("codecOptions"))
                    assertFalse(audio.has("audioOrigin"))
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_ACCEPT, request.session,
                        Wire.obj("tracks" to JSONArray().put(2), "mediaToken" to "a".repeat(64),
                            "receiverOptions" to request.json().getJSONObject("receiverOptions"))))
                    server.accept().use { media ->
                        media.soTimeout = 5000
                        val hello = Wire.read(media.inputStream)
                        assertEquals("audio", hello.json().getString("channel"))
                        val incarnation = hello.json().getInt("incarnation")
                        Wire.write(media.outputStream, Wire.control(Wire.HELLO, request.session,
                            Wire.obj("channel" to "audio", "incarnation" to incarnation)))
                        val config = Wire.read(media.inputStream)
                        assertEquals(Wire.STREAM_CONFIG, config.type)
                        assertEquals("raw", config.json().getString("codec"))
                        assertEquals(48000, config.json().getInt("sampleRate"))
                        assertEquals(2, config.json().getInt("channels"))
                        assertEquals("s16le", config.json().getString("sampleFormat"))
                        assertEquals(0, config.json().getJSONArray("csd").length())
                        assertFalse(config.json().has("audioOrigin"))
                        assertFalse(config.json().has("audioOriginEpoch"))
                        Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, request.session,
                            2, config.generation, -1,
                            Wire.obj("ok" to true, "incarnation" to incarnation).toString().toByteArray()))
                        val packet = Wire.read(media.inputStream)
                        assertEquals(Wire.AUDIO_PACKET, packet.type)
                        assertEquals(origin.get(), packet.pts)
                        assertArrayEquals(ByteArray(3840) { 1 }, packet.payload)
                        // This is a test peer's legacy progress proof, not qualified native PLAYED evidence.
                        Wire.write(control.outputStream, Wire.control(Wire.STATUS, request.session,
                            Wire.obj("state" to org.screencopy.receiver.protocol.StreamRecoveryProtocol.COMPLETE,
                                "message" to "Fixture confirms initial RAW lifecycle",
                                "track" to 2, "incarnation" to incarnation, "generation" to config.generation,
                                "audioPtsUs" to packet.pts.toString())))
                        assertTrue("Matching COMPLETE must establish the accepted audio track",
                            streaming.await(3, TimeUnit.SECONDS))
                        checkNotNull(senderRef.get()).stop()
                        assertEquals(Wire.STOP, terminal(control, request.session).type)
                        Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, request.session,
                            Wire.obj("reason" to "user")))
                        assertEquals(-1, control.inputStream.read())
                    }
                }
            }
            val context = Mockito.mock(Context::class.java)
            Mockito.`when`(context.getString(Mockito.anyInt())).thenReturn("Raw PCM: 1.536 Mbps payload")
            val unusedSink = object : ScrcpyAdapter.Sink {
                override fun config(track: Int, generation: Int, config: JSONObject) = Unit
                override fun packet(packet: Wire.Message) = Unit
            }
            Mockito.mockConstruction(ProjectionCapture::class.java) { capture, _ ->
                Mockito.`when`(capture.validate(Mockito.any(Settings::class.java) ?: Settings()))
                    .thenAnswer { it.arguments[0] }
                Mockito.doAnswer { invocation ->
                    val settings = invocation.arguments[0] as Settings
                    val session = invocation.arguments[1] as Long
                    val sink = invocation.arguments[2] as ScrcpyAdapter.Sink
                    sink.config(2, 1, CodecConfig.audio(settings.audioCodec, byteArrayOf()))
                    // Synthetic captured source is ahead of the real transport's admission floor.
                    origin.set(System.nanoTime() / 1000 + 1_000_000)
                    RawPcmPackets(origin.get()) { bytes, pts ->
                        sink.packet(Wire.Message(Wire.AUDIO_PACKET, 0, session, 2, 1, pts, bytes))
                    }.append(ByteArray(3840) { 1 }, 3840)
                    null
                }.`when`(capture).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
                    Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
            }.use {
                Mockito.mockStatic(android.util.Log::class.java).use {
                    val sender = SenderSession(context, Settings().apply { video = false; audioCodec = "raw" },
                        ReceiverTarget("127.0.0.1", server.localPort), {
                            statuses.add(it)
                            if (it == "Streaming") streaming.countDown()
                        }, {}, diagnostic = {})
                    senderRef.set(sender)
                    sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                    sender.run()
                }
            }
            assertEquals(statuses.toString(), "raw", requestedCodec.get())
            assertEquals(statuses.toString(), "Idle", statuses.last())
            peer.get(3, TimeUnit.SECONDS)
            assertTrue(statuses.toString(), statuses.any { it.contains("1.536 Mbps") })
        }
    }

    @Test(timeout = 15_000) fun peerRejectionOfExplicitRawRequestNeverStartsCaptureOrSubstitutesCodec() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    control.soTimeout = 5000
                    Wire.read(control.inputStream)
                    Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
                        org.screencopy.receiver.protocol.V4Fixtures.hello("receiver", "Fixture")
                            .put("audioOnlyVersion", 1)))
                    val request = Wire.read(control.inputStream)
                    assertEquals(Wire.SESSION_REQUEST, request.type)
                    assertEquals("raw", request.json().getJSONObject("audio").getString("codec"))
                    Wire.write(control.outputStream, Wire.control(Wire.REJECT, request.session,
                        Wire.obj("code" to "UNSUPPORTED_CONFIG", "message" to "Fixture refuses PCM")))
                    val terminal = terminal(control, request.session)
                    assertEquals(Wire.ERROR, terminal.type)
                    assertEquals(request.session, terminal.session)
                    assertEquals("UNSUPPORTED_CONFIG", terminal.json().getString("code"))
                    assertEquals("UNSUPPORTED_CONFIG: Fixture refuses PCM", terminal.json().getString("message"))
                    assertTrue(terminal.json().getBoolean("fatal"))
                    assertEquals(-1, control.inputStream.read())
                }
                server.soTimeout = 100
                assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
            }
            val context = Mockito.mock(Context::class.java)
            Mockito.`when`(context.getString(Mockito.anyInt())).thenReturn("Raw PCM: 1.536 Mbps payload")
            val statuses = mutableListOf<String>()
            Mockito.mockConstruction(ProjectionCapture::class.java) { capture, _ ->
                Mockito.`when`(capture.validate(Mockito.any(Settings::class.java) ?: Settings()))
                    .thenAnswer { it.arguments[0] }
            }.use { captures ->
                Mockito.mockStatic(android.util.Log::class.java).use {
                    val sender = SenderSession(context, Settings().apply { video = false; audioCodec = "raw" },
                        ReceiverTarget("127.0.0.1", server.localPort), statuses::add, {}, diagnostic = {})
                    sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                    sender.run()
                    Mockito.verify(captures.constructed().single(), Mockito.never())
                        .start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
                            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: sender)
                }
            }
            peer.get(3, TimeUnit.SECONDS)
            assertTrue(statuses.toString(), statuses.last().contains("UNSUPPORTED_CONFIG: Fixture refuses PCM"))
        }
    }

    @Test(timeout = 10_000) fun committedStopPreventsEofFromEmittingRetryHello() {
        val features = setOf("diagnostic.video.receiveDrop.v1")
        runSession { server, session, link ->
            val stopped = CountDownLatch(1)
            val inspected = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true, optionalFeatures = features) { control, video, _ ->
                    assertEquals(Wire.STREAM_CONFIG, Wire.read(video.inputStream).type)
                    Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 1, -1,
                        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    check(stopped.await(3, TimeUnit.SECONDS))
                    video.close()
                    server.soTimeout = 700
                    try {
                        server.accept().use { retry ->
                            val hello = Wire.read(retry.inputStream)
                            fail("Post-stop retry emitted HELLO incarnation ${hello.json().getInt("incarnation")}")
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // No new connection is allowed after committed Stop.
                    } finally { inspected.countDown() }
                    assertEquals(Wire.STOP, terminal(control).type)
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                    assertEquals(-1, control.inputStream.read())
                }
            }
            try {
                negotiate(link, session)
                assertTrue(session.sender.receiverOptionalFeatures.isEmpty())
                session.prepare(link)
                assertEquals(features, session.sender.receiverOptionalFeatures)
                session.readyVideo(link)
                session.startWorkers()
                session.sender.stop()
                assertTrue(session.sender.receiverOptionalFeatures.isEmpty())
                stopped.countDown()
                assertTrue(inspected.await(3, TimeUnit.SECONDS))
                session.sender.retireTransport()
                peer.get(3, TimeUnit.SECONDS)
                assertNull(session.outcome.failure)
            } finally {
                stopped.countDown()
                session.closeTransport()
            }
        }
    }

    @Test(timeout = 10_000) fun committedStopCancelsPendingHelloAckBeforeTerminalDrain() {
        runSession { server, session, link ->
            val helloRead = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val inspected = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    controlHandshake(control, v2 = true)
                    server.accept().use { video ->
                        assertEquals(Wire.HELLO, Wire.read(video.inputStream).type)
                        helloRead.countDown()
                        check(stopped.await(3, TimeUnit.SECONDS))
                        video.soTimeout = 700
                        try {
                            assertEquals("Pending ACK must be cancelled before terminal drain", -1, video.inputStream.read())
                        } finally { inspected.countDown() }
                        server.soTimeout = 300
                        assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                        assertEquals(Wire.STOP, terminal(control).type)
                        Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                        assertEquals(-1, control.inputStream.read())
                    }
                }
            }
            try {
                link.connect()
                link.send(Wire.control(Wire.SESSION_REQUEST, ID, videoOnlyRequest(link)))
                val acceptance = link.receive()
                session.prepare(link)
                installV4Media(link, session, acceptance)
                assertTrue(helloRead.await(3, TimeUnit.SECONDS))
                session.startWorkers()
                session.sender.stop()
                stopped.countDown()
                assertTrue(inspected.await(3, TimeUnit.SECONDS))
                assertNull(session.outcome.failure)
                session.sender.retireTransport()
                peer.get(3, TimeUnit.SECONDS)
                assertNull(session.outcome.failure)
            } finally {
                stopped.countDown()
                session.closeTransport()
            }
        }
    }

    @Test(timeout = 15000) fun actualPeerAdmissionMutationThenFalseOrThrowIsNeverObservedAsSuccess() {
        for (throwsAfterMutation in listOf(false, true)) runSession { server, harness, link ->
            val mutated = CountDownLatch(1)
            val release = CountDownLatch(1)
            val owner = Mockito.spy(dev.redrain.cast.diagnostics.SenderTelemetrySession(true, {}))
            val observation = SenderIntakeObservation()
            Mockito.doAnswer { invocation ->
                assertTrue(invocation.callRealMethod() as Boolean)
                mutated.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                if (throwsAfterMutation) throw IllegalStateException("modeled mutation then throw")
                false
            }.`when`(owner).acceptPeer(Mockito.any(ByteArray::class.java) ?: byteArrayOf())
            val peer = CompletableFuture.runAsync {
                attachPeer(server, harness, telemetry = true) { control, _, _ ->
                    Wire.write(control.outputStream, SenderIntakeObservationTest.status().copy(session = ID))
                    check(mutated.await(3, TimeUnit.SECONDS))
                    check(release.await(3, TimeUnit.SECONDS))
                }
            }
            try {
                negotiate(link, harness, telemetry = true)
                harness.prepare(link)
                harness.useTelemetry(owner)
                harness.observeIntake(observation, link, owner)
                assertTrue(mutated.await(3, TimeUnit.SECONDS))
                assertNull(observation.poll())
                release.countDown()
                peer.get(3, TimeUnit.SECONDS)
                observation.readerSettlement.get(3, TimeUnit.SECONDS)
                assertTrue(observation.failed)
                assertNull(observation.poll())
            } finally {
                release.countDown()
                peer.get(3, TimeUnit.SECONDS)
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", owner)
                owner.finish()
                observation.endProducer(false)
            }
        }
    }

    @Test(timeout = 15_000) fun blockedLiveResponseConsentDoesNotBlockHeartbeatOrRecovery() {
        runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val start = CountDownLatch(1)
            val pong = CountDownLatch(1)
            val recovery = CountDownLatch(1)
            val block = java.util.concurrent.atomic.AtomicBoolean(false)
            val telemetry = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, {})
            telemetry.configureLiveDiagnostics({}, dev.redrain.cast.diagnostics.LiveTrackApplicability("enabled", "disabled")) { null }
            val bridge = telemetry.openLiveDiagnostics(ID) {
                if (block.get()) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                true
            }
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, video, _ ->
                    val config = Wire.read(video.inputStream)
                    assertEquals(Wire.STREAM_CONFIG, config.type)
                    assertEquals(1, config.json().getInt("incarnation"))
                    Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 1, -1,
                        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    check(start.await(3, TimeUnit.SECONDS))
                    Wire.write(control.outputStream, Wire.control(Wire.STATUS, ID,
                        Wire.obj("state" to "session-live-diagnostic", "message" to "metadata")))
                    check(entered.await(3, TimeUnit.SECONDS))
                    repeat(2) {
                        Wire.write(control.outputStream, Wire.control(Wire.STATUS, ID,
                            Wire.obj("state" to "session-live-diagnostic", "message" to "metadata")))
                    }
                    Wire.write(control.outputStream, Wire.control(Wire.PING, ID, Wire.obj("nonce" to 123)))
                    Wire.write(control.outputStream, Wire.control(Wire.STATUS, ID,
                        Wire.obj("state" to "stream-recovery-request", "message" to "test",
                            "track" to 1, "generation" to 1, "incarnation" to 1)))
                    while (true) {
                        val message = Wire.read(control.inputStream)
                        if (message.type == Wire.PONG && message.json().getInt("nonce") == 123) {
                            pong.countDown()
                            break
                        }
                    }
                    assertEquals(-1, video.inputStream.read())
                    recovery.countDown()
                }
            }
            try {
                negotiate(link, session)
                session.prepare(link)
                session.useTelemetry(telemetry)
                session.configureV4Video()
                session.startWorkers()
                block.set(true)
                start.countDown()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertTrue(pong.await(3, TimeUnit.SECONDS))
                assertTrue(recovery.await(3, TimeUnit.SECONDS))
                release.countDown()
                val error = assertThrows(dev.redrain.cast.diagnostics.DiagnosticError::class.java) {
                    bridge.fetch(0, null, 0)
                }
                assertEquals("RESPONSE_DROPPED", error.code)
            } finally {
                release.countDown()
                peer.get(4, TimeUnit.SECONDS)
                telemetry.closeLiveDiagnostics(bridge)
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
            }
        }
    }

    @Test fun expensiveVideoTraceSnapshotDoesNotBlockWatchdogAndForcedDumpIsRetained() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val forced = CountDownLatch(1)
        val trace = Mockito.mock(VideoFrameTrace::class.java)
        Mockito.doAnswer {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS))
            null
        }.`when`(trace).takeCompleted(false)
        Mockito.doAnswer { forced.countDown(); null }.`when`(trace).takeCompleted(true)
        val sender = SenderSession(Mockito.mock(Context::class.java), Settings(),
            ReceiverTarget("127.0.0.1", 7007), {}, {}, diagnostic = {})
        SenderSession::class.java.getDeclaredField("frameTrace").apply { isAccessible = true }.set(sender, trace)
        val dump = SenderSession::class.java.getDeclaredMethod("dumpVideoTrace", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            val began = System.nanoTime()
            dump.invoke(sender, false)
            assertTrue(System.nanoTime() - began < 500_000_000L)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            dump.invoke(sender, true)
            assertEquals(1L, forced.count)
            release.countDown()
            assertTrue(forced.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            (SenderSession::class.java.getDeclaredField("timer").apply { isAccessible = true }
                .get(sender) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
        }
    }

    @Test fun streamingStatusRequiresBothTracksAndIsPublishedOnlyOnTransitions() {
        val statuses = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sender = SenderSession(Mockito.mock(Context::class.java), Settings(),
            ReceiverTarget("127.0.0.1", 7007), statuses::add, {}, diagnostic = {})
        fun field(name: String) = SenderSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        val stateChanged = SenderSession::class.java.getDeclaredMethod("recoveryStateChanged", String::class.java)
            .apply { isAccessible = true }
        val written = SenderSession::class.java.getDeclaredMethod("writeCompleted", Wire.Message::class.java)
            .apply { isAccessible = true }
        val clock = AtomicLong(1_000_000_000)
        val mux = field("mux").get(sender) as MediaBudget
        val recovery = StreamRecoverySender(ID, mux, clock::get,
            stateChanged = { stateChanged.invoke(sender, it) })
        field("session").setLong(sender, ID)
        field("recovery").set(sender, recovery)
        fun finish(track: Int) {
            val message = checkNotNull(mux.pollLane(track, 1))
            mux.beginWrite(message)
            written.invoke(sender, message)
            mux.endWrite(message)
        }
        fun video(pts: Long) = Wire.Message(Wire.VIDEO_FRAME, 1, ID, 1, 1, pts,
            byteArrayOf(0, 0, 0, 1, 0x65, 1))
        fun audio(pts: Long) = Wire.Message(Wire.AUDIO_PACKET, 0, ID, 2, 1, pts, ByteArray(3840))
        try {
            recovery.config(1, 1, Wire.obj("codec" to "h264"))
            recovery.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
            for (track in 1..2) { finish(track); mux.ready(track, 1) }
            recovery.ready()
            recovery.packet(audio(1_000_000))
            recovery.packet(video(1_000_000))
            finish(1)
            recovery.keyProved(1, 1_000_000)
            recovery.completed(1, 1, 1_000_000)
            assertEquals(0, statuses.count { it == "Streaming" })
            finish(2)
            assertEquals(1, statuses.count { it == "Streaming" })
            val publication = field("streamingPublication").get(sender)
            val publish = SenderSession::class.java.getDeclaredMethod("publishStreaming").apply { isAccessible = true }
            val completed = CountDownLatch(1)
            synchronized(publication) {
                val writer = thread {
                    publish.invoke(sender)
                    completed.countDown()
                }
                assertTrue("already-playing publication must not acquire the monitor",
                    completed.await(2, TimeUnit.SECONDS))
                writer.join(2000)
            }
            recovery.packet(audio(1_020_000)); finish(2)
            recovery.packet(video(1_020_000)); finish(1)
            assertEquals(1, statuses.count { it == "Streaming" })

            recovery.request(1, 1)
            val delayedBeginEntered = CountDownLatch(1)
            val releaseBegin = CountDownLatch(1)
            val delayedBegin = CompletableFuture.runAsync {
                delayedBeginEntered.countDown()
                check(releaseBegin.await(2, TimeUnit.SECONDS))
                stateChanged.invoke(sender, "event=STREAM_RECOVERY_BEGIN track=1 reason=delayed generation=2")
            }
            assertTrue(delayedBeginEntered.await(2, TimeUnit.SECONDS))
            finish(1); mux.ready(1, 2); recovery.ready()
            recovery.packet(video(1_030_000)); finish(1)
            recovery.keyProved(2, 1_030_000)
            recovery.completed(1, 2, 1_030_000)
            assertEquals(2, statuses.count { it == "Streaming" })
            releaseBegin.countDown()
            delayedBegin.get(2, TimeUnit.SECONDS)
            assertEquals("Streaming", statuses.last())
            recovery.packet(video(1_040_000)); finish(1)
            assertEquals(2, statuses.count { it == "Streaming" })
            synchronized(publication) { field("playing").setBoolean(sender, false) }
            val start = CountDownLatch(1)
            val writers = (1..2).map {
                CompletableFuture.runAsync {
                    check(start.await(2, TimeUnit.SECONDS))
                    publish.invoke(sender)
                }
            }
            start.countDown()
            writers.forEach { it.get(2, TimeUnit.SECONDS) }
            assertEquals(3, statuses.count { it == "Streaming" })
        } finally {
            (field("timer").get(sender) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
        }
    }

    @Test(timeout = 15_000) fun recoveryCompletionBetweenBeginCheckAndPlayingClearIsPublished() {
        val statuses = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sender = SenderSession(Mockito.mock(Context::class.java), Settings().apply { audio = false },
            ReceiverTarget("127.0.0.1", 7007), statuses::add, {}, diagnostic = {})
        fun field(name: String) = SenderSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        val stateChanged = SenderSession::class.java.getDeclaredMethod("recoveryStateChanged", String::class.java)
            .apply { isAccessible = true }
        val written = SenderSession::class.java.getDeclaredMethod("writeCompleted", Wire.Message::class.java)
            .apply { isAccessible = true }
        val mux = field("mux").get(sender) as MediaBudget
        val recovery = Mockito.spy(StreamRecoverySender(ID, mux, { 1_000_000_000L }, withAudio = false,
            stateChanged = { stateChanged.invoke(sender, it) }))
        val pauseBegin = java.util.concurrent.atomic.AtomicBoolean()
        val checkedInactive = CountDownLatch(1)
        val releaseBegin = CountDownLatch(1)
        Mockito.doAnswer { invocation ->
            val streaming = invocation.callRealMethod() as Boolean
            if (pauseBegin.compareAndSet(true, false)) {
                check(!streaming)
                checkedInactive.countDown()
                check(releaseBegin.await(5, TimeUnit.SECONDS))
            }
            streaming
        }.`when`(recovery).isStreaming()
        field("session").setLong(sender, ID)
        field("recovery").set(sender, recovery)
        fun finish() {
            val message = checkNotNull(mux.pollLane(1, 1))
            mux.beginWrite(message)
            written.invoke(sender, message)
            mux.endWrite(message)
        }
        fun video(pts: Long) = Wire.Message(Wire.VIDEO_FRAME, 1, ID, 1, 1, pts,
            byteArrayOf(0, 0, 0, 1, 0x65, 1))
        var begin: CompletableFuture<Void>? = null
        try {
            recovery.config(1, 1, Wire.obj("codec" to "h264"))
            finish(); mux.ready(1, 1); recovery.ready()
            recovery.packet(video(1_000_000)); finish()
            recovery.keyProved(1, 1_000_000)
            recovery.completed(1, 1, 1_000_000)
            assertEquals("Streaming", statuses.last())
            val recoveringBefore = statuses.count { it == "Recovering stream" }

            pauseBegin.set(true)
            begin = CompletableFuture.runAsync { recovery.request(1, 1) }
            assertTrue(checkedInactive.await(3, TimeUnit.SECONDS))
            finish(); mux.ready(1, 2); recovery.ready()
            recovery.packet(video(1_030_000)); finish()
            recovery.keyProved(2, 1_030_000)
            recovery.completed(1, 2, 1_030_000)
            assertTrue(recovery.isStreaming())
            assertTrue(field("playing").getBoolean(sender))
            assertEquals(1, statuses.count { it == "Streaming" })

            releaseBegin.countDown()
            begin.get(3, TimeUnit.SECONDS)
            assertEquals("Streaming", statuses.last())
            assertTrue(field("playing").getBoolean(sender))
            assertEquals(recoveringBefore, statuses.count { it == "Recovering stream" })
            assertEquals(2, statuses.count { it == "Streaming" })
        } finally {
            releaseBegin.countDown()
            try { begin?.get(3, TimeUnit.SECONDS) }
            finally {
                (field("timer").get(sender) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
            }
        }
    }

    @Test(timeout = 30_000) fun stopAndReadyCommitShareStartupOutcomeBoundary() {
        for (mode in listOf("before_ready", "before_commit", "ready_first")) {
            val stopFirst = mode != "ready_first"
            val arms = dev.redrain.cast.diagnostics.DiagnosticAccess.arms
            val recorder = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val stopStarted = CountDownLatch(1)
            val senderRef = AtomicReference<SenderSession>()
            val tasks = java.util.concurrent.Executors.newFixedThreadPool(2)
            arms.revoke()
            recorder.grantConsent()
            val pair = arms.start("collector", setOf("session"), setOf("session"), 20_000, 100)
            val blocked = {
                entered.countDown()
                check(release.await(6, TimeUnit.SECONDS))
            }
            try {
                org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
                    proxyRecorder = dev.redrain.cast.diagnostics.DiagnosticRecorder(),
                    proxyBeforeReady = if (mode == "before_ready") blocked else ({})).use { receiver ->
                    receiver.start()
                    val run = tasks.submit {
                        Mockito.mockConstruction(ProjectionCapture::class.java) { capture, _ ->
                            Mockito.`when`(capture.validate(Mockito.any(Settings::class.java) ?: Settings()))
                                .thenAnswer { it.arguments[0] }
                        }.use { captures ->
                            Mockito.mockStatic(android.util.Log::class.java).use {
                                val sender = SenderSession(Mockito.mock(Context::class.java),
                                    Settings().apply { audio = false },
                                    ReceiverTarget("127.0.0.1", receiver.listeningPort), {}, {}, {},
                                    diagnosticBeforeReadyCommit = if (mode == "before_commit") blocked else ({}),
                                    diagnosticAfterReadyCheck = if (mode == "ready_first") blocked else ({}))
                                sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                                senderRef.set(sender)
                                sender.run()
                                if (stopFirst) Mockito.verify(captures.constructed().single(), Mockito.never())
                                    .start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
                                        Mockito.any(ScrcpyAdapter.Sink::class.java) ?: sender)
                            }
                        }
                    }
                    assertTrue(entered.await(8, TimeUnit.SECONDS))
                    val stop = tasks.submit { stopStarted.countDown(); checkNotNull(senderRef.get()).stop() }
                    assertTrue(stopStarted.await(3, TimeUnit.SECONDS))
                    if (stopFirst) stop.get(3, TimeUnit.SECONDS)
                    else assertFalse(stop.isDone)
                    release.countDown()
                    stop.get(3, TimeUnit.SECONDS)
                    run.get(7, TimeUnit.SECONDS)
                    val status = arms.status("collector", pair.getString("pairId"))
                    if (stopFirst) {
                        assertEquals("setup_failed", status.getString("endReason"))
                        assertTrue(status.isNull("receiverCaptureId"))
                        assertTrue(status.isNull("bootstrap"))
                        assertTrue(status.toString(), status.isNull("setupFailure"))
                    } else {
                        assertFalse(status.isNull("receiverCaptureId"))
                        assertTrue(status.getJSONObject("bootstrap").getBoolean("complete"))
                        assertNotEquals("setup_failed", status.optString("endReason"))
                    }
                }
            } finally { release.countDown(); tasks.shutdownNow(); arms.revoke() }
        }
    }

    @Test(timeout = 15_000) fun fatalControlBeforeReadyCommitRetainsSetupCauseAndDoesNotStartMedia() {
        val arms = dev.redrain.cast.diagnostics.DiagnosticAccess.arms
        val recorder = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failed = CountDownLatch(1)
        val control = AtomicReference<Socket>()
        val acceptedSession = AtomicLong()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        arms.revoke()
        recorder.grantConsent()
        val id = arms.start("collector", setOf("session"), setOf("session"), 20_000, 100).getString("pairId")
        val secret = "private-control-detail-192.0.2.1"
        try {
            org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
                proxyRecorder = dev.redrain.cast.diagnostics.DiagnosticRecorder(), v4ControlWriteForTests = { socket, message ->
                    org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
                    if (message.type == org.screencopy.receiver.protocol.Type.SESSION_ACCEPT) {
                        acceptedSession.set(message.session)
                        control.set(socket)
                    }
                }).use { receiver ->
                receiver.start()
                val run = executor.submit {
                    Mockito.mockConstruction(ProjectionCapture::class.java) { capture, _ ->
                        Mockito.`when`(capture.validate(Mockito.any(Settings::class.java) ?: Settings()))
                            .thenAnswer { it.arguments[0] }
                    }.use { captures ->
                      Mockito.mockStatic(android.util.Log::class.java).use {
                        val sender = SenderSession(Mockito.mock(Context::class.java), Settings().apply { audio = false },
                            ReceiverTarget("127.0.0.1", receiver.listeningPort), {}, {}, {
                                if (it.startsWith("sender_session_failure ")) failed.countDown()
                            }, diagnosticBeforeReadyCommit = {
                                ready.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            })
                        sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                        sender.run()
                        Mockito.verify(captures.constructed().single(), Mockito.never())
                            .start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
                                Mockito.any(ScrcpyAdapter.Sink::class.java) ?: sender)
                      }
                    }
                }
                assertTrue(ready.await(7, TimeUnit.SECONDS))
                org.screencopy.receiver.protocol.Wire.write(checkNotNull(control.get()).outputStream,
                    org.screencopy.receiver.protocol.Message.json(org.screencopy.receiver.protocol.Type.ERROR,
                        JSONObject().put("code", "PROTOCOL").put("message", secret).put("fatal", true),
                        acceptedSession.get()))
                assertTrue("control failure was not retained", failed.await(3, TimeUnit.SECONDS))
                release.countDown()
                run.get(5, TimeUnit.SECONDS)
                val status = arms.status("collector", id)
                assertEquals("setup_failed", status.getString("endReason"))
                assertEquals("PROTOCOL", status.getJSONObject("setupFailure").getString("code"))
                assertEquals("receiver_control", status.getJSONObject("setupFailure").getString("provenance"))
                assertTrue(status.isNull("receiverCaptureId"))
                val page = arms.fetch("collector", id, 0, 0, 32)
                assertTrue(page.isNull("receiver"))
                assertFalse(status.toString().contains(secret))
                assertFalse(page.toString().contains(secret))
                assertTrue((0 until page.getJSONArray("records").length()).any {
                    page.getJSONArray("records").getJSONObject(it).getJSONObject("record")
                        .optJSONObject("data")?.optString("stage") == "failed"
                })
            }
        } finally { release.countDown(); executor.shutdownNow(); arms.revoke() }
    }

    @Test(timeout = 15_000) fun armedRequestRejectRetainsSanitizedRemoteFirstCauseAndFailureRecord() {
        requestSetupFailure(remoteReject = true)
    }

    @Test(timeout = 15_000) fun armedRequestTimeoutRetainsLocalCauseAndFailureRecord() {
        requestSetupFailure(remoteReject = false)
    }

    private fun requestSetupFailure(remoteReject: Boolean) {
        val arms = dev.redrain.cast.diagnostics.DiagnosticAccess.arms
        val recorder = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val statuses = java.util.concurrent.CopyOnWriteArrayList<String>()
        val diagnostics = java.util.concurrent.CopyOnWriteArrayList<String>()
        val secret = "private-token-address-192.0.2.1"
        arms.revoke()
        recorder.grantConsent()
        val pair = arms.start("collector", setOf("session"), setOf("session"), 20_000, 100)
        val id = pair.getString("pairId")
        try {
            org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
                proxyRecorder = dev.redrain.cast.diagnostics.DiagnosticRecorder(), validateRequest = {
                entered.countDown()
                if (remoteReject) throw org.screencopy.receiver.protocol.ProtocolException("PROTOCOL", secret)
                check(release.await(8, TimeUnit.SECONDS))
            }).use { receiver ->
                try {
                    receiver.start()
                    Mockito.mockConstruction(ProjectionCapture::class.java) { capture, _ ->
                        Mockito.`when`(capture.validate(Mockito.any(Settings::class.java) ?: Settings()))
                            .thenAnswer { it.arguments[0] }
                        if (remoteReject) Mockito.doThrow(java.io.IOException("TIMEOUT: cleanup $secret"))
                            .`when`(capture).close()
                    }.use {
                        Mockito.mockStatic(android.util.Log::class.java).use {
                            val sender = SenderSession(Mockito.mock(Context::class.java),
                                Settings().apply { audio = false }, ReceiverTarget("127.0.0.1", receiver.listeningPort),
                                statuses::add, {}, diagnostics::add,
                                diagnosticSetupTimeoutNs = if (remoteReject) 5_000_000_000L else 500_000_000L)
                            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                            sender.run()
                        }
                    }
                    val status = arms.status("collector", id)
                    assertEquals("status=$status states=$statuses diagnostics=$diagnostics", 0L, entered.count)
                    assertEquals("frozen", status.getString("state"))
                    assertEquals("setup_failed", status.getString("endReason"))
                    assertEquals("request", status.getString("setupStage"))
                    val failure = status.getJSONObject("setupFailure")
                    assertEquals(if (remoteReject) "PROTOCOL" else "TIMEOUT", failure.getString("code"))
                    assertEquals(if (remoteReject) "receiver_control" else "sender_local", failure.getString("provenance"))
                    assertEquals(if (remoteReject) "receiver_reported" else "timeout", failure.getString("reason"))
                    assertTrue(status.isNull("receiverCaptureId"))
                    assertEquals("unknown", status.getJSONObject("receiverRole").getString("ownershipCleanup"))
                    val page = arms.fetch("collector", id, 0, 0, 32)
                    assertTrue(page.getBoolean("setupFailureAvailable"))
                    assertFalse(page.has("setupFailure"))
                    assertTrue(page.isNull("receiver"))
                    val records = page.getJSONArray("records")
                    assertTrue((0 until records.length()).any {
                        records.getJSONObject(it).getJSONObject("record").optJSONObject("data")
                            ?.optString("stage") == "failed"
                    })
                    assertFalse(status.toString().contains(secret))
                    assertFalse(page.toString().contains(secret))
                    assertEquals(failure.toString(), arms.status("collector", id).getJSONObject("setupFailure").toString())
                } finally { release.countDown() }
            }
        } finally {
            release.countDown()
            arms.revoke()
        }
    }

    @Test(timeout = 15_000) fun recoveredReceiverLaneRetainsLaterTimeoutInSenderReport() {
        val retired = CountDownLatch(1)
        val reconstructed = CountDownLatch(1)
        val constructions = AtomicInteger()
        val frames = java.util.concurrent.CopyOnWriteArrayList<org.screencopy.receiver.protocol.Message>()
        val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val finished = CountDownLatch(1)
        val errorWritten = CountDownLatch(1)
        org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
            videoFactory = { _, _, _, _ ->
                val player = Mockito.mock(org.screencopy.receiver.media.VideoPlayer::class.java)
                Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
                Mockito.doAnswer {
                    dev.redrain.cast.diagnostics.TelemetryRegistry.event("receiver", ID,
                        dev.redrain.cast.diagnostics.DiagnosticKind.SESSION.ordinal + 1,
                        dev.redrain.cast.diagnostics.DiagnosticStage.COMPLETE.ordinal, 1, 1, 992)
                    null
                }.`when`(player).close()
                if (constructions.incrementAndGet() == 2) reconstructed.countDown()
                player
            }, v4RetiredForTests = { track, incarnation ->
                if (track == 1 && incarnation == 1) retired.countDown()
            },
            v4ControlWriteForTests = { socket, message ->
                frames.add(message)
                org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
                if (message.type == org.screencopy.receiver.protocol.Type.ERROR) errorWritten.countDown()
            }).use { receiver ->
            receiver.start()
            ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort)).use { link ->
                Harness(receiver.listeningPort).use { session ->
                    val telemetry = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                        storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
                    try {
                        link.connect()
                        val request = videoOnlyRequest(link)
                        link.selectSessionTelemetry(request)
                        link.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
                        val acceptance = link.receive()
                        assertTrue(link.acceptedSessionTelemetry(acceptance.json()))
                        installReadyV4Video(link, session, acceptance)
                        session.prepare(link)
                        session.useTelemetry(telemetry)
                        session.startWorkers()
                        session.videoTransport().retire(1, EOFException("modeled media EOF"))
                        assertTrue(retired.await(3, TimeUnit.SECONDS))
                        assertTrue(reconstructed.await(3, TimeUnit.SECONDS))
                        assertTrue("sender did not process replacement READY",
                            session.recoveredVideoReady.await(3, TimeUnit.SECONDS))
                        assertNull(session.outcome.failure)
                        session.sender.captureFailed(java.io.IOException("TIMEOUT: session control failure"))
                        session.sender.retireTransport()
                        assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
                        assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
                        assertTrue(telemetry.finish(session.cleanupSucceeded()))
                        assertTrue(finished.await(3, TimeUnit.SECONDS))
                        assertTrue("receiver terminal ERROR must be written", errorWritten.await(3, TimeUnit.SECONDS))
                        val terminal = frames.single { it.type == org.screencopy.receiver.protocol.Type.ERROR }
                        assertEquals("TIMEOUT", terminal.json().getString("code"))
                        val final = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(
                            frames[frames.indexOf(terminal) - 1].payload, "receiver")
                        assertTrue(final.final)
                        assertTrue(final.events.any { it.value == 992L })
                        assertEquals(final.sequence.toString(), terminal.json().getString("finalSeq"))
                        val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                        assertTrue(report.getBoolean("receiverComplete"))
                        assertEquals(final.sequence.toString(),
                            report.getJSONObject("receiver").getString("terminalSequence"))
                    } finally {
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
                        telemetry.finish()
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun zAcceptedFatalPathsSealAfterCleanupAndPreserveTerminalMetadataInSenderReport() =
        withIsolatedNativeAttempts {
            for ((peerFatal, cleanupMode) in listOf(true to 0, false to 0, false to 1))
                acceptedFatalRetirement(peerFatal, cleanupMode)
        }

    @Test(timeout = 20_000) fun negotiatedFatalRetirementReportsPendingReceiverCleanup() {
        acceptedFatalRetirement(peerFatal = true, cleanupMode = 3)
        acceptedFatalRetirement(peerFatal = false, cleanupMode = 3)
    }

    @Test(timeout = 20_000) fun negotiatedFatalCleanupTimeoutRemainsReachableAfterQueuedErrorWrite() {
        acceptedFatalRetirement(peerFatal = true, cleanupMode = 2, delayTerminal = true)
    }

    @Test(timeout = 15_000) fun negotiatedControlTimeoutReportsPendingFatalRetirement() {
        acceptedFatalRetirement(peerFatal = true, cleanupMode = 3, recoveryDeadline = true)
    }

    @Test(timeout = 20_000) fun scheduledWatchdogClosesSilentFatalControlWhileCaptureCleanupBlocks() {
        runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val errorReceived = CountDownLatch(1)
            val retired = CountDownLatch(1)
            val owner = Mockito.mock(ProjectionOwner::class.java)
            val codec = Mockito.mock(android.media.MediaCodec::class.java)
            val captureRef = AtomicReference<ProjectionCapture>()
            val captureOwned = CountDownLatch(1)
            val capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, session.sender::captureFailed,
                videoStartForTests = { _, _, _ ->
                    ProjectionCapture::class.java.getDeclaredField("video").apply { isAccessible = true }
                        .set(captureRef.get(), codec)
                    captureOwned.countDown()
                    CountDownLatch(1).await()
                })
            captureRef.set(capture)
            capture.start(Settings().apply { audio = false }, ID, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(captureOwned.await(2, TimeUnit.SECONDS))
            SenderSession::class.java.getDeclaredField("backend").apply { isAccessible = true }.set(session.sender, capture)
            Mockito.doAnswer {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                null
            }.`when`(owner).detach()
            val peer = CompletableFuture.supplyAsync {
                var elapsed = -1L
                attachPeer(server, session, v2 = true) { control, _, _ ->
                    control.soTimeout = 12_000
                    assertEquals(Wire.ERROR, terminal(control).type)
                    val started = System.nanoTime()
                    errorReceived.countDown()
                    assertEquals(-1, control.inputStream.read())
                    elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                }
                elapsed
            }
            try {
                negotiate(link, session)
                session.prepare(link)
                SenderSession::class.java.getDeclaredField("telemetryNegotiated").apply { isAccessible = true }
                    .setBoolean(session.sender, true)
                session.startWorkers()
                session.sender.captureFailed(java.io.IOException("TIMEOUT: session control failure"))
                session.sender.startWatchdog()
                val retiring = CompletableFuture.runAsync {
                    try { session.sender.retireTransport() } finally { retired.countDown() }
                }
                assertTrue("Capture cleanup did not begin", entered.await(3, TimeUnit.SECONDS))
                assertTrue("Fatal ERROR was not written", errorReceived.await(3, TimeUnit.SECONDS))
                val elapsed = peer.get(9500, TimeUnit.MILLISECONDS)
                assertTrue("Response budget closed too early: $elapsed ms", elapsed >= 7000)
                assertTrue("Response budget was not enforced: $elapsed ms", elapsed < 9000)
                retiring.get(3, TimeUnit.SECONDS)
                assertEquals(0L, retired.count)
                Mockito.verify(codec, Mockito.never()).release()
                assertFalse(session.cleanupSucceeded())
                assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
                release.countDown()
                capture.close()
                Mockito.verify(owner, Mockito.times(1)).detach()
                Mockito.verify(codec, Mockito.times(1)).release()
            } finally {
                release.countDown()
            }
        }
    }

    @Test(timeout = 10_000) fun scheduledProgressWatchdogClosesLegacyControlAndDoesNotBlockTimerOnCaptureFailure() {
        runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val timerAvailable = CountDownLatch(1)
            val retired = CountDownLatch(1)
            val owner = Mockito.mock(ProjectionOwner::class.java)
            val codec = Mockito.mock(android.media.MediaCodec::class.java)
            val captureRef = AtomicReference<ProjectionCapture>()
            val captureOwned = CountDownLatch(1)
            val codecReleased = CountDownLatch(1)
            val capture = ProjectionCapture(Mockito.mock(Context::class.java), owner, session.sender::captureFailed,
                videoStartForTests = { _, _, _ ->
                    ProjectionCapture::class.java.getDeclaredField("video").apply { isAccessible = true }
                        .set(captureRef.get(), codec)
                    ProjectionCapture::class.java.getDeclaredField("videoStarted").apply { isAccessible = true }
                        .setBoolean(captureRef.get(), true)
                    captureOwned.countDown()
                    CountDownLatch(1).await()
                })
            captureRef.set(capture)
            capture.start(Settings().apply { audio = false }, ID, Mockito.mock(ScrcpyAdapter.Sink::class.java))
            assertTrue(captureOwned.await(2, TimeUnit.SECONDS))
            SenderSession::class.java.getDeclaredField("backend").apply { isAccessible = true }.set(session.sender, capture)
            Mockito.doAnswer {
                entered.countDown()
                check(release.await(7, TimeUnit.SECONDS))
                null
            }.`when`(owner).detach()
            // A failed detach must fence the encoder. Exercise a recoverable stop failure
            // instead, so this test can also require the actual eventual native release.
            Mockito.doThrow(IllegalStateException("controlled platform failure")).`when`(codec).stop()
            Mockito.doAnswer { codecReleased.countDown(); null }.`when`(codec).release()
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, _, _ ->
                    try {
                        while (true) {
                            val message = Wire.read(control.inputStream)
                            if (message.type == Wire.PING) Wire.write(control.outputStream,
                                Wire.control(Wire.PONG, ID, Wire.obj("nonce" to message.json().getInt("nonce"))))
                        }
                    } catch (_: EOFException) { }
                }
            }
            try {
                negotiate(link, session)
                session.prepare(link)
                session.startWorkers()
                SenderSession::class.java.getDeclaredField("phaseDeadline").apply { isAccessible = true }
                    .setLong(session.sender, System.nanoTime() - 1)
                session.sender.startWatchdog()
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                peer.get(2, TimeUnit.SECONDS)
                assertTrue(session.linkClosed())
                val timer = SenderSession::class.java.getDeclaredField("timer").apply { isAccessible = true }
                    .get(session.sender) as java.util.concurrent.ScheduledExecutorService
                timer.execute { timerAvailable.countDown() }
                assertTrue("Capture cleanup must not occupy the watchdog executor", timerAvailable.await(1, TimeUnit.SECONDS))
                val retiring = CompletableFuture.runAsync {
                    try { session.sender.retireTransport() } finally { retired.countDown() }
                }
                assertEquals(1L, retired.count)
                release.countDown()
                retiring.get(3, TimeUnit.SECONDS)
                assertTrue("Native encoder release did not complete", codecReleased.await(2, TimeUnit.SECONDS))
                assertFalse(session.cleanupSucceeded())
                assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
                assertTrue(session.diagnostics.any { it.contains("stop_origin=CLEANUP") })
                Mockito.verify(owner, Mockito.times(1)).detach()
                Mockito.verify(codec, Mockito.times(1)).stop()
                Mockito.verify(codec, Mockito.times(1)).release()
            } finally { release.countDown() }
        }
    }

    private fun acceptedFatalRetirement(peerFatal: Boolean, cleanupMode: Int, delayTerminal: Boolean = false,
                                        recoveryDeadline: Boolean = false) {
            val expectedCode = if (recoveryDeadline) "TIMEOUT" else if (peerFatal) "AUDIO_FAILED" else "PROTOCOL"
            val frames = java.util.concurrent.CopyOnWriteArrayList<org.screencopy.receiver.protocol.Message>()
            val receiverStatus = java.util.concurrent.CopyOnWriteArrayList<String>()
            val release = CountDownLatch(1)
            val retired = CountDownLatch(1)
            val nativeRetired = CountDownLatch(1)
            val cleanupEntered = CountDownLatch(1)
            val terminalEntered = CountDownLatch(1)
            val terminalRelease = CountDownLatch(1)
            val retirementDone = CountDownLatch(1)
            val player = Mockito.mock(org.screencopy.receiver.media.VideoPlayer::class.java)
            Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
            Mockito.doAnswer {
                cleanupEntered.countDown()
                if (cleanupMode in 2..3) check(release.await(12, TimeUnit.SECONDS))
                retired.countDown()
                dev.redrain.cast.diagnostics.TelemetryRegistry.event("receiver", ID,
                    dev.redrain.cast.diagnostics.DiagnosticKind.SESSION.ordinal + 1,
                    dev.redrain.cast.diagnostics.DiagnosticStage.COMPLETE.ordinal, 1, 1, 991)
                if (cleanupMode == 1) throw IllegalStateException("controlled cleanup failure")
                null
            }.`when`(player).close()
            org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
                onStatus = { state, detail -> receiverStatus.add("$state: $detail") },
                videoFactory = { _, _, _, _ -> player },
                v4RetiredForTests = { track, incarnation ->
                    if (track == 1 && incarnation == 1) nativeRetired.countDown()
                },
                v4ControlWriteForTests = { socket, message ->
                    if (message.type == org.screencopy.receiver.protocol.Type.ERROR)
                        receiverStatus.add("ERROR ${message.json()}")
                    frames.add(message)
                    org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
                }).use { receiver ->
                try {
                    receiver.start()
                    ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort)).use { rawLink ->
                        val link = if (delayTerminal) Mockito.spy(rawLink) else rawLink
                        if (delayTerminal) Mockito.doAnswer { invocation ->
                            val message = invocation.getArgument<Wire.Message>(0)
                            if (message.type == Wire.ERROR) {
                                terminalEntered.countDown()
                                check(terminalRelease.await(5, TimeUnit.SECONDS))
                            }
                            invocation.callRealMethod()
                        }.`when`(link).send(Mockito.any(Wire.Message::class.java)
                            ?: Wire.control(Wire.PING, ID, Wire.obj("nonce" to 0)))
                        Harness(receiver.listeningPort).use { session ->
                            val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
                            val finished = CountDownLatch(1)
                            val telemetry = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                                storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
                            try {
                                link.connect()
                                val request = videoOnlyRequest(link)
                                link.selectSessionTelemetry(request)
                                link.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
                                val acceptance = link.receive()
                                assertTrue(link.acceptedSessionTelemetry(acceptance.json()))
                                installReadyV4Video(link, session, acceptance)
                                session.prepare(link)
                                session.useTelemetry(telemetry)
                                session.startWorkers()
                                if (recoveryDeadline) {
                                    session.sender.captureFailed(java.io.IOException("TIMEOUT: session control failure"))
                                } else if (peerFatal) session.sender.captureFailed(
                                    java.io.IOException("AUDIO_FAILED: controlled sender failure"))
                                else {
                                    session.sendInvalidV4Identity()
                                    assertTrue(cleanupEntered.await(2, TimeUnit.SECONDS))
                                }
                                val retiring = CompletableFuture.runAsync {
                                    try {
                                        if (!peerFatal && !recoveryDeadline)
                                            check(session.receiverReleased.await(8, TimeUnit.SECONDS))
                                        session.sender.retireTransport()
                                    }
                                    finally { retirementDone.countDown() }
                                }
                                if (delayTerminal) {
                                    assertTrue(terminalEntered.await(2, TimeUnit.SECONDS))
                                    assertFalse("Queued ERROR must retain its separate frame budget",
                                        retirementDone.await(2200, TimeUnit.MILLISECONDS))
                                    session.tickWatchdog()
                                    assertFalse(session.linkClosed())
                                    terminalRelease.countDown()
                                }
                                assertTrue(cleanupEntered.await(2, TimeUnit.SECONDS))
                                if (cleanupMode == 3) {
                                    if (retiring.isCompletedExceptionally) retiring.get(1, TimeUnit.SECONDS)
                                    assertFalse("Actual retirement must wait for receiver cleanup within its bound; " +
                                        "receiver=$receiverStatus; sender=${session.diagnostics}",
                                        retirementDone.await(1, TimeUnit.SECONDS))
                                }
                                retiring.get(9, TimeUnit.SECONDS)
                                assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
                                assertEquals(expectedCode,
                                    SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
                                assertTrue("A fatal cast must not invent sender cleanup failure", session.cleanupSucceeded())
                                assertTrue(telemetry.finish(session.cleanupSucceeded()))
                                assertTrue(finished.await(3, TimeUnit.SECONDS))
                                val terminal = frames.last { it.type == org.screencopy.receiver.protocol.Type.ERROR }
                                assertEquals(expectedCode,
                                    terminal.json().getString("code"))
                                val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                                val remote = report.getJSONObject("receiver")
                                assertEquals(receiverStatus.toString(), cleanupMode == 0,
                                    remote.getBoolean("cleanupSucceeded"))
                                assertEquals(cleanupMode == 0, report.getBoolean("receiverComplete"))
                                assertTrue(report.getJSONObject("sender").getBoolean("cleanupSucceeded"))
                                if (cleanupMode in 2..3) {
                                    assertEquals(1L, retired.count)
                                    assertEquals(1L, nativeRetired.count)
                                    assertTrue(terminal.json().isNull("finalSeq"))
                                    assertEquals("UNAVAILABLE", terminal.json().getString("finalSkipReason"))
                                    assertEquals("UNAVAILABLE", remote.getString("finalSkipReason"))
                                    val batches = frames.take(frames.indexOf(terminal)).filter {
                                        it.type == org.screencopy.receiver.protocol.Type.STATUS &&
                                            it.json().optString("state") == "session-telemetry"
                                    }.map { dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(it.payload) }
                                    assertFalse("Pending native cleanup must not seal a final", batches.any { it.final })
                                    assertFalse(batches.any { batch -> batch.events.any { it.value == 991L } })
                                    release.countDown()
                                    assertTrue("The retained owner must eventually complete cleanup",
                                        retired.await(3, TimeUnit.SECONDS))
                                    assertTrue("Late successful native cleanup must settle ownership",
                                        nativeRetired.await(3, TimeUnit.SECONDS))
                                } else {
                                    assertEquals(0L, retired.count)
                                    val index = frames.indexOf(terminal)
                                    val final = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(frames[index - 1].payload)
                                    assertTrue(final.final)
                                    assertTrue(final.events.any { it.value == 991L })
                                    assertEquals(final.sequence.toString(), remote.getString("finalSequence"))
                                    assertEquals(final.sequence.toString(), remote.getString("terminalSequence"))
                                }
                            } finally {
                                terminalRelease.countDown()
                                release.countDown()
                                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
                                telemetry.finish()
                            }
                        }
                    }
                } finally { terminalRelease.countDown(); release.countDown() }
            }
    }

    private fun withIsolatedNativeAttempts(block: () -> Unit) {
        val process = ReceiverV4NativeAttempts.process
        @Suppress("UNCHECKED_CAST")
        val slots = ReceiverV4NativeAttempts::class.java.getDeclaredField("slots")
            .apply { isAccessible = true }.get(process) as
            Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>>
        val previous = slots.copyOf()
        previous.forEach { slot ->
            slot.get()?.let { attempt ->
                attempt.await(TimeUnit.SECONDS.toNanos(2))
                assertTrue("Previous native attempt did not settle: track=${attempt.track} " +
                    "failure=${attempt.cleanupFailure()}", attempt.settled())
                assertNull(slot.get())
            }
        }
        slots.indices.forEach { slots[it] = AtomicReference() }
        try {
            block()
        } finally {
            slots.forEach { slot ->
                slot.get()?.let { attempt ->
                    attempt.await(TimeUnit.SECONDS.toNanos(2))
                    assertTrue("Native test attempt did not settle: track=${attempt.track} " +
                        "failure=${attempt.cleanupFailure()}", attempt.settled())
                }
            }
            if (slots.all { it.get()?.settled() != false })
                slots.indices.forEach { slots[it] = previous[it] }
        }
    }

    @Test(timeout = 15_000) fun receiverFinalPreparationTimeoutReachesSavedSenderReport() {
        receiverFinalPreparationTimeoutReachesReport(false)
    }

    @Test(timeout = 15_000) fun fatalFinalPreparationTimeoutReachesSavedSenderReport() {
        receiverFinalPreparationTimeoutReachesReport(true)
    }

    private fun receiverFinalPreparationTimeoutReachesReport(fatal: Boolean) {
        val player = Mockito.mock(org.screencopy.receiver.media.VideoPlayer::class.java)
        Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
        val receiverEvents = java.util.concurrent.ConcurrentLinkedQueue<String>()
        org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
            videoFactory = { _, _, _, _ -> player },
            onStatus = { state, detail ->
                if (state.contains("error", ignoreCase = true) || state.contains("failed", ignoreCase = true))
                    receiverEvents.add("$state: $detail")
            },
            onDiscoveryDiagnostic = {
                if (it.contains("UNOWNED_CONNECTION_FAILURE") || it.contains("TELEMETRY_FINAL_PREPARATION_TIMEOUT"))
                    receiverEvents.add(it)
            },
            v4ControlWriteForTests = { socket, message ->
                if (message.type == org.screencopy.receiver.protocol.Type.ERROR)
                    receiverEvents.add("ERROR writing: ${message.json()}")
                org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
                if (message.type == org.screencopy.receiver.protocol.Type.ERROR)
                    receiverEvents.add("ERROR written")
            }).use { receiver ->
            receiver.start()
            ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort)).use { link ->
                Harness(receiver.listeningPort).use { session ->
                    val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
                    val finished = CountDownLatch(1)
                    val sender = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                        storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val worker = ScheduledThreadPoolExecutor(1)
                    worker.execute { entered.countDown(); release.await() }
                    val blocked = dev.redrain.cast.diagnostics.ReceiverTelemetrySession({ true }, worker = worker)
                    val diagnostics = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
                    diagnostics.grantConsent()
                    val arms = dev.redrain.cast.diagnostics.DiagnosticArmRegistry(diagnostics)
                    val pair = arms.start("collector", setOf("session"), setOf("session"), 10_000, 100)
                        .getString("pairId")
                    val claim = checkNotNull(arms.claim(ID))
                    claim.bootstrapAccepted.set(true)
                    try {
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        link.connect()
                        val request = videoOnlyRequest(link)
                        link.selectSessionTelemetry(request)
                        link.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
                        val acceptance = link.receive()
                        assertTrue(link.acceptedSessionTelemetry(acceptance.json()))
                        installReadyV4Video(link, session, acceptance)
                        val activeField = receiver.javaClass.getDeclaredField("active").apply { isAccessible = true }
                        val connection = (activeField.get(receiver) as AtomicReference<*>).get()
                        val ownerField = checkNotNull(connection).javaClass.getDeclaredField("telemetry").apply { isAccessible = true }
                        val old = ownerField.get(connection) as dev.redrain.cast.diagnostics.ReceiverTelemetrySession
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", old)
                        old.requestFinal(false, System.nanoTime())
                        ownerField.set(connection, blocked)
                        dev.redrain.cast.diagnostics.TelemetryRegistry.beginReceiver(ID, blocked)
                        session.prepare(link)
                        session.useTelemetry(sender)
                        dev.redrain.cast.diagnostics.TelemetryRegistry.event("sender", ID,
                            dev.redrain.cast.diagnostics.DiagnosticKind.SESSION.ordinal + 1,
                            dev.redrain.cast.diagnostics.DiagnosticStage.PRESSURE.ordinal, 1, 1,
                            detail = listOf(0, 0, 0, 0, 1), pressure = true)
                        session.startWorkers()
                        arms.receiverEnded(claim, expected = false)
                        assertEquals("draining", arms.status("collector", pair).getString("state"))
                        val initialFailure = session.outcome.failure
                        val initialIncarnation = session.videoTransport().activeIncarnation
                        if (fatal) {
                            link.send(Wire.control(Wire.ERROR, ID,
                                Wire.obj("code" to "AUDIO_FAILED", "message" to "controlled failure", "fatal" to true)))
                            val released = session.receiverReleased.await(8, TimeUnit.SECONDS)
                            assertTrue("Receiver reader did not finish; failure=${session.outcome.failure}; " +
                                "sender=${session.diagnostics}; receiver=$receiverEvents", released)
                        } else session.sender.stop()
                        val beforeRetirement = session.outcome.failure
                        val terminalSeen = session.receiverTerminalSeen()
                        val incarnation = session.videoTransport().activeIncarnation
                        session.sender.retireTransport()
                        if (fatal) assertTrue("failure=${session.outcome.failure?.stackTraceToString()}; " +
                            "initialFailure=$initialFailure; beforeRetirement=$beforeRetirement; " +
                            "terminalSeen=$terminalSeen; incarnation=$initialIncarnation->$incarnation; " +
                            "sender=${session.diagnostics}; receiver=$receiverEvents",
                            session.outcome.failure is ReceiverReportedFailure)
                        else assertNull(session.outcome.failure)
                        assertTrue(sender.finish())
                        assertTrue(finished.await(3, TimeUnit.SECONDS))
                        val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                        assertEquals("PREPARATION_TIMEOUT", report.getJSONObject("receiver").getString("finalSkipReason"))
                        assertTrue(dev.redrain.cast.diagnostics.IncidentSummary.text(report).contains("PREPARATION_TIMEOUT"))
                        assertFalse(report.getBoolean("receiverComplete"))
                        finishSenderDiagnostic(diagnostics, arms, claim, ID, fatal, {}, { it() })
                        val frozen = arms.fetch("collector", pair, 0, 0, 32)
                        assertEquals("frozen", frozen.getString("state"))
                        val records = frozen.getJSONArray("records")
                        val details = (0 until records.length()).map { records.getJSONObject(it) }
                            .map { it.getJSONObject("record") }
                            .mapNotNull { it.getJSONObject("data").optJSONObject("metrics") }
                            .single { it.optString("schema") == "terminal_coverage" }
                            .getJSONObject("preparationTimeout")
                        assertEquals("QUEUED", details.getString("phase"))
                        assertTrue(details.getString("elapsedNs").toLong() > 0)
                        assertEquals(0, details.getInt("activeProducers"))
                    } finally {
                        release.countDown()
                        worker.shutdownNow()
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", sender)
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("receiver", blocked)
                        sender.finish()
                        arms.revoke()
                        diagnostics.revoke()
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun stopAfterAcceptanceBeforeReaderStartupDoesNotInventTimeout() {
        runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    controlHandshake(control, v2 = true)
                    while (control.inputStream.read() != -1) { }
                }
            }
            link.connect()
            link.send(Wire.control(Wire.SESSION_REQUEST, ID, videoOnlyRequest(link)))
            val acceptance = link.receive()
            session.prepare(link, playing = false)
            session.sender.stop()
            session.closeTransport()
            assertThrows(IllegalStateException::class.java) { session.sender.attachReceiver(link, acceptance) }
            session.sender.retireTransport()
            assertNull(session.outcome.failure)
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun firstFailureAndLatestCleanupFailureBothReachFinalReport() {
        runSession { server, session, link ->
            val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
            val finished = CountDownLatch(1)
            val owner = dev.redrain.cast.diagnostics.SenderTelemetrySession(false, { reports.add(it) },
                storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    assertEquals(Wire.ERROR, terminal(control).type)
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            try {
                negotiate(link, session)
                session.prepare(link)
                session.useTelemetry(owner, negotiated = false)
                session.startWorkers()
                val first = java.io.IOException("CAPTURE_FAILED: original failure")
                session.sender.captureFailed(first)
                val fail = SenderSession::class.java.getDeclaredMethod(
                    "fail", Exception::class.java, SessionOutcome.Origin::class.java).apply { isAccessible = true }
                fail.invoke(session.sender, java.io.IOException("INTERNAL: cleanup failed"), SessionOutcome.Origin.CLEANUP)
                session.sender.retireTransport()
                assertSame(first, session.outcome.failure)
                assertTrue(owner.finish(cleanupSucceeded = false))
                assertTrue(finished.await(3, TimeUnit.SECONDS))
                val blocks = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                    .getJSONObject("sender").getJSONArray("blocks")
                val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(
                    blocks.getJSONArray(blocks.length() - 1).getJSONObject(1).toString().toByteArray())
                assertEquals(IncidentEvidence.cause("CAPTURE_FAILED"), batch.firstFailure!!.value)
                val settled = batch.state.single { it.stage == dev.redrain.cast.diagnostics.DiagnosticStage.SETTLED.ordinal }
                assertEquals(IncidentEvidence.cause("CAPTURE_FAILED"), settled.value)
                val cleanup = batch.state.single { it.kind == dev.redrain.cast.diagnostics.DiagnosticKind.SESSION.ordinal + 1 &&
                    it.stage == dev.redrain.cast.diagnostics.DiagnosticStage.FAILED.ordinal &&
                    it.detail.getOrNull(1) == SessionOutcome.Origin.CLEANUP.ordinal.toLong() }
                assertEquals(IncidentEvidence.cause("TIMEOUT"), cleanup.value)
                peer.get(3, TimeUnit.SECONDS)
            } finally {
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", owner)
                owner.finish()
            }
        }
    }

    @Test(timeout = 20000) fun actualReceiverAndSenderReaderCompleteTelemetryOnStop() {
        for (pressure in listOf(false, true)) for (receiverStops in listOf(false, true)) {
            val player = Mockito.mock(org.screencopy.receiver.media.VideoPlayer::class.java)
            Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
            org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver",
                videoFactory = { _, _, _, _ -> player }).use { receiver ->
                receiver.start()
                ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort)).use { link ->
                    Harness(receiver.listeningPort).use { session ->
                        val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
                        val finished = CountDownLatch(1)
                        val owner = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                            storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
                        try {
                            link.connect()
                            assertTrue(link.sessionTelemetry)
                            val request = videoOnlyRequest(link)
                            link.selectSessionTelemetry(request)
                            link.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
                            val acceptance = link.receive()
                            assertTrue(link.acceptedSessionTelemetry(acceptance.json()))
                            installReadyV4Video(link, session, acceptance)
                            session.prepare(link)
                            session.useTelemetry(owner)
                            if (pressure) dev.redrain.cast.diagnostics.TelemetryRegistry.event("receiver", ID,
                                dev.redrain.cast.diagnostics.DiagnosticKind.RECOVERY.ordinal + 1,
                                dev.redrain.cast.diagnostics.DiagnosticStage.PRESSURE.ordinal, 1, 1, 42,
                                detail = listOf(0, 0, 0, 0, 1), pressure = true)
                            session.startWorkers()
                            if (receiverStops) {
                                receiver.disconnect("done")
                                assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
                            } else session.sender.stop()
                            session.sender.retireTransport()
                            assertNull(session.outcome.failure)
                            assertTrue(owner.finish())
                            assertTrue(finished.await(3, TimeUnit.SECONDS))
                            if (pressure) {
                                val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                                assertTrue(report.getBoolean("receiverComplete"))
                                val blocks = report.getJSONObject("receiver").getJSONArray("blocks")
                                val final = blocks.getJSONArray(blocks.length() - 1).getJSONObject(1)
                                assertEquals("42", final.getJSONArray("firstPressure").getString(5))
                            } else assertTrue(reports.isEmpty())
                        } finally {
                            dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", owner)
                            owner.finish()
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun malformedNegotiatedTelemetryRetainsProtocolInTerminalAndSenderReport() {
        val malformedTerminal = Wire.obj("reason" to "user", "finalSeq" to "bad", "cleanupSucceeded" to true)
        val cases = listOf(
            Triple(Wire.STATUS, "{", null),
            Triple(Wire.STATUS, Wire.obj("state" to "session-telemetry", "message" to "metadata").toString(),
                "Invalid telemetry batch fields"),
            Triple(Wire.STOP, malformedTerminal.toString(), "Invalid telemetry integer"),
            Triple(Wire.SESSION_END, malformedTerminal.toString(), "Invalid telemetry integer"),
            Triple(Wire.ERROR, Wire.obj("code" to "DECODER_FAILED", "message" to "Receiver output failed",
                "fatal" to true, "finalSeq" to "bad", "cleanupSucceeded" to true).toString(),
                "Invalid telemetry integer"))
        for ((type, payload, causeMessage) in cases) {
            runSession { server, session, link ->
                val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
                val finished = CountDownLatch(1)
                val start = CountDownLatch(1)
                val owner = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                    storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
                val peer = CompletableFuture.runAsync {
                    attachPeer(server, session, telemetry = true) { control, _, _ ->
                        check(start.await(3, TimeUnit.SECONDS))
                        acknowledgeInitialPing(control)
                        Wire.write(control.outputStream, Wire.Message(type, 0, ID, 0, 0, -1, payload.toByteArray()))
                        if (payload != "{") {
                            val terminal = terminal(control)
                            assertEquals(Wire.ERROR, terminal.type)
                            assertEquals("PROTOCOL", terminal.json().getString("code"))
                        }
                        assertEquals(-1, control.inputStream.read())
                    }
                }
                try {
                    negotiate(link, session, telemetry = true)
                    session.prepare(link)
                    session.useTelemetry(owner)
                    session.startWorkers()
                    start.countDown()
                    assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
                    val failure = checkNotNull(session.outcome.failure)
                    assertEquals("case=$type payload=$payload failure=$failure cause=${failure.cause} diagnostics=${session.diagnostics}",
                        "PROTOCOL", SessionOutcome.errorCode(failure))
                    if (causeMessage != null) {
                        assertTrue(failure.cause is org.screencopy.receiver.protocol.ProtocolException)
                        assertEquals("PROTOCOL",
                            (failure.cause as org.screencopy.receiver.protocol.ProtocolException).code)
                        assertEquals(causeMessage, failure.cause!!.message)
                    }
                    assertFalse(session.receiverTerminalSeen())
                    assertFalse(session.receiverStopSeen())
                    session.sender.retireTransport()
                    assertTrue(owner.finish(session.cleanupSucceeded()))
                    assertTrue(finished.await(3, TimeUnit.SECONDS))
                    val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                    assertFalse(report.getBoolean("receiverComplete"))
                    assertTrue(report.getJSONObject("receiver").isNull("terminalSequence"))
                    val blocks = report.getJSONObject("sender").getJSONArray("blocks")
                    val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(
                        blocks.getJSONArray(blocks.length() - 1).getJSONObject(1).toString().toByteArray())
                    assertEquals(IncidentEvidence.cause("PROTOCOL"), batch.firstFailure!!.value)
                    val settled = batch.state.single {
                        it.stage == dev.redrain.cast.diagnostics.DiagnosticStage.SETTLED.ordinal
                    }
                    assertEquals(IncidentEvidence.cause("PROTOCOL"), settled.value)
                    assertEquals(SessionOutcome.Origin.RECEIVER_READ.ordinal.toLong(), settled.detail[1])
                    assertTrue(dev.redrain.cast.diagnostics.IncidentSummary.text(report).contains("PROTOCOL"))
                    peer.get(3, TimeUnit.SECONDS)
                } finally {
                    start.countDown()
                    dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", owner)
                    owner.finish()
                }
            }
        }
    }

    @Test(timeout = 15000) fun finalTelemetryIsReadDuringStopAndOnlyPressureWritesAReport() {
        for (pressure in listOf(false, true)) runSession { server, session, link ->
            val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
            val finished = CountDownLatch(1)
            val owner = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, _, _ ->
                    assertEquals(Wire.STOP, terminal(control).type)
                    val collector = dev.redrain.cast.diagnostics.SessionTelemetryCollector()
                    if (pressure) collector.event(dev.redrain.cast.diagnostics.TelemetryRow(
                        dev.redrain.cast.diagnostics.DiagnosticKind.RECOVERY.ordinal + 1,
                        dev.redrain.cast.diagnostics.DiagnosticStage.PRESSURE.ordinal, 1, 1,
                        1, 42, listOf(0, 0, 0, 0, 1)), pressure = true)
                    collector.publish()
                    val final = collector.publish(final = true)
                    Wire.write(control.outputStream, Wire.Message(Wire.STATUS, 0, ID, 0, 0, -1, final))
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID,
                        Wire.obj("reason" to "done", "finalSeq" to "2", "cleanupSucceeded" to true)))
                    assertEquals(-1, control.inputStream.read())
                }
            }
            try {
                negotiate(link, session)
                session.prepare(link)
                session.useTelemetry(owner)
                session.startWorkers()
                session.sender.stop()
                session.sender.retireTransport()
                assertNull(session.outcome.failure)
                assertTrue(owner.finish())
                assertTrue(finished.await(3, TimeUnit.SECONDS))
                if (pressure) {
                    val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                    assertTrue(report.getBoolean("final"))
                    assertTrue(report.getBoolean("receiverComplete"))
                    assertEquals("1", report.getJSONObject("receiver").getString("missingPublications"))
                } else assertTrue(reports.isEmpty())
                peer.get(3, TimeUnit.SECONDS)
            } finally {
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", owner)
                owner.finish()
            }
        }
    }

    @Test(timeout = 10_000) fun mediaAttachmentFailureOwnsInducedControlReadFailure() {
        attachmentFailure(controlFailure = null)
    }

    @Test(timeout = 10_000) fun mediaAttachmentFailureDoesNotReplaceEarlierGenuineControlFailure() {
        for (fatalPeerError in listOf(false, true)) attachmentFailure(controlFailure = fatalPeerError)
    }

    @Test(timeout = 10_000) fun mediaAttachmentDeadlineOwnsInducedControlReadFailure() {
        attachmentFailure(controlFailure = null, deadlineTimeout = true)
    }

    @Test(timeout = 10_000) fun mediaAttachmentDeadlineDoesNotReplaceEarlierGenuineControlFailure() {
        for (fatalPeerError in listOf(false, true))
            attachmentFailure(controlFailure = fatalPeerError, deadlineTimeout = true)
    }

    private fun attachmentFailure(controlFailure: Boolean?, deadlineTimeout: Boolean = false) {
        runSession { server, session, link ->
            server.soTimeout = 3000
            val deadline = AtomicReference<Runnable?>()
            val mediaClosed = CountDownLatch(1)
            val reported = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    controlHandshake(control, v2 = true)
                    server.accept().use { video ->
                        video.soTimeout = 4000
                        val hello = Wire.read(video.inputStream).json()
                        assertEquals("video", hello.getString("channel"))
                        if (controlFailure != null) {
                            if (controlFailure) Wire.write(control.outputStream, Wire.control(Wire.ERROR, ID,
                                Wire.obj("code" to "DECODER_FAILED", "message" to "Output failed", "fatal" to true)))
                            else control.shutdownOutput()
                            assertTrue(session.receiverReleased.await(2, TimeUnit.SECONDS))
                        }
                        try {
                            if (deadlineTimeout) checkNotNull(deadline.get()).run()
                            else Wire.write(video.outputStream, Wire.control(Wire.HELLO, ID,
                                Wire.obj("channel" to "audio", "incarnation" to hello.getInt("incarnation"))))
                            assertEquals(-1, video.inputStream.read())
                        } catch (error: java.net.SocketException) {
                            if (controlFailure == null) throw error
                        }
                        mediaClosed.countDown()
                        if (controlFailure == null) {
                            val terminal = terminal(control)
                            assertEquals(if (deadlineTimeout) Wire.STOP else Wire.ERROR, terminal.type)
                            if (deadlineTimeout) Wire.write(control.outputStream,
                                Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                        }
                    }
                }
            }
            link.connect()
            link.send(Wire.control(Wire.SESSION_REQUEST, ID, videoOnlyRequest(link)))
            val acceptance = link.receive()
            session.prepare(link)
            val tracks = installV4Media(link, session, acceptance, start = false) {
                session.failV4(it)
                reported.countDown()
            }
            if (deadlineTimeout) captureAttachmentDeadline(session.videoTransport(), deadline, skipImmediate = true)
            session.startWorkers()
            tracks.start()
            if (!mediaClosed.await(3, TimeUnit.SECONDS)) {
                if (peer.isDone) peer.get()
                fail("Media attachment did not retire")
            }
            if (!deadlineTimeout && controlFailure == null) assertTrue(reported.await(3, TimeUnit.SECONDS))
            if (controlFailure == null && deadlineTimeout) {
                assertNull("A media attachment timeout must remain lane-local", session.outcome.failure)
                assertFalse(session.linkClosed())
                session.sender.stop()
            } else {
                val retained = checkNotNull(session.outcome.failure)
                when (controlFailure) {
                    null -> assertEquals("PROTOCOL", SessionOutcome.errorCode(retained))
                    true -> {
                        assertTrue(retained is ReceiverReportedFailure)
                        assertEquals("DECODER_FAILED", SessionOutcome.errorCode(retained))
                    }
                    false -> assertTrue("An earlier peer EOF must remain a real failure", retained is EOFException)
                }
                val origin = if (controlFailure == null) SessionOutcome.Origin.RECEIVER_WRITE else SessionOutcome.Origin.RECEIVER_READ
                assertTrue(session.diagnostics.toString(),
                    session.diagnostics.any { it.contains("stop_origin=$origin") && it.contains("retained=true") })
            }
            session.sender.retireTransport()
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun completedMediaAttachmentIgnoresAlreadyDispatchedDeadline() {
        runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, _, _ ->
                    assertEquals(Wire.PING, Wire.read(control.inputStream).type)
                }
            }
            link.connect()
            link.send(Wire.control(Wire.SESSION_REQUEST, ID, videoOnlyRequest(link)))
            val acceptance = link.receive()
            val deadline = AtomicReference<Runnable?>()
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), ID, 1,
                acceptance.json().getString("mediaToken")).use { lane ->
                captureAttachmentDeadline(lane, deadline)
                val identity = lane.attach()
                checkNotNull(deadline.get()).run()
                assertEquals(identity.incarnation, lane.activeIncarnation)
                link.send(Wire.control(Wire.PING, ID, Wire.obj("nonce" to 1)))
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test(timeout = 10_000) fun mediaAttachmentDeadlineClosesOnlyLaneWhenFailureCallbackThrows() {
        runSession { server, _, link ->
            server.soTimeout = 3000
            val deadline = AtomicReference<Runnable?>()
            val callbackEntered = CountDownLatch(1)
            val callbackError = IllegalStateException("Failure callback failed")
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    controlHandshake(control, v2 = true)
                    server.accept().use { video ->
                        video.soTimeout = 3000
                        assertEquals("video", Wire.read(video.inputStream).json().getString("channel"))
                        checkNotNull(deadline.get()).run()
                        assertEquals(-1, video.inputStream.read())
                        assertEquals(Wire.PING, Wire.read(control.inputStream).type)
                    }
                }
            }
            link.connect()
            link.send(Wire.control(Wire.SESSION_REQUEST, ID, videoOnlyRequest(link)))
            val acceptance = link.receive()
            SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort), ID, 1,
                acceptance.json().getString("mediaToken")).use { lane ->
                captureAttachmentDeadline(lane, deadline, skipImmediate = true)
                lane.start(onAttached = { fail("Expired attachment must not succeed") }, onRetired = { _, error ->
                    assertTrue(error is java.net.SocketTimeoutException)
                    callbackEntered.countDown()
                    throw callbackError
                })
                assertTrue(callbackEntered.await(3, TimeUnit.SECONDS))
                assertNull(lane.activeIncarnation)
                link.send(Wire.control(Wire.PING, ID, Wire.obj("nonce" to 1)))
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    private fun captureAttachmentDeadline(owner: Any, deadline: AtomicReference<Runnable?>,
                                          skipImmediate: Boolean = false) {
        val field = owner.javaClass.getDeclaredField("timer").apply { isAccessible = true }
        val previous = field.get(owner) as java.util.concurrent.ScheduledExecutorService
        val captured = Mockito.mock(ScheduledFuture::class.java)
        field.set(owner, object : ScheduledThreadPoolExecutor(1) {
            override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
                if ((!skipImmediate || delay > 0) && deadline.compareAndSet(null, command))
                    captured else super.schedule(command, delay, unit)
        })
        previous.shutdownNow()
    }

    @Test(timeout = 15_000) fun acceptedCaptureFailureReportsProductionCleanupOutcome() {
        for (cleanupFails in listOf(false, true)) runSession { server, session, link ->
            val saved = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
            val finished = CountDownLatch(1)
            val telemetry = dev.redrain.cast.diagnostics.SenderTelemetrySession(false, { saved.add(it) },
                storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    val terminal = terminal(control)
                    assertEquals(Wire.ERROR, terminal.type)
                    assertEquals("CAPTURE_FAILED", terminal.json().getString("code"))
                    Wire.write(control.outputStream, Wire.control(Wire.ERROR, ID,
                        Wire.obj("code" to "CAPTURE_FAILED", "message" to "Sender: fixture encoder failure",
                            "fatal" to true)))
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            try {
                negotiate(link, session)
                session.prepare(link)
                session.useTelemetry(telemetry)
                session.startWorkers()
                val failure = java.io.IOException("CAPTURE_FAILED: fixture encoder failure")
                session.sender.captureFailed(failure)
                if (cleanupFails) {
                    SenderSession::class.java.getDeclaredMethod(
                        "fail", Exception::class.java, SessionOutcome.Origin::class.java).apply { isAccessible = true }
                        .invoke(session.sender, java.io.IOException("TIMEOUT: cleanup failure"), SessionOutcome.Origin.CLEANUP)
                }
                Mockito.mockStatic(android.util.Log::class.java).use { session.sender.run() }
                assertSame(failure, session.outcome.failure)
                assertTrue(finished.await(3, TimeUnit.SECONDS))
                val sender = org.screencopy.receiver.protocol.StrictJson.decode(saved.last()).getJSONObject("sender")
                assertEquals(session.diagnostics.toString(), !cleanupFails, sender.getBoolean("cleanupSucceeded"))
                assertEquals(cleanupFails, session.diagnostics.any { it.contains("stop_origin=CLEANUP") })
                val blocks = sender.getJSONArray("blocks")
                val first = blocks.getJSONArray(blocks.length() - 1).getJSONObject(1).getJSONArray("firstFailure")
                assertEquals("${IncidentEvidence.cause("CAPTURE_FAILED")}", first.getString(5))
                peer.get(3, TimeUnit.SECONDS)
            } finally {
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
                telemetry.finish()
            }
        }
    }

    @Test fun captureFailurePublishesItsAssociatedTerminalCauseInFirstReport() {
        val saved = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val finished = CountDownLatch(1)
        val capture = dev.redrain.cast.diagnostics.SenderTelemetrySession(false, { saved.add(it) },
            storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
        Harness(1).use { harness ->
            try {
                SenderSession::class.java.getDeclaredField("session").apply { isAccessible = true }
                    .setLong(harness.sender, ID)
                harness.useTelemetry(capture)
                SenderSession::class.java.getDeclaredMethod("fail", Exception::class.java, SessionOutcome.Origin::class.java)
                    .apply { isAccessible = true }
                    .invoke(harness.sender, java.io.IOException("CAPTURE_FAILED"), SessionOutcome.Origin.CAPTURE)
                assertTrue(capture.finish(false))
                assertTrue(finished.await(3, TimeUnit.SECONDS))
                val report = org.screencopy.receiver.protocol.StrictJson.decode(saved.last())
                val blocks = report.getJSONObject("sender").getJSONArray("blocks")
                val first = blocks.getJSONArray(blocks.length() - 1).getJSONObject(1).getJSONArray("firstFailure")
                assertEquals("${IncidentEvidence.cause("CAPTURE_FAILED")}", first.getString(5))
            } finally {
                dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", capture)
                capture.finish()
            }
        }
    }

    @Test fun startupStopDoesNotClassifyMediaEofAsOrderlyStopFailure() {
        for ((playing, stopped) in listOf(false to false, false to true, true to true)) {
            Harness(1).use { session ->
                val link = Mockito.mock(ReceiverLink::class.java)
                Mockito.`when`(link.streamRecovery).thenReturn(true)
                session.prepare(link, playing = playing)
                if (stopped) session.outcome.requestStop()
                session.sender.recordMediaFailure(EOFException("media closed"), SessionOutcome.Origin.RECEIVER_READ)
                when {
                    !stopped -> assertTrue(session.outcome.failure is MediaConnectionFailure)
                    !playing -> assertNull(session.outcome.failure)
                    else -> assertTrue(session.outcome.failure?.message.orEmpty()
                        .contains("media transport failed during orderly Stop"))
                }
            }
        }
    }

    @Test(timeout = 15_000) fun mediaEofWaitsForTerminalWriteResultWithoutMaskingWriteFailure() {
        for ((remoteStop, failWrite) in listOf(false to false, true to false, false to true)) {
            runSession { server, session, link ->
                val flushed = CountDownLatch(1)
                val resume = CountDownLatch(1)
                val mediaRetired = CountDownLatch(1)
                val peer = CompletableFuture.runAsync {
                    attachPeer(server, session, v2 = true) { control, video, audio ->
                        if (remoteStop)
                            Wire.write(control.outputStream, Wire.control(Wire.STOP, ID, Wire.obj("reason" to "user")))
                        assertEquals(if (remoteStop) Wire.SESSION_END else Wire.STOP, terminal(control).type)
                        video.shutdownOutput()
                        assertFalse(audio)
                        assertEquals(-1, video.inputStream.read())
                        server.soTimeout = 200
                        assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
                        mediaRetired.countDown()
                        if (!remoteStop)
                            Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                        assertEquals(-1, control.inputStream.read())
                    }
                }
                negotiate(link, session)
                val connected = Mockito.mock(ReceiverLink::class.java,
                    Mockito.withSettings().spiedInstance(link).defaultAnswer { invocation ->
                        val result = invocation.callRealMethod()
                        val message = invocation.arguments.firstOrNull() as? Wire.Message
                        if (invocation.method.name == "send" && message?.type in setOf(Wire.STOP, Wire.SESSION_END)) {
                            flushed.countDown()
                            check(resume.await(5, TimeUnit.SECONDS))
                            if (failWrite) throw java.net.SocketTimeoutException("terminal write deadline")
                        }
                        result
                    })
                try {
                    session.prepare(connected)
                    if (!remoteStop) session.sender.stop()
                    session.startWorkers()
                    assertTrue(flushed.await(2, TimeUnit.SECONDS))
                    assertTrue("Lane EOF must retire without a post-Stop retry", mediaRetired.await(3, TimeUnit.SECONDS))
                    assertNull(session.outcome.failure)
                    val retiring = CompletableFuture.runAsync { session.sender.retireTransport() }
                    assertThrows(java.util.concurrent.TimeoutException::class.java) {
                        retiring.get(100, TimeUnit.MILLISECONDS)
                    }
                    resume.countDown()
                    retiring.get(3, TimeUnit.SECONDS)
                    peer.get(3, TimeUnit.SECONDS)
                    if (failWrite)
                        assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
                    else assertNull(session.outcome.failure)
                } finally { resume.countDown() }
            }
        }
    }

    @Test(timeout = 15_000) fun crossedStopsDrainStartedMediaAndAcknowledgeWithoutDuplicateTerminalWrites() {
        runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val cross = CountDownLatch(1)
            lateinit var blocked: Wire.Message
            val connected = Mockito.spy(link)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, _ ->
                    assertEquals(Wire.STREAM_CONFIG, Wire.read(video.inputStream).type)
                    Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 1, -1,
                        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    check(cross.await(3, TimeUnit.SECONDS))
                    Wire.write(control.outputStream, Wire.control(Wire.STOP, ID, Wire.obj("reason" to "user")))
                    val frame = Wire.read(video.inputStream)
                    assertEquals(blocked.type, frame.type)
                    assertArrayEquals(blocked.payload, frame.payload)
                    assertEquals(Wire.STOP, terminal(control).type)
                    assertEquals(-1, video.inputStream.read())
                    assertEquals(-1, control.inputStream.read())
                }
            }
            try {
                negotiate(connected, session, beforeStart = {
                    session.interceptVideoWrites { invocation ->
                        if (invocation.getArgument<Wire.Message>(1).type == Wire.VIDEO_FRAME) {
                            entered.countDown()
                            check(resume.await(5, TimeUnit.SECONDS))
                        }
                        invocation.callRealMethod()
                    }
                })
                session.prepare(connected)
                session.readyVideo(connected)
                blocked = session.sendVideo()
                session.startWorkers()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                session.sender.stop()
                cross.countDown()
                assertTrue(session.receiverReleased.await(2, TimeUnit.SECONDS))
                assertTrue(session.receiverStopSeen())
                val teardown = CompletableFuture.runAsync { session.sender.retireTransport() }
                try {
                    assertThrows(java.util.concurrent.TimeoutException::class.java) {
                        teardown.get(2200, TimeUnit.MILLISECONDS)
                    }
                    assertNull(session.outcome.failure)
                } finally { resume.countDown() }
                teardown.get(3, TimeUnit.SECONDS)
                peer.get(3, TimeUnit.SECONDS)
                assertNull(session.outcome.failure)
                val terminals = Mockito.mockingDetails(connected).invocations
                    .filter { it.method.name == "send" }
                    .mapNotNull { it.arguments.firstOrNull() as? Wire.Message }
                    .filter { it.type == Wire.STOP || it.type == Wire.SESSION_END }
                assertEquals(listOf(Wire.STOP), terminals.map { it.type })
            } finally { cross.countDown(); resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun negotiatedCrossedStopsDeliverFinalBeforeReceiverStop() {
        val failures = java.util.concurrent.ConcurrentLinkedQueue<org.screencopy.receiver.ui.FailureDiagnostic>()
        val frames = java.util.concurrent.CopyOnWriteArrayList<org.screencopy.receiver.protocol.Message>()
        val stopWritten = CountDownLatch(1)
        val player = Mockito.mock(org.screencopy.receiver.media.VideoPlayer::class.java)
        Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
        org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add,
            videoFactory = { _, _, _, _ -> player },
            v4ControlWriteForTests = { socket, message ->
                org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
                frames.add(message)
                if (message.type == org.screencopy.receiver.protocol.Type.STOP) stopWritten.countDown()
            }).use { receiver ->
            receiver.start()
            ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort)).use { link ->
                Harness(receiver.listeningPort).use { session ->
                    val connected = Mockito.spy(link)
                    val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
                    val finished = CountDownLatch(1)
                    val owner = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, { reports.add(it) },
                        storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
                    try {
                        connected.connect()
                        assertTrue(connected.sessionTelemetry)
                        val request = videoOnlyRequest(connected)
                        connected.selectSessionTelemetry(request)
                        connected.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
                        val acceptance = connected.receive()
                        assertTrue(connected.acceptedSessionTelemetry(acceptance.json()))
                        installReadyV4Video(connected, session, acceptance)
                        session.prepare(connected)
                        session.useTelemetry(owner)
                        dev.redrain.cast.diagnostics.TelemetryRegistry.event("receiver", ID,
                            dev.redrain.cast.diagnostics.DiagnosticKind.RECOVERY.ordinal + 1,
                            dev.redrain.cast.diagnostics.DiagnosticStage.PRESSURE.ordinal, 1, 1, 42,
                            detail = listOf(0, 0, 0, 0, 1), pressure = true)

                        // Queue the sender STOP before either sender control worker starts.
                        session.sender.stop()
                        receiver.disconnect("crossed receiver Stop")
                        session.startWorkers()
                        assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
                        session.sender.retireTransport()
                        assertTrue(stopWritten.await(3, TimeUnit.SECONDS))
                        assertNull(session.outcome.failure)
                        assertTrue(failures.toString(), failures.isEmpty())
                        assertTrue(owner.finish())
                        assertTrue(finished.await(3, TimeUnit.SECONDS))

                        val terminalIndex = frames.indexOfFirst { it.type == org.screencopy.receiver.protocol.Type.STOP }
                        assertTrue(terminalIndex > 0)
                        val terminal = frames[terminalIndex]
                        val finalFrame = frames[terminalIndex - 1]
                        assertEquals(org.screencopy.receiver.protocol.Type.STATUS, finalFrame.type)
                        val final = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(finalFrame.payload)
                        assertTrue(final.final)
                        assertEquals(final.sequence.toString(), terminal.json().getString("finalSeq"))
                        assertTrue(terminal.json().getBoolean("cleanupSucceeded"))
                        assertEquals(42L, final.firstPressure!!.value)
                        assertEquals(1, frames.count { it.type == org.screencopy.receiver.protocol.Type.STOP ||
                            it.type == org.screencopy.receiver.protocol.Type.SESSION_END })
                        val sent = Mockito.mockingDetails(connected).invocations
                            .filter { it.method.name == "send" }
                            .mapNotNull { it.arguments.firstOrNull() as? Wire.Message }
                            .filter { it.type == Wire.STOP || it.type == Wire.SESSION_END }
                        assertEquals(listOf(Wire.STOP), sent.map { it.type })

                        val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
                        assertTrue(report.getBoolean("final"))
                        assertTrue(report.getBoolean("receiverComplete"))
                        val receiverReport = report.getJSONObject("receiver")
                        assertTrue(receiverReport.getBoolean("cleanupSucceeded"))
                        assertEquals(final.sequence.toString(), receiverReport.getString("finalSequence"))
                        assertEquals(final.sequence.toString(), receiverReport.getString("terminalSequence"))
                        val senderReport = report.getJSONObject("sender")
                        assertTrue(senderReport.getBoolean("cleanupSucceeded"))
                        assertEquals(senderReport.getString("finalSequence"), senderReport.getString("terminalSequence"))
                    } finally {
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", owner)
                        owner.finish()
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun v2ReceiverStopDuringMediaAttachmentRetainsFastSetupCancellation() {
        runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { control ->
                    controlHandshake(control, v2 = true)
                    server.accept().use { video ->
                        video.soTimeout = 4000
                        assertEquals(Wire.HELLO, Wire.read(video.inputStream).type)
                        acknowledgeInitialPing(control)
                        Wire.write(control.outputStream, Wire.control(Wire.STOP, ID, Wire.obj("reason" to "user")))
                        assertEquals(Wire.SESSION_END, terminal(control).type)
                        assertEquals(-1, video.inputStream.read())
                        assertEquals(-1, control.inputStream.read())
                    }
                }
            }
            link.connect()
            link.send(Wire.control(Wire.SESSION_REQUEST, ID, videoOnlyRequest(link)))
            val acceptance = link.receive()
            session.prepare(link, playing = false)
            val tracks = installV4Media(link, session, acceptance, start = false)
            session.startWorkers()
            tracks.start()
            assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
            session.sender.retireTransport()
            peer.get(3, TimeUnit.SECONDS)
            assertNull(session.outcome.failure)
        }
    }

    @Test(timeout = 10_000) fun v2LocalStopIgnoresLateRecoveryAndReadyButRetainsFatalPeerError() {
        for (fatal in listOf(false, true)) runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, video, audio ->
                    assertEquals(Wire.STOP, terminal(control).type)
                    Wire.write(control.outputStream, Wire.control(Wire.STATUS, ID,
                        Wire.obj("state" to "stream-recovery-request", "message" to "late", "track" to 1, "generation" to 1, "incarnation" to 1)))
                    Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 2, -1,
                        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    Wire.write(control.outputStream, if (fatal) Wire.control(Wire.ERROR, ID,
                        Wire.obj("code" to "DECODER_FAILED", "message" to "Output failed", "fatal" to true))
                    else Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session)
            session.prepare(link)
            session.startWorkers()
            session.sender.stop()
            session.sender.retireTransport()
            peer.get(3, TimeUnit.SECONDS)
            if (fatal) {
                assertTrue(session.outcome.failure is ReceiverReportedFailure)
                assertEquals("DECODER_FAILED", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
            } else assertNull(session.outcome.failure)
        }
    }

    @Test(timeout = 10_000) fun localStopDuringRecoveryUsesEstablishedOrderlyTeardown() {
        runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, video, audio ->
                    assertEquals(Wire.STOP, terminal(control).type)
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session)
            session.prepare(link)
            session.setRecovering()
            session.startWorkers()
            session.sender.stop()
            session.sender.retireTransport()
            peer.get(3, TimeUnit.SECONDS)
            assertNull(session.outcome.failure)
            assertFalse(session.diagnostics.any { it.contains("STARTUP_CANCEL") })
        }
    }

    @Test(timeout = 15_000) fun v4ReceiverStopFinishesStartedMediaBeforeSessionEndWithoutTwoSecondAbort() {
        for (playing in listOf(false, true)) runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val writeResult = CompletableFuture<Unit>()
            val blocked = java.util.concurrent.atomic.AtomicReference<Wire.Message>()
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, video, audio ->
                    if (playing) {
                        assertEquals(Wire.STREAM_CONFIG, Wire.read(video.inputStream).type)
                        Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 1, -1,
                            Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    acknowledgeInitialPing(control)
                    Wire.write(control.outputStream, Wire.control(Wire.STOP, ID, Wire.obj("reason" to "user")))
                    val frame = Wire.read(video.inputStream)
                    assertEquals(blocked.get().type, frame.type)
                    assertArrayEquals(blocked.get().payload, frame.payload)
                    assertEquals(Wire.SESSION_END, terminal(control).type)
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session, beforeStart = {
                session.interceptVideoWrites { invocation ->
                    val message = invocation.getArgument<Wire.Message>(1)
                    if (message.type == if (playing) Wire.VIDEO_FRAME else Wire.STREAM_CONFIG) {
                        blocked.set(message)
                        entered.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                        try {
                            invocation.callRealMethod().also { writeResult.complete(Unit) }
                        } catch (error: Throwable) {
                            writeResult.completeExceptionally(error)
                            throw error
                        }
                    } else {
                        invocation.callRealMethod()
                    }
                }
            })
            session.prepare(link, playing = playing)
            val mux = session.mux
            if (playing) {
                session.readyVideo(link)
                session.sendVideo()
            } else session.configureV4Video()
            session.startWorkers()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(session.receiverReleased.await(2, TimeUnit.SECONDS))
            assertTrue(session.outcome.stopping)
            val teardown = CompletableFuture.runAsync { session.sender.retireTransport() }
            try {
                assertThrows(java.util.concurrent.TimeoutException::class.java) { teardown.get(2200, TimeUnit.MILLISECONDS) }
                assertNull("Stop must not manufacture a two-second transport failure", session.outcome.failure)
            } finally { resume.countDown() }
            teardown.get(3, TimeUnit.SECONDS)
            writeResult.get(3, TimeUnit.SECONDS)
            peer.get(3, TimeUnit.SECONDS)
            assertNull(session.outcome.failure)
            assertEquals(0, mux.queuedBytes())
        }
    }

    @Test(timeout = 15_000) fun v4RetiredStartedFrameStillDrainsBeforeStopAndOwnerJoin() {
        runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val terminalSeen = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, video, _ ->
                    assertEquals(Wire.STREAM_CONFIG, Wire.read(video.inputStream).type)
                    Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 1, -1,
                        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    assertEquals(Wire.STOP, terminal(control).type)
                    terminalSeen.countDown()
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                    assertEquals(Wire.VIDEO_FRAME, Wire.read(video.inputStream).type)
                    assertEquals(-1, video.inputStream.read())
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session, beforeStart = {
                val lane = session.videoTransport()
                val write = SenderV4Lane::class.java.getDeclaredField("writeFrame").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val original = write.get(lane) as (java.io.OutputStream, org.screencopy.receiver.protocol.Message) -> Unit
                val intercepted: (java.io.OutputStream, org.screencopy.receiver.protocol.Message) -> Unit = { output, message ->
                    if (message.type == org.screencopy.receiver.protocol.Type.VIDEO_FRAME) {
                        val bytes = java.io.ByteArrayOutputStream().also { original(it, message) }.toByteArray()
                        output.write(bytes, 0, 1)
                        output.flush()
                        entered.countDown()
                        check(resume.await(8, TimeUnit.SECONDS))
                        output.write(bytes, 1, bytes.size - 1)
                        output.flush()
                    } else original(output, message)
                }
                write.set(lane, intercepted)
            })
            session.prepare(link)
            session.readyVideo(link)
            val tracks = SenderSession::class.java.getDeclaredField("v4Tracks").apply { isAccessible = true }
                .get(session.sender) as SenderV4Tracks
            assertTrue(tracks.sourceStarting(1, 1))
            assertTrue(tracks.sourceStarted(1, 1))
            session.sendVideo()
            session.startWorkers()
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertTrue(tracks.sourceStarting(1, 2))
                session.sender.stop()
                val retiring = CompletableFuture.runAsync { session.sender.retireTransport() }
                try {
                    val completed = try {
                        retiring.get(2200, TimeUnit.MILLISECONDS)
                        true
                    } catch (_: java.util.concurrent.TimeoutException) { false }
                    assertNull("A retired frame must not manufacture an attachment owner cleanup failure",
                        session.outcome.failure)
                    assertFalse("Retirement must not erase the started frame's terminal fence", completed)
                    assertEquals(1L, terminalSeen.count)
                } finally { resume.countDown() }
                retiring.get(3, TimeUnit.SECONDS)
                peer.get(3, TimeUnit.SECONDS)
                assertNull(session.outcome.failure)
                assertTrue(session.cleanupSucceeded())
            } finally { resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun v4MediaWriteTimeoutDuringStopReleasesTerminalFence() {
        runSession { server, session, link ->
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val pendingAtFailure = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = true) { control, video, audio ->
                    assertEquals(Wire.STREAM_CONFIG, Wire.read(video.inputStream).type)
                    Wire.write(control.outputStream, Wire.Message(Wire.STREAM_READY, 0, ID, 1, 1, -1,
                        Wire.obj("ok" to true, "incarnation" to 1).toString().toByteArray()))
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    acknowledgeInitialPing(control)
                    Wire.write(control.outputStream, Wire.control(Wire.STOP, ID, Wire.obj("reason" to "user")))
                    assertEquals(Wire.SESSION_END, terminal(control).type)
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session, beforeStart = {
                session.interceptVideoWrites { invocation ->
                    if (invocation.getArgument<Wire.Message>(1).type == Wire.VIDEO_FRAME) {
                        entered.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                        pendingAtFailure.set(session.hasPendingMediaWrite())
                        throw java.net.SocketTimeoutException("Original write deadline expired")
                    }
                    invocation.callRealMethod()
                }
            })
            session.prepare(link)
            session.readyVideo(link)
            session.sendVideo()
            session.startWorkers()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!session.outcome.stopping && System.nanoTime() < deadline) Thread.sleep(1)
            assertTrue(session.outcome.stopping)
            val retiring = CompletableFuture.runAsync { session.sender.retireTransport() }
            try {
                assertThrows(java.util.concurrent.TimeoutException::class.java) { retiring.get(100, TimeUnit.MILLISECONDS) }
            } finally { resume.countDown() }
            retiring.get(3, TimeUnit.SECONDS)
            peer.get(3, TimeUnit.SECONDS)
            assertTrue("Write must own the media fence when it fails", pendingAtFailure.get() == true)
            assertNull(session.outcome.failure)
        }
    }

    @Test(timeout = 10_000) fun intentionalStartupStopDoesNotRequireAnAckAfterLocalTransportAbort() {
        runSession { server, session, link ->
            val closed = CountDownLatch(1)
            val pingRead = CountDownLatch(1)
            val localClosed = CountDownLatch(1)
            val connected = Mockito.spy(link)
            Mockito.doAnswer { invocation ->
                invocation.callRealMethod().also { localClosed.countDown() }
            }.`when`(connected).close()
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    assertEquals(Wire.PING, Wire.read(control.inputStream).type)
                    pingRead.countDown()
                    assertTrue(localClosed.await(2, TimeUnit.SECONDS))
                    // This peer deliberately sends no response after the intentional local abort.
                    assertEquals(Wire.STOP, Wire.read(control.inputStream).type)
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                    closed.countDown()
                }
            }
            negotiate(connected, session)
            session.prepare(connected, playing = false)
            session.startWorkers()
            assertTrue(pingRead.await(2, TimeUnit.SECONDS))
            session.sender.stop()
            assertTrue("Startup cancellation must actively unblock transport", closed.await(2, TimeUnit.SECONDS))
            session.sender.retireTransport()
            assertNull("Intentional startup abort is not a peer protocol failure", session.outcome.failure)
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun nonStartupControlCloseStillRequiresAcknowledgement() {
        runSession { server, session, link ->
            val stopped = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    assertEquals(Wire.STOP, terminal(control).type)
                    stopped.countDown()
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session)
            session.prepare(link)
            session.startWorkers()
            session.sender.stop()
            assertTrue(stopped.await(1, TimeUnit.SECONDS))
            session.closeTransport()
            session.sender.retireTransport()
            assertEquals("PROTOCOL", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun normalStopKeepsReadingControlUntilDelayedEndAfterMediaClose() {
        runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    assertEquals(Wire.STOP, terminal(control).type)
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    Wire.write(control.outputStream, Wire.control(Wire.PING, ID, Wire.obj("nonce" to 3)))
                    Thread.sleep(350)
                    Wire.write(control.outputStream, Wire.control(Wire.SESSION_END, ID, Wire.obj("reason" to "user")))
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session)
            session.prepare(link)
            session.startWorkers()
            session.sender.stop()
            session.sender.retireTransport()
            assertNull(session.outcome.failure)
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun delayedReceiverErrorSurvivesEarlierMediaEofAndCleanupPings() {
        runSession { server, session, link ->
            val reports = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
            val finished = CountDownLatch(1)
            val pingAnswered = CountDownLatch(1)
            val allowError = CountDownLatch(1)
            val telemetry = dev.redrain.cast.diagnostics.SenderTelemetrySession(false, { reports.add(it) },
                storageExecutor = java.util.concurrent.Executor { it.run() }, onFinished = finished::countDown)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    video.close()
                    assertFalse(audio)
                    Wire.write(control.outputStream, Wire.control(Wire.PING, ID, Wire.obj("nonce" to 4)))
                    assertEquals(Wire.PONG, terminal(control).type)
                    pingAnswered.countDown()
                    assertTrue(allowError.await(3, TimeUnit.SECONDS))
                    Wire.write(control.outputStream, Wire.control(Wire.ERROR, ID,
                        Wire.obj("code" to "DECODER_FAILED", "message" to "Receiver output failed", "fatal" to true)))
                    assertEquals(Wire.ERROR, terminal(control).type)
                }
            }
            negotiate(link, session)
            session.prepare(link)
            session.useTelemetry(telemetry)
            session.startWorkers()
            assertTrue(pingAnswered.await(3, TimeUnit.SECONDS))
            assertNull("Lane EOF must not fail the session", session.outcome.failure)
            repeat(256) {
                dev.redrain.cast.diagnostics.TelemetryRegistry.event("sender", ID,
                    dev.redrain.cast.diagnostics.DiagnosticKind.SESSION.ordinal + 1,
                    dev.redrain.cast.diagnostics.DiagnosticStage.CONFIG.ordinal, 0, 0)
            }
            allowError.countDown()
            assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
            session.sender.retireTransport()
            assertTrue(session.outcome.failure is ReceiverReportedFailure)
            assertEquals("DECODER_FAILED", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
            assertTrue(session.diagnostics.any { it.startsWith("receiver_session_error ") && it.contains("DECODER_FAILED") })
            assertFalse(session.diagnostics.any { it.contains("Receiver output failed") })
            assertTrue(telemetry.finish())
            assertTrue(finished.await(3, TimeUnit.SECONDS))
            val report = org.screencopy.receiver.protocol.StrictJson.decode(reports.last())
            val blocks = report.getJSONObject("sender").getJSONArray("blocks")
            val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(
                blocks.getJSONArray(blocks.length() - 1).getJSONObject(1).toString().toByteArray())
            assertEquals(IncidentEvidence.cause("DECODER_FAILED"), batch.firstFailure!!.value)
            val settled = batch.state.single { it.stage == dev.redrain.cast.diagnostics.DiagnosticStage.SETTLED.ordinal }
            assertEquals(IncidentEvidence.cause("DECODER_FAILED"), settled.value)
            assertTrue(batch.dropped > 0)
            assertTrue(dev.redrain.cast.diagnostics.IncidentSummary.text(report).contains("DECODER_FAILED"))
            dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 10_000) fun receiverFatalSupersedesRetiredReplacementRejection() {
        replacementRejectionThenTerminal(deliverTerminal = true)
    }

    @Test(timeout = 10_000) fun replacementRejectionWithoutTerminalRemainsBoundedFailure() {
        replacementRejectionThenTerminal(deliverTerminal = false)
    }

    private fun replacementRejectionThenTerminal(deliverTerminal: Boolean) {
        runSession { server, session, link ->
            val closeVideo = CountDownLatch(1)
            val rejectionRecorded = CountDownLatch(1)
            val allowTerminal = CountDownLatch(1)
            val releasePeer = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session) { control, video, audio ->
                    assertFalse(audio)
                    assertTrue(closeVideo.await(3, TimeUnit.SECONDS))
                    video.close()
                    server.soTimeout = 3000
                    server.accept().use { retry ->
                        val hello = Wire.read(retry.inputStream)
                        assertEquals(2, hello.json().getInt("incarnation"))
                        Wire.write(retry.outputStream, Wire.control(Wire.ERROR, ID,
                            Wire.obj("code" to "PROTOCOL", "message" to "Unknown or retired media session",
                                "fatal" to true)))
                    }
                    assertTrue(allowTerminal.await(3, TimeUnit.SECONDS))
                    if (deliverTerminal) Wire.write(control.outputStream, Wire.control(Wire.ERROR, ID,
                        Wire.obj("code" to "DECODER_FAILED", "message" to "Receiver output failed", "fatal" to true)))
                    assertEquals(Wire.ERROR, terminal(control).type)
                    if (!deliverTerminal) assertTrue(releasePeer.await(6, TimeUnit.SECONDS))
                }
            }
            try {
                negotiate(link, session, onFailure = {
                    session.failV4(it)
                    rejectionRecorded.countDown()
                })
                session.prepare(link)
                session.startWorkers()
                closeVideo.countDown()
                assertTrue("Replacement rejection was not recorded", rejectionRecorded.await(3, TimeUnit.SECONDS))
                val rejection = session.outcome.failure
                assertTrue(rejection is MediaAdmissionRejection)
                allowTerminal.countDown()
                if (deliverTerminal) {
                    assertTrue(session.receiverReleased.await(3, TimeUnit.SECONDS))
                    val failure = checkNotNull(session.outcome.failure)
                    assertTrue(failure is ReceiverReportedFailure)
                    assertEquals("DECODER_FAILED", SessionOutcome.errorCode(failure))
                    assertSame(rejection, failure.suppressed.single())
                }
                session.sender.retireTransport()
                if (!deliverTerminal) {
                    assertSame(rejection, session.outcome.failure)
                    assertFalse(session.cleanupSucceeded())
                }
                releasePeer.countDown()
                peer.get(3, TimeUnit.SECONDS)
            } finally {
                closeVideo.countDown()
                allowTerminal.countDown()
                releasePeer.countDown()
            }
        }
    }

    @Test(timeout = 10_000) fun missingTerminalResponseTimesOutWithoutAnUnboundedControlWait() {
        for (v2 in listOf(false, true)) runSession { server, session, link ->
            val peer = CompletableFuture.runAsync {
                attachPeer(server, session, v2 = v2) { control, video, audio ->
                    terminal(control)
                    assertEquals(-1, video.inputStream.read())
                    assertFalse(audio)
                    assertEquals(-1, control.inputStream.read())
                }
            }
            negotiate(link, session)
            session.prepare(link)
            session.startWorkers()
            session.sender.stop()
            val started = System.nanoTime()
            session.sender.retireTransport()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("Teardown deadline must be measured, not skipped: $elapsedMs ms", elapsedMs >= 1500)
            assertTrue("Control teardown exceeded its bound: $elapsedMs ms", elapsedMs < 3000)
            assertEquals("TIMEOUT", SessionOutcome.errorCode(checkNotNull(session.outcome.failure)))
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    private fun runSession(use: (ServerSocket, Harness, ReceiverLink) -> Unit) {
        ServerSocket(0).use { server ->
            ReceiverLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                Harness(server.localPort).use { use(server, it, link) }
            }
        }
    }

    @Test(timeout = 15_000) fun diagnosticTailHandoffDoesNotWaitForCollectorToDrain() {
        org.screencopy.receiver.net.ReceiverServer.forProtocolTests("Receiver").use { receiver ->
            receiver.start()
            ReceiverLink(ReceiverTarget("127.0.0.1", receiver.listeningPort)).use { link ->
                Harness(receiver.listeningPort).use { harness ->
                    val telemetry = dev.redrain.cast.diagnostics.SenderTelemetrySession(true, {})
                    var bridge: dev.redrain.cast.diagnostics.SenderLiveDiagnosticBridge? = null
                    try {
                        link.connect()
                        link.liveControlSocket.soTimeout = 3000
                        val request = videoOnlyRequest(link)
                        link.selectSessionTelemetry(request)
                        link.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
                        val accepted = link.receive()
                        assertEquals(Wire.SESSION_ACCEPT, accepted.type)
                        assertEquals(1, accepted.json().getInt("liveDiagnosticTail"))
                        harness.prepare(link)
                        harness.useTelemetry(telemetry)
                        SenderSession::class.java.getDeclaredField("liveTailNegotiated")
                            .apply { isAccessible = true }.setBoolean(harness.sender, true)
                        telemetry.configureLiveDiagnostics({ frame ->
                            link.send(Wire.control(Wire.STATUS, ID, frame))
                        }, dev.redrain.cast.diagnostics.LiveTrackApplicability("enabled", "disabled")) { null }
                        val handle = checkNotNull(dev.redrain.cast.diagnostics.TelemetryRegistry.liveSession { true })
                        bridge = handle.openRecords()
                        bridge.fetch(0, null, 0)
                        var received = false
                        for (i in 0 until 32) {
                            val message = link.receive()
                            if (message.type == Wire.STATUS &&
                                message.json().optString("state") == "session-live-diagnostic") {
                                assertTrue(telemetry.acceptLiveDiagnostics(message.json()))
                                received = true
                                break
                            }
                        }
                        assertTrue(received)
                        bridge.fetch(0, null, 0)
                        harness.startWorkers()
                        harness.sender.stop()
                        harness.sender.retireTransport()
                        assertTrue(harness.receiverTerminalSeen())
                        assertFalse("Retired diagnostic connection was closed with media", harness.linkClosed())
                        val tail = SenderSession::class.java.getDeclaredField("diagnosticTail")
                            .apply { isAccessible = true }.get(harness.sender) as? SenderDiagnosticTail
                        assertTrue("Tail owner was not installed", tail?.current() == true)
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
                        telemetry.finish()
                        handle.closeRecords(bridge)
                    } finally {
                        bridge?.close()
                        dev.redrain.cast.diagnostics.TelemetryRegistry.end("sender", telemetry)
                        telemetry.finish()
                    }
                }
            }
        }
    }

    private class Harness(port: Int) : AutoCloseable {
        val diagnostics = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val sender = SenderSession(Mockito.mock(Context::class.java), Settings().apply { audio = false },
            ReceiverTarget("127.0.0.1", port), {}, {}, diagnostics::add)
        val outcome = field("outcome").get(sender) as SessionOutcome
        val mux = field("mux").get(sender) as MediaBudget
        val receiverReleased = field("receiverReleased").get(sender) as CountDownLatch
        val laneAttached = CountDownLatch(1)
        val videoReady = CountDownLatch(1)
        val recoveredVideoReady = CountDownLatch(1)
        private val workers = mutableListOf<Thread>()

        fun prepare(link: ReceiverLink, playing: Boolean = true) {
            field("session").setLong(sender, ID)
            field("link").set(sender, link)
            for (name in listOf("requestSent", "acceptedSession")) field(name).setBoolean(sender, true)
            field("playing").setBoolean(sender, playing)
            field("established").setBoolean(sender, playing)
        }

        fun installV4Tracks(tracks: SenderV4Tracks) {
            field("v4Tracks").set(sender, tracks)
        }

        fun failV4(error: Exception) {
            SenderSession::class.java.getDeclaredMethod("fail", Exception::class.java, SessionOutcome.Origin::class.java)
                .apply { isAccessible = true }.invoke(sender, error, SessionOutcome.Origin.RECEIVER_WRITE)
        }

        fun configureV4Video() {
            (field("v4Tracks").get(sender) as SenderV4Tracks).config(1, 1, Wire.obj("codec" to "h264"))
        }

        fun videoTransport(): SenderV4Lane {
            val tracks = field("v4Tracks").get(sender)
            val states = tracks.javaClass.getDeclaredField("tracks").apply { isAccessible = true }.get(tracks) as Map<*, *>
            val state = checkNotNull(states[1])
            return state.javaClass.getDeclaredField("transport").apply { isAccessible = true }.get(state) as SenderV4Lane
        }

        fun requestVideoKey() {
            videoReady.countDown()
            if (videoTransport().activeIncarnation == 2) recoveredVideoReady.countDown()
        }

        fun interceptVideoWrites(action: (org.mockito.invocation.InvocationOnMock) -> Any?) {
            val tracks = field("v4Tracks").get(sender)
            val states = tracks.javaClass.getDeclaredField("tracks").apply { isAccessible = true }.get(tracks) as Map<*, *>
            val state = checkNotNull(states[1])
            val transport = state.javaClass.getDeclaredField("transport").apply { isAccessible = true }
            val spy = Mockito.spy(transport.get(state) as SenderV4Lane)
            transport.set(state, spy)
            Mockito.doAnswer { action(it) }.`when`(spy).send(Mockito.anyInt(),
                Mockito.any(Wire.Message::class.java) ?: Wire.Message(Wire.VIDEO_FRAME, 1, ID, 1, 1, 0, byteArrayOf()))
        }

        fun readyVideo(link: ReceiverLink) {
            val tracks = field("v4Tracks").get(sender) as SenderV4Tracks
            tracks.config(1, 1, Wire.obj("codec" to "h264", "width" to 640, "height" to 360,
                "csd" to JSONArray().put("AAAAAWdkACg=")))
            val ready = link.receive()
            assertEquals(Wire.STREAM_READY, ready.type)
            tracks.ready(ready)
            assertTrue("Current READY must settle after its CONFIG write", videoReady.await(3, TimeUnit.SECONDS))
        }

        fun sendVideo(): Wire.Message {
            val message = Wire.Message(Wire.VIDEO_FRAME, 1, ID, 1, 1, System.nanoTime() / 1000,
                byteArrayOf(0, 0, 0, 1, 0x65, 1))
            (field("v4Tracks").get(sender) as SenderV4Tracks).packet(message)
            return message
        }

        fun sendInvalidV4Identity() {
            val transport = videoTransport()
            val current = transport.javaClass.getDeclaredField("current").apply { isAccessible = true }.get(transport) as AtomicReference<*>
            val connection = checkNotNull(current.get())
            val socket = connection.javaClass.getDeclaredField("socket").apply { isAccessible = true }.get(connection) as Socket
            org.screencopy.receiver.protocol.WireV4.write(socket.outputStream,
                org.screencopy.receiver.protocol.Message.json(org.screencopy.receiver.protocol.Type.STREAM_CONFIG,
                    Wire.obj("codec" to "invalid", "incarnation" to 1), ID, 2, 1))
        }

        fun setRecovering() = field("playing").setBoolean(sender, false)

        fun useTelemetry(owner: dev.redrain.cast.diagnostics.SenderTelemetrySession, negotiated: Boolean = true) {
            field("telemetry").set(sender, owner)
            field("telemetryNegotiated").setBoolean(sender, negotiated)
            dev.redrain.cast.diagnostics.TelemetryRegistry.beginSender(ID, owner)
        }

        fun observeIntake(observation: SenderIntakeObservation, link: ReceiverLink,
                          owner: dev.redrain.cast.diagnostics.SenderTelemetrySession) {
            field("intakeObservation").set(sender, observation)
            observation.startProducer()
            observation.bind(link.liveControlSocket, owner, true, ID, true)
            SenderSession::class.java.getDeclaredMethod("startReceiverReader").apply { isAccessible = true }.invoke(sender)
        }

        fun closeTransport() {
            SenderSession::class.java.getDeclaredMethod("closeLink").apply { isAccessible = true }.invoke(sender)
        }

        fun hasPendingMediaWrite(): Boolean =
            (MediaBudget::class.java.getDeclaredField("pendingWrites").apply { isAccessible = true }
                .get(mux) as java.util.concurrent.atomic.AtomicReferenceArray<*>).get(1) != null

        fun receiverStopSeen(): Boolean = field("remoteStop").getBoolean(sender)
        fun receiverTerminalSeen(): Boolean =
            (field("receiverTerminal").get(sender) as java.util.concurrent.atomic.AtomicBoolean).get()

        fun tickWatchdog() {
            SenderSession::class.java.getDeclaredMethod("watchdog").apply { isAccessible = true }.invoke(sender)
        }

        fun linkClosed(): Boolean = field("linkClosed").getBoolean(sender)
        fun cleanupSucceeded(): Boolean = field("cleanupSucceeded").getBoolean(sender)

        fun expireRecovery() {
            val now = AtomicLong(1_000_000_000)
            val recovery = StreamRecoverySender(ID, mux, now::get, withAudio = false)
            recovery.config(1, 1, Wire.obj("codec" to "h264"))
            val config = checkNotNull(mux.pollLane(1, 1))
            mux.beginWrite(config); mux.endWrite(config); mux.ready(1, 1)
            recovery.ready()
            recovery.request(1, 1)
            now.addAndGet(10_000_000_000)
            field("recovery").set(sender, recovery)
        }

        fun prepareRecovery(receiverRequest: CountDownLatch) {
            val recovery = StreamRecoverySender(ID, mux, diagnostic = {
                if (it.contains("reason=receiver")) receiverRequest.countDown()
            }, withAudio = false)
            recovery.config(1, 1, Wire.obj("codec" to "h264"))
            val config = checkNotNull(mux.pollLane(1, 1))
            mux.beginWrite(config); mux.endWrite(config); mux.ready(1, 1)
            recovery.ready()
            field("recovery").set(sender, recovery)
        }

        fun startWorkers(media: Boolean = false, watchMedia: Boolean = false,
                         mediaEof: CountDownLatch? = null, mediaFinished: CountDownLatch? = null) {
            val entered = CountDownLatch(1)
            val read = SenderSession::class.java.getDeclaredMethod("readLoop").apply { isAccessible = true }
            val write = SenderSession::class.java.getDeclaredMethod("writeLoop", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            field("receiverReaderStarted").setBoolean(sender, true)
            workers.add(Thread({ entered.countDown(); read.invoke(sender) }, "fixture-control-reader").also { it.start() })
            workers.add(Thread({ write.invoke(sender, 0) }, "fixture-control-writer").also { it.start() })
            if (media) workers.add(Thread({ write.invoke(sender, 1) }, "fixture-media-writer").also { it.start() })
            if (watchMedia) for (track in 1..2) workers.add(Thread({
                try { checkNotNull(field("link").get(sender) as? ReceiverLink).watchMedia(track) }
                catch (error: java.io.IOException) {
                    if (error is EOFException) mediaEof?.countDown()
                    sender.recordMediaFailure(error, SessionOutcome.Origin.RECEIVER_READ)
                } finally { mediaFinished?.countDown() }
            }, "fixture-media-reader-$track").also { it.start() })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
        }

        override fun close() {
            (field("link").get(sender) as? ReceiverLink)?.close()
            val sessionWorkers = (field("threads").get(sender) as List<*>).filterIsInstance<Thread>()
            (workers + sessionWorkers).forEach { it.interrupt(); it.join(2000); assertFalse(it.isAlive) }
            (field("timer").get(sender) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
        }

        private fun field(name: String) = SenderSession::class.java.getDeclaredField(name).apply { isAccessible = true }
    }

    private fun videoOnlyRequest(link: ReceiverLink): org.json.JSONObject {
        val settings = Settings().apply { audio = false }
        return settings.request().also {
            link.selectReceiverOptions(it, settings, playbackStats = false)
            link.selectVideoClock(it, settings)
        }
    }

    private fun negotiate(link: ReceiverLink, session: Harness, telemetry: Boolean = false,
                          waitForPeer: Boolean = true, beforeStart: () -> Unit = {},
                          onFailure: (Exception) -> Unit = session::failV4) {
        link.connect()
        val settings = Settings().apply { audio = false }
        val request = settings.request()
        if (telemetry) {
            assertTrue(link.sessionTelemetry)
            link.selectSessionTelemetry(request)
        }
        link.selectReceiverOptions(request, settings, playbackStats = telemetry)
        link.selectVideoClock(request, settings)
        link.send(Wire.control(Wire.SESSION_REQUEST, ID, request))
        val acceptance = link.receive()
        if (telemetry) assertTrue(link.acceptedSessionTelemetry(acceptance.json()))
        val tracks = installV4Media(link, session, acceptance, start = false, onFailure = onFailure)
        beforeStart()
        tracks.start()
        if (waitForPeer) assertTrue("V4 lane was not admitted", session.laneAttached.await(3, TimeUnit.SECONDS))
    }

    private fun installV4Media(link: ReceiverLink, session: Harness, acceptance: Wire.Message, start: Boolean = true,
                               onFailure: (Exception) -> Unit = session::failV4): SenderV4Tracks {
        val settings = Settings().apply { audio = false }
        val tracks = link.prepareV4Media(ID, acceptance, settings, session.mux,
            onFailure = onFailure,
            requestKeyFrame = session::requestVideoKey)
        session.installV4Tracks(tracks)
        if (start) tracks.start()
        return tracks
    }

    private fun installReadyV4Video(link: ReceiverLink, session: Harness, acceptance: Wire.Message): SenderV4Tracks {
        val tracks = installV4Media(link, session, acceptance)
        tracks.config(1, 1, Wire.obj("codec" to "h264", "width" to 640, "height" to 360,
            "csd" to JSONArray().put("AAAAAWdkACg=")))
        var ready: Wire.Message
        do {
            ready = link.receive()
        } while (ready.type == Wire.STATUS && ready.json().optString("state") == "session-telemetry")
        assertEquals(Wire.STREAM_READY, ready.type)
        tracks.ready(ready)
        assertTrue("Current READY must settle after its CONFIG write", session.videoReady.await(3, TimeUnit.SECONDS))
        return tracks
    }

    private fun attachPeer(server: ServerSocket, session: Harness, v2: Boolean = false, telemetry: Boolean = false,
                           optionalFeatures: Set<String> = emptySet(),
                           use: (Socket, Socket, Boolean) -> Unit) {
        server.accept().use { control ->
            val audioEnabled = controlHandshake(control, v2, telemetry, optionalFeatures)
            fun attach(channel: String): Socket = server.accept().apply {
                soTimeout = 4000
                val hello = Wire.read(inputStream).json()
                assertEquals("media", hello.getString("role"))
                assertEquals(channel, hello.getString("channel"))
                val incarnation = hello.getInt("incarnation")
                assertTrue(incarnation > 0)
                Wire.write(outputStream, Wire.control(Wire.HELLO, ID,
                    Wire.obj("channel" to channel, "incarnation" to incarnation)))
                session.laneAttached.countDown()
            }
            attach("video").use { video -> use(control, video, audioEnabled) }
        }
    }

    private fun controlHandshake(control: Socket, v2: Boolean, telemetry: Boolean = false,
                                 optionalFeatures: Set<String> = emptySet()): Boolean {
        control.soTimeout = 4000
        val hello = Wire.read(control.inputStream)
        assertEquals(Wire.HELLO, hello.type)
        assertEquals("[4]", hello.json().getJSONArray("versions").toString())
        Wire.write(control.outputStream, Wire.control(Wire.HELLO, 0,
            Wire.obj("role" to "receiver", "name" to "Fixture", "versions" to JSONArray().put(4),
                "videoRotation" to true, "streamRecovery" to true, "streamRecoveryVersion" to 2,
                "videoClockVersion" to 1,
                "audioRecoveryCommitRevision" to org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION,
                "receiverOptions" to org.screencopy.receiver.protocol.ReceiverOptionProtocol.IMPLEMENTED.wireValue()).apply {
                OptionalFeatureProtocol.apply(this, optionalFeatures)
                if (telemetry) put("sessionTelemetry", dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability())
            }))
        val request = Wire.read(control.inputStream)
        assertEquals(Wire.SESSION_REQUEST, request.type)
        val audioEnabled = request.json().getJSONObject("audio").getBoolean("enabled")
        assertFalse("Fixture admits video only", audioEnabled)
        Wire.write(control.outputStream, Wire.control(Wire.SESSION_ACCEPT, ID,
            Wire.obj("tracks" to JSONArray().put(1), "mediaToken" to "a".repeat(64),
                "receiverOptions" to request.json().getJSONObject("receiverOptions")).apply {
                OptionalFeatureProtocol.apply(this, optionalFeatures)
                if (telemetry) put("sessionTelemetry", dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability())
            }))
        return audioEnabled
    }

    private fun acknowledgeInitialPing(control: Socket) {
        val ping = Wire.read(control.inputStream)
        assertEquals(Wire.PING, ping.type)
        Wire.write(control.outputStream, Wire.control(Wire.PONG, ID,
            Wire.obj("nonce" to ping.json().getInt("nonce"))))
    }

    private fun terminal(control: Socket, session: Long = ID): Wire.Message {
        while (true) {
            val message = Wire.read(control.inputStream)
            if (message.type != Wire.PING) return message
            Wire.write(control.outputStream, Wire.control(Wire.PONG, session,
                Wire.obj("nonce" to message.json().getInt("nonce"))))
        }
    }

    companion object {
        private const val ID = 71L

        @BeforeClass @JvmStatic fun initializeContextMock() {
            // Class generation is fixture setup, not part of the timed transport regression.
            Mockito.mock(Context::class.java)
        }
    }
}
