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
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.LinkedBlockingQueue
import org.mockito.Mockito
import org.screencopy.receiver.protocol.LaneV4

class SenderV4TracksTest {
    @Test fun permanentAudioFailureEndsAudioOnlyCaptureExactlyOnce() {
        TerminalAudioHarness(withVideo = false).use { h ->
            assertTrue(h.failAudio())
            assertEquals(1, h.failures.size)
            assertTrue(h.failures.single().message!!.contains("all enabled media lanes exhausted"))
            Mockito.verify(h.capture).cancel()
            assertFalse(h.failAudio())
            assertEquals(1, h.failures.size)
        }
    }

    @Test fun permanentAudioFailureLeavesAvailableVideoAndCaptureRunning() {
        TerminalAudioHarness(withVideo = true).use { h ->
            assertTrue(h.failAudio())
            assertTrue(h.failures.isEmpty())
            assertEquals(1, h.warnings.size)
            Mockito.verify(h.capture, Mockito.never()).cancel()
            assertTrue(h.tracks.sourceStarting(1, 1))
            assertTrue(h.tracks.sourceStarted(1, 1))
            h.tracks.config(1, 1, Wire.obj("codec" to "h264"))
            assertFalse(h.failAudio())
            assertTrue(h.failures.isEmpty())
        }
    }

    @Test fun permanentAudioFailureAfterVideoExhaustionEndsCaptureExactlyOnce() {
        TerminalAudioHarness(withVideo = true).use { h ->
            h.exhaustVideo()
            assertTrue(h.failures.isEmpty())
            assertTrue(h.failAudio())
            assertEquals(1, h.failures.size)
            Mockito.verify(h.capture).cancel()
            assertFalse(h.failAudio())
            h.exhaustVideo()
            assertEquals(1, h.failures.size)
        }
    }

    private class TerminalAudioHarness(withVideo: Boolean) : AutoCloseable {
        val failures = mutableListOf<Exception>()
        val warnings = mutableListOf<String>()
        val capture = Mockito.mock(ProjectionCapture::class.java)
        val tracks = SenderV4Tracks(19, ReceiverTarget("127.0.0.1", 1), "a".repeat(64),
            MediaBudget(withVideo = withVideo, withAudio = true),
            withVideo = withVideo, withAudio = true, requestKeyFrame = {},
            onFailure = ::failed, onTrackUnavailable = { warnings.add(it) })
        private val callbacks = mutableMapOf<Int, (Int, Exception) -> Unit>()

        private fun failed(error: Exception) {
            val gate = SenderV4Tracks::class.java.getDeclaredField("availabilityLock")
                .apply { isAccessible = true }.get(tracks)
            val states = SenderV4Tracks::class.java.getDeclaredField("tracks")
                .apply { isAccessible = true }.get(tracks) as Map<*, *>
            assertFalse("Failure callback must not hold the availability gate", Thread.holdsLock(gate))
            for (state in states.values.filterNotNull()) {
                val sourceGate = state.javaClass.getDeclaredField("sourceGate")
                    .apply { isAccessible = true }.get(state)
                assertFalse("Failure callback must not hold a source gate", Thread.holdsLock(sourceGate))
            }
            failures.add(error)
            tracks.close()
        }

        init {
            val states = SenderV4Tracks::class.java.getDeclaredField("tracks")
                .apply { isAccessible = true }.get(tracks) as Map<*, *>
            for ((key, value) in states) {
                val track = key as Int
                val state = checkNotNull(value)
                val lane = Mockito.mock(SenderV4Lane::class.java)
                state.javaClass.getDeclaredField("transport").apply { isAccessible = true }.set(state, lane)
                Mockito.doAnswer {
                    callbacks[track] = it.getArgument(1)
                    null
                }.`when`(lane).start(Mockito.any() ?: {}, Mockito.any() ?: { _, _ -> },
                    Mockito.any() ?: { true })
                if (track == 2) {
                    val terminal = java.util.concurrent.atomic.AtomicBoolean()
                    Mockito.doAnswer {
                        SenderV4Lane.TerminalResult(terminal.compareAndSet(false, true), 1 to 1)
                    }.`when`(lane).terminateAudio(
                        Mockito.any(SenderV4Lane.AudioUnavailable::class.java)
                            ?: SenderV4Lane.AudioUnavailable("AUDIO_FAILED", "fixture"),
                        Mockito.any(org.screencopy.receiver.protocol.AudioTrackFailure::class.java))
                }
            }
            tracks.ownCapture(capture)
            tracks.start()
        }

        fun failAudio(): Boolean {
            val failure = org.screencopy.receiver.protocol.AudioTrackFailure(
                "AUDIO_FAILED", "Permanent fixture output failure", 1, 1).message(19)
            return tracks.unavailable(Wire.Message(Wire.ERROR, 0, 19, 0, 0, -1, failure.payload))
        }

        fun exhaustVideo() = checkNotNull(callbacks[1])(1, SenderV4Lane.Exhausted(EOFException("fixture")))

        override fun close() = tracks.close()
    }

    @Test fun preattachedFirstNativeStartKeepsInitialCompressedConfigurationOnIncarnationOne() {
        for (codec in listOf("opus")) NativeStartHarness().use { h ->
            h.attach(1)
            assertFalse(h.tracks.sourceStarted(2, 1))
            assertTrue(h.tracks.sourceStarting(2, 1))
            assertTrue(h.retirements.isEmpty())
            assertEquals(1, h.lane.activeIncarnation)
            assertThrows(IOException::class.java) { h.tracks.config(2, 1, h.config(codec)) }
            assertFalse(h.tracks.ready(h.ready(1)))
            assertTrue(h.tracks.sourceStarted(2, 1))
            h.tracks.config(2, 1, h.config(codec))
            val config = h.configuration()
            assertEquals(1, config.json().getInt("incarnation"))
            assertEquals("deferred-v1", config.json().getString("audioRecovery"))
            assertTrue(h.tracks.ready(h.ready(1)))
            h.assertInitialPacketAdmission(codec)
            assertTrue(h.retirements.isEmpty())
            assertTrue(h.unavailable.isEmpty())
        }
    }

    @Test fun attachmentDuringFirstNativeInitializationSurvivesUntilActualStarted() {
        NativeStartHarness().use { h ->
            assertTrue(h.tracks.sourceStarting(2, 7))
            assertTrue("First initialization must not suppress transport attachment", h.canAttach())
            h.attach(1)
            assertEquals(1, h.lane.activeIncarnation)
            assertFalse(h.tracks.sourceStarted(2, 6))
            assertFalse(h.tracks.sourceStarting(2, 7))
            assertThrows(IOException::class.java) { h.tracks.config(2, 1, h.config("opus")) }
            assertTrue(h.tracks.sourceStarted(2, 7))
            h.tracks.config(2, 1, h.config("opus"))
            assertEquals(1, h.configuration().json().getInt("incarnation"))
            assertTrue(h.tracks.ready(h.ready(1)))
            assertTrue(h.retirements.isEmpty())
        }
    }

    @Test fun concurrentFirstNativeStartingAndAttachmentKeepTheSameLaneIdentity() {
        repeat(20) {
            NativeStartHarness().use { h ->
                val go = CountDownLatch(1)
                val starting = CompletableFuture.supplyAsync {
                    assertTrue(go.await(3, TimeUnit.SECONDS))
                    h.tracks.sourceStarting(2, 1)
                }
                val attaching = CompletableFuture.runAsync {
                    assertTrue(go.await(3, TimeUnit.SECONDS))
                    h.attach(1)
                }
                go.countDown()
                assertTrue(starting.get(3, TimeUnit.SECONDS))
                attaching.get(3, TimeUnit.SECONDS)
                assertTrue(h.tracks.sourceStarted(2, 1))
                h.tracks.config(2, 1, h.config("opus"))
                val config = h.configuration()
                assertEquals(1, config.json().getInt("incarnation"))
                assertEquals("deferred-v1", config.json().getString("audioRecovery"))
                assertTrue(h.tracks.ready(h.ready(1)))
                assertTrue(h.retirements.isEmpty())
            }
        }
    }

    @Test fun firstNativeFailureRetiresInitialLaneAndRetryUsesOrdinaryCompressedCommit() {
        NativeStartHarness().use { h ->
            h.attach(1)
            assertTrue(h.tracks.sourceStarting(2, 1))
            val failure = IOException("AUDIO_FAILED: first native startup failed")
            assertTrue(h.tracks.sourceFailed(2, 1, failure))
            assertSame(failure, h.retirements.single())
            assertNull(h.lane.activeIncarnation)
            assertFalse(h.canAttach())
            assertFalse(h.tracks.sourceStarted(2, 1))
            assertTrue(h.tracks.sourceStarting(2, 2))
            assertFalse(h.canAttach())
            assertTrue(h.tracks.sourceStarted(2, 2))
            h.tracks.config(2, 1, h.config("opus"))
            h.attach(2)
            assertEquals("deferred-v1", h.configuration().json().getString("audioRecovery"))
            assertTrue(h.tracks.ready(h.ready(2)))
            h.assertInitialPacketAdmission("opus", incarnation = 2)
            assertTrue(h.unavailable.isEmpty())
        }
    }

    @Test fun laterNativeEpochRetiresAndConcurrentStaleRetirementCannotClearFreshLane() {
        for (codec in listOf("opus")) NativeStartHarness().use { h ->
            h.attach(1)
            assertTrue(h.tracks.sourceStarting(2, 1))
            assertTrue(h.tracks.sourceStarted(2, 1))
            h.tracks.config(2, 1, h.config(codec))
            h.configuration()
            assertTrue(h.tracks.ready(h.ready(1)))
            assertTrue(h.tracks.sourceStarting(2, 2))
            assertEquals("Native source is being replaced", h.retirements.single().message)
            assertFalse(h.canAttach())
            assertFalse(h.tracks.sourceStarted(2, 1))
            assertFalse(h.tracks.sourceFailed(2, 1, IOException("AUDIO_FAILED: stale native failure")))
            assertTrue(h.tracks.sourceStarted(2, 2))
            h.tracks.config(2, 2, h.config(codec))
            val go = CountDownLatch(1)
            val attaching = CompletableFuture.runAsync {
                assertTrue(go.await(3, TimeUnit.SECONDS))
                h.attach(2)
            }
            val retiring = CompletableFuture.runAsync {
                assertTrue(go.await(3, TimeUnit.SECONDS))
                h.onRetired(1, IOException("Late retirement of previous source"))
            }
            go.countDown()
            attaching.get(3, TimeUnit.SECONDS)
            retiring.get(3, TimeUnit.SECONDS)
            assertEquals(2, h.lane.activeIncarnation)
            val config = h.configuration()
            assertEquals(2, config.json().getInt("incarnation"))
            assertEquals("deferred-v1", config.json().getString("audioRecovery"))
            assertTrue(h.tracks.ready(h.ready(2, 2)))
            h.assertInitialPacketAdmission(codec, incarnation = 2, generation = 2)
            assertTrue(h.unavailable.isEmpty())
        }
    }

    @Test fun compressedReadyAndCompleteRequireExactBodiesBeforeAdmission() {
        for (codec in listOf("opus")) NativeStartHarness().use { h ->
            h.attach(1)
            assertTrue(h.tracks.sourceStarting(2, 1))
            assertTrue(h.tracks.sourceStarted(2, 1))
            h.tracks.config(2, 1, h.config(codec))
            h.configuration()
            val ready = h.ready(1)
            for (invalid in listOf(ready.json().put("extra", true), ready.json().put("ok", false))) {
                assertThrows(ProtocolException::class.java) {
                    h.tracks.ready(ready.copy(payload = invalid.toString().toByteArray()))
                }
            }
            Mockito.verify(h.lane, Mockito.never()).ready(Mockito.any(Wire.Message::class.java) ?: ready)
            assertThrows(ProtocolException::class.java) {
                org.screencopy.receiver.protocol.AudioRecoveryCommit.requireReady(
                    ready.json().apply { remove("readyNonce") })
            }
            assertTrue(h.tracks.ready(ready))
            val submitted = h.assertInitialPacketAdmission(codec)
            val complete = Wire.Message(Wire.STATUS, 0, 19, 0, 0, -1, Wire.obj(
                "state" to "stream-recovery-complete", "message" to "Independent track recovery",
                "track" to 2, "generation" to 1, "incarnation" to 1,
                "audioPtsUs" to submitted.pts.toString(), "readyNonce" to "b".repeat(32)
            ).toString().toByteArray())
            for (invalid in listOf(complete.json().put("message", "Other recovery"),
                complete.json().put("extra", true), complete.json().apply { remove("message") },
                complete.json().apply { remove("readyNonce") })) {
                assertThrows(IOException::class.java) {
                    h.tracks.status(complete.copy(payload = invalid.toString().toByteArray()))
                }
            }
            assertTrue(h.tracks.status(complete))
        }
    }

    private class NativeStartHarness : AutoCloseable {
        private val budget = MediaBudget(withVideo = false, withAudio = true, clock = { 1_000_000_000L })
        val unavailable = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val retirements = java.util.concurrent.ConcurrentLinkedQueue<Exception>()
        val tracks = SenderV4Tracks(19, ReceiverTarget("127.0.0.1", 1), "a".repeat(64),
            budget, withVideo = false, withAudio = true, requestKeyFrame = {},
            onTrackUnavailable = { unavailable.add(it) }, now = { 1_000_000_000L })
        val lane = Mockito.mock(SenderV4Lane::class.java)
        private val current = AtomicReference<LaneV4?>()
        private val configurations = LinkedBlockingQueue<Wire.Message>()
        private val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        private lateinit var onAttached: (LaneV4) -> Unit
        lateinit var onRetired: (Int, Exception) -> Unit
        lateinit var canAttach: () -> Boolean

        init {
            val states = SenderV4Tracks::class.java.getDeclaredField("tracks")
                .apply { isAccessible = true }.get(tracks) as Map<*, *>
            val state = checkNotNull(states[2])
            state.javaClass.getDeclaredField("transport").apply { isAccessible = true }.set(state, lane)
            Mockito.doAnswer {
                onAttached = it.getArgument(0)
                onRetired = it.getArgument(1)
                canAttach = it.getArgument(2)
                null
            }.`when`(lane).start(Mockito.any() ?: {}, Mockito.any() ?: { _, _ -> },
                Mockito.any() ?: { true })
            Mockito.doAnswer { current.get()?.incarnation }.`when`(lane).activeIncarnation
            Mockito.doAnswer {
                val incarnation = it.getArgument<Int>(0)
                val error = it.getArgument<Exception>(1)
                val identity = current.get()
                if (identity?.incarnation == incarnation && current.compareAndSet(identity, null)) {
                    retirements.add(error)
                    onRetired(incarnation, error)
                    true
                } else false
            }.`when`(lane).retire(Mockito.anyInt(), Mockito.any(Exception::class.java) ?: IOException("fixture"))
            Mockito.doAnswer {
                val message = it.getArgument<Wire.Message>(0)
                current.get()?.incarnation == message.json().getInt("incarnation")
            }.`when`(lane).ready(Mockito.any(Wire.Message::class.java) ?: ready(1))
            Mockito.doAnswer {
                val incarnation = it.getArgument<Int>(0)
                val message = it.getArgument<Wire.Message>(1)
                check(current.get()?.incarnation == incarnation)
                configurations.add(message)
                SenderV4Lane.WriteReceipt(2, incarnation, message.generation)
            }.`when`(lane).send(Mockito.anyInt(), Mockito.any(Wire.Message::class.java) ?: ready(1))
            Mockito.doAnswer {
                val identity = current.getAndSet(null)
                SenderV4Lane.TerminalResult(true, identity?.let { 1 to it.incarnation })
            }.`when`(lane).terminateAudio(
                Mockito.any(SenderV4Lane.AudioUnavailable::class.java)
                    ?: SenderV4Lane.AudioUnavailable("AUDIO_FAILED", "fixture"), Mockito.isNull())
            tracks.start()
            val writer = state.javaClass.getDeclaredField("writer").apply { isAccessible = true }.get(state) as Thread
            writer.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> errors.add(error) }
        }

        fun attach(incarnation: Int) {
            val identity = LaneV4(19, 2, "a".repeat(64), incarnation)
            current.set(identity)
            onAttached(identity)
        }

        fun config(codec: String) = CodecConfig.audio(codec, "OpusHead".toByteArray() +
                byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0))

        fun ready(incarnation: Int, generation: Int = 1) = Wire.Message(Wire.STREAM_READY, 0, 19, 2,
            generation, -1, Wire.obj("ok" to true, "incarnation" to incarnation,
                "readyNonce" to "b".repeat(32)).toString().toByteArray())

        fun configuration(): Wire.Message = checkNotNull(configurations.poll(3, TimeUnit.SECONDS))
            .also { assertEquals(Wire.STREAM_CONFIG, it.type) }

        fun assertInitialPacketAdmission(codec: String, incarnation: Int = 1, generation: Int = 1): Wire.Message {
            val timing = org.screencopy.receiver.protocol.AudioPacketTiming.fromConfig(config(codec))
            val payload = byteArrayOf(0xf8.toByte(), 1, 2)
            var pts = 1_000_000L
            repeat(8) {
                tracks.packet(Wire.Message(Wire.AUDIO_PACKET, 0, 19, 2, generation, pts, payload,
                    encoderStart = it == 0))
                pts = timing.endPts(pts, payload)
            }
            val commit = checkNotNull(budget.pollLane(0, 0))
            assertEquals("initial", commit.json().getString("bootstrap"))
            assertEquals(incarnation, commit.json().getInt("incarnation"))
            budget.beginWrite(commit)
            WireV4.write(ByteArrayOutputStream(), Message(Type.AUDIO_RECOVERY_COMMIT, 19, 2,
                generation.toLong(), commit.pts, commit.flags, commit.payload))
            assertTrue(tracks.audioCommitWritten(commit))
            budget.endWrite(commit)
            val packet = checkNotNull(configurations.poll(3, TimeUnit.SECONDS))
            assertEquals(Wire.AUDIO_PACKET, packet.type)
            assertEquals(generation, packet.generation)
            assertArrayEquals(payload, packet.payload)
            return packet
        }

        override fun close() {
            tracks.close()
            assertTrue("Unexpected lane writer failure: $errors", errors.isEmpty())
        }
    }

    @Test fun ordinaryRawCaptureStillRequiresActualStartedBeforeConfiguration() {
        SenderV4Tracks(19, ReceiverTarget("127.0.0.1", 1), "a".repeat(64),
            MediaBudget(withVideo = false, withAudio = true), withVideo = false, withAudio = true,
            requestKeyFrame = {}).use { tracks ->
            assertTrue(tracks.sourceStarting(2, 1))
            assertThrows(IOException::class.java) { tracks.config(2, 1, CodecConfig.audio("raw", byteArrayOf())) }
            assertTrue(tracks.sourceStarted(2, 1))
            tracks.config(2, 1, CodecConfig.audio("raw", byteArrayOf()))
        }
    }

    @Test fun readyAndPeriodicCheckerShareKeyRequestsButAllowTimedRetriesAndFreshIncarnations() {
        val session = 19L
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val requests = java.util.concurrent.LinkedBlockingQueue<Int>()
        val count = AtomicInteger()
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 5000
            val configurations = List(2) { CompletableFuture<Message>() }
            val submittedKey = CompletableFuture<Message>()
            val peer = CompletableFuture.runAsync {
                repeat(2) { attempt ->
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val hello = WireV4.read(socket.inputStream)
                        WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                            Wire.obj("channel" to "video", "incarnation" to hello.json().getInt("incarnation")),
                            session))
                        configurations[attempt].complete(WireV4.read(socket.inputStream))
                        if (attempt == 1) submittedKey.complete(WireV4.read(socket.inputStream))
                        assertEquals(-1, socket.inputStream.read())
                    }
                }
            }
            SenderV4Tracks(session, ReceiverTarget("127.0.0.1", server.localPort), "a".repeat(64),
                MediaBudget(withVideo = true, withAudio = false, clock = now::get),
                withVideo = true, withAudio = false,
                requestKeyFrame = { requests.add(count.incrementAndGet()) }, now = now::get).use { tracks ->
                tracks.config(1, 1, Wire.obj("codec" to "h264"))
                tracks.start()
                fun ready(incarnation: Int) = Wire.Message(Wire.STREAM_READY, 0, session, 1, 1, -1,
                    Wire.obj("ok" to true, "incarnation" to incarnation).toString().toByteArray())
                val first = configurations[0].get(5, TimeUnit.SECONDS).json().getInt("incarnation")
                tracks.ready(ready(first))
                assertEquals(1, requests.poll(5, TimeUnit.SECONDS))
                assertFalse(tracks.checkDeadline(1))
                assertEquals("READY must reserve the same request as the periodic checker", 1, count.get())
                now.addAndGet(499_999_999L)
                assertFalse(tracks.checkDeadline(1))
                assertEquals(1, count.get())
                now.incrementAndGet()
                assertFalse(tracks.checkDeadline(1))
                assertEquals(2, requests.poll(5, TimeUnit.SECONDS))
                assertFalse(tracks.checkDeadline(1))
                assertEquals(2, count.get())
                assertTrue(tracks.status(Wire.control(Wire.STATUS, session,
                    Wire.obj("state" to "stream-recovery-request", "track" to 1,
                        "incarnation" to first, "generation" to 1))))
                val second = configurations[1].get(5, TimeUnit.SECONDS).json().getInt("incarnation")
                assertTrue(second > first)
                tracks.ready(ready(second))
                assertEquals(3, requests.poll(5, TimeUnit.SECONDS))
                assertFalse(tracks.ready(ready(first)))
                assertFalse(tracks.checkDeadline(1))
                assertEquals("A fresh incarnation requests immediately without a duplicate checker request", 3, count.get())
                now.addAndGet(500_000_000L)
                assertFalse(tracks.checkDeadline(1))
                assertEquals(4, requests.poll(5, TimeUnit.SECONDS))
                val pts = now.get() / 1000
                tracks.packet(Wire.Message(Wire.VIDEO_FRAME, 1, session, 1, 1, pts,
                    byteArrayOf(0, 0, 0, 1, 0x65, 1)))
                assertEquals(pts, submittedKey.get(5, TimeUnit.SECONDS).ptsUs)
                now.addAndGet(500_000_000L)
                assertFalse(tracks.checkDeadline(1))
                assertEquals("A submitted fresh key stops retry requests", 4, count.get())
                assertNull(requests.poll())
            }
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test fun senderCodecRejectsV3Headers() {
        val bytes = ByteArrayOutputStream().also {
            Wire.write(it, Wire.control(Wire.HELLO, 0,
                Wire.obj("role" to "receiver", "name" to "test", "versions" to JSONArray().put(4))))
        }.toByteArray()
        assertEquals(4, bytes[5].toInt())
        bytes[5] = 3
        assertTrue(assertThrows(IOException::class.java) {
            Wire.read(ByteArrayInputStream(bytes))
        }.message!!.startsWith("VERSION:"))
    }

    private fun writeV3Hello(socket: java.net.Socket) {
        val bytes = ByteArrayOutputStream().also { output ->
            WireV4.write(output, Message.json(Type.HELLO,
                Wire.obj("role" to "receiver", "name" to "Old", "versions" to JSONArray().put(3))))
        }.toByteArray()
        bytes[5] = 3
        socket.outputStream.write(bytes)
        socket.outputStream.flush()
    }

    @Test fun publicLinkOffersOnlyV4AndRejectsV3Framing() {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val hello = WireV4.read(socket.inputStream)
                    assertEquals("[4]", hello.json().getJSONArray("versions").toString())
                    assertTrue(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.supported(hello.json()))
                    for (field in listOf("liveSummary", "liveDiagnostics", "liveDiagnosticTail", "diagProxy")) {
                        assertFalse(hello.json().has(field))
                    }
                    writeV3Hello(socket)
                }
            }
            ReceiverLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                assertTrue(link.usesV4)
                assertEquals("VERSION", assertThrows(ProtocolException::class.java) { link.connect() }.code)
            }
            peer.get(3, TimeUnit.SECONDS)
        }
    }

    @Test fun publicLinkRejectsV3OrMixedHelloVersionsEvenWithV4Header() {
        for (versions in listOf(JSONArray().put(3), JSONArray().put(3).put(4), JSONArray().put(4).put(3))) {
            ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        assertEquals("[4]", WireV4.read(socket.inputStream).json().getJSONArray("versions").toString())
                        WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                            org.screencopy.receiver.protocol.V4Fixtures.hello("receiver", "test")
                                .put("versions", versions)))
                    }
                }
                ReceiverLink(ReceiverTarget("127.0.0.1", server.localPort)).use { link ->
                    assertTrue(assertThrows(IOException::class.java) { link.connect() }.message!!.startsWith("VERSION:"))
                }
                peer.get(3, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun exhaustedLaneLeavesSiblingAliveAndAllExhaustedReportsFailure() {
        assertExhaustedLaneLeavesSiblingAlive(deferAudioConfigWrite = false)
    }

    @Test fun exhaustedLaneLeavesSiblingAliveWithReadyBeforeLocalConfigWriteCompletes() {
        assertExhaustedLaneLeavesSiblingAlive(deferAudioConfigWrite = true)
    }

    private fun assertExhaustedLaneLeavesSiblingAlive(deferAudioConfigWrite: Boolean) {
        val session = 19L
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 2000
            val audioConfigured = CompletableFuture<Message>()
            val audioPacket = CompletableFuture<Message>()
            val finishAudioConfigWrite = CountDownLatch(1)
            val releaseAudio = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                val sockets = (1..2).map { server.accept() }
                val tasks = sockets.map { socket ->
                    CompletableFuture.runAsync {
                        socket.use {
                            val hello = WireV4.read(socket.inputStream)
                            val channel = hello.json().getString("channel")
                            val incarnation = hello.json().getInt("incarnation")
                            assertEquals(Int.MAX_VALUE, incarnation)
                            WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                                Wire.obj("channel" to channel, "incarnation" to incarnation), session))
                            if (channel == "audio") {
                                audioConfigured.complete(WireV4.read(socket.inputStream))
                                audioPacket.complete(WireV4.read(socket.inputStream))
                                assertTrue(releaseAudio.await(3, TimeUnit.SECONDS))
                            }
                        }
                    }
                }
                tasks.forEach { it.get(4, TimeUnit.SECONDS) }
            }
            val videoExhausted = CountDownLatch(1)
            val failures = java.util.concurrent.LinkedBlockingQueue<Exception>()
            val target = ReceiverTarget("127.0.0.1", server.localPort)
            val token = "a".repeat(64)
            SenderV4Tracks(session, target, token,
                MediaBudget(withVideo = true, withAudio = true, clock = { 1_000_000_000L }),
                withVideo = true, withAudio = true,
                requestKeyFrame = {}, onFailure = { failures.add(it) },
                initialIncarnations = mapOf(1 to Int.MAX_VALUE - 1, 2 to Int.MAX_VALUE - 1),
                now = { 1_000_000_000L },
                onLaneExhausted = { if (it == 1) videoExhausted.countDown() }).use { tracks ->
                if (deferAudioConfigWrite) {
                    val states = SenderV4Tracks::class.java.getDeclaredField("tracks")
                        .apply { isAccessible = true }.get(tracks) as Map<*, *>
                    val audio = checkNotNull(states[2])
                    val transport = audio.javaClass.getDeclaredField("transport")
                        .apply { isAccessible = true }.get(audio) as SenderV4Lane
                    val writeFrame: (java.io.OutputStream, Message) -> Unit = { output, message ->
                        WireV4.write(output, message)
                        if (message.type == Type.STREAM_CONFIG)
                            check(finishAudioConfigWrite.await(3, TimeUnit.SECONDS))
                    }
                    SenderV4Lane::class.java.getDeclaredField("writeFrame")
                        .apply { isAccessible = true }.set(transport, writeFrame)
                }
                tracks.config(1, 1, Wire.obj("codec" to "h264"))
                tracks.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
                tracks.start()
                assertTrue(videoExhausted.await(3, TimeUnit.SECONDS))
                assertNull(failures.poll())
                val config = audioConfigured.get(3, TimeUnit.SECONDS)
                assertEquals(Int.MAX_VALUE, config.json().getInt("incarnation"))
                val ready = Wire.Message(Wire.STREAM_READY, 0, session, 2, 1, -1,
                    Wire.obj("ok" to true, "incarnation" to Int.MAX_VALUE).toString().toByteArray())
                try {
                    // The peer can read CONFIG before the sender finishes writing it; early READY is replayed.
                    val accepted = tracks.ready(ready)
                    if (deferAudioConfigWrite) assertFalse("READY must wait for local CONFIG completion", accepted)
                    tracks.packet(Wire.Message(Wire.AUDIO_PACKET, 0, session, 2, 1, 1_000_000L,
                        byteArrayOf(1, 2, 3, 4)))
                    if (deferAudioConfigWrite) assertFalse(audioPacket.isDone)
                } finally {
                    finishAudioConfigWrite.countDown()
                }
                val packet = audioPacket.get(3, TimeUnit.SECONDS)
                assertEquals(Type.AUDIO_PACKET, packet.type)
                assertEquals(1_000_000L, packet.ptsUs)
                assertArrayEquals(byteArrayOf(1, 2, 3, 4), packet.payload)
                assertFalse("The exact READY was already applied or replayed", tracks.ready(ready))
                assertNull(failures.poll())
                releaseAudio.countDown()
                val error = failures.poll(3, TimeUnit.SECONDS)
                assertNotNull(error)
                assertTrue(error!!.message!!.contains("all enabled media lanes exhausted"))
                peer.get(4, TimeUnit.SECONDS)
                server.soTimeout = 300
                assertThrows(java.net.SocketTimeoutException::class.java) { server.accept() }
            }
        }
    }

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
            val keyRequested = CountDownLatch(1)
            SenderV4Tracks(session, ReceiverTarget("127.0.0.1", server.localPort), "a".repeat(64),
                MediaBudget(withVideo = true, withAudio = false), withVideo = true, withAudio = false,
                requestKeyFrame = { keyRequested.countDown() }).use { tracks ->
                tracks.config(1, 1, Wire.obj("codec" to "h264"))
                tracks.start()
                val config = configuration.get(3, TimeUnit.SECONDS)
                assertEquals(Type.STREAM_CONFIG, config.type)
                assertEquals(1L, config.generation)
                val incarnation = config.json().getInt("incarnation")
                tracks.ready(Wire.Message(Wire.STREAM_READY, 0, session, 1, 1, -1,
                    Wire.obj("ok" to true, "incarnation" to incarnation).toString().toByteArray()))
                assertTrue("READY must request a key even when deferred until config write completion",
                    keyRequested.await(3, TimeUnit.SECONDS))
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
                                "audioRecoveryCommitRevision" to org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION,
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
                        MediaBudget(withVideo = true, withAudio = false), requestKeyFrame = {})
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
                        writeV3Hello(socket)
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
