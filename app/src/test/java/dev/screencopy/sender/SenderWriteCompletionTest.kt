package dev.screencopy.sender

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.protocol.AudioTrackFailure
import org.screencopy.receiver.protocol.LaneV4
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.WireV4
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SenderWriteCompletionTest {
    @Test fun audioOnlyFailureKeepsControlWriterAliveForPongHeartbeatAndVideoAdmission() {
        for (code in listOf("AUDIO_FAILED", "TIMEOUT")) Harness().use { h ->
            h.prepareVideoStartup()
            h.failAudio(code)
            val error = checkNotNull(h.pollControl())
            assertEquals(code, AudioTrackFailure.parse(Message(Type.ERROR, 71, payload = error.payload)).code)
            h.queueControl(error)
            h.queueControl(Wire.control(Wire.PONG, 71, Wire.obj("nonce" to 17)))
            h.startControlWriter()
            assertEquals(Wire.PING, h.nextControl().type)
            assertEquals(Wire.ERROR, h.nextControl().type)
            assertFalse("Track-local ERROR must not enter session terminal writing", h.terminalWriting)
            assertEquals(Wire.PONG, h.nextControl().type)
            assertEquals("Heartbeat must continue even before video is playing", Wire.PING, h.nextControl().type)
            assertFalse(h.field("playing").getBoolean(h.sender))
            assertTrue(h.controlWriterAlive)
            assertEquals(1L, h.terminalSent.count)
            assertNull(h.field("terminalWrittenAt").get(h.sender))
            assertFalse(h.field("mediaRetiring").getBoolean(h.sender))
            assertFalse(h.diagnostics.any { it.contains("stop_stage=TERMINAL_SENT") })
            h.admitVideoAfterAudioFailure()
            assertTrue(h.recovery.isActive(1))
            assertNull(h.outcome.failure)
        }
    }

    @Test fun fatalSessionErrorStopAndSessionEndStillTerminateControlWriter() {
        val messages = listOf(
            Wire.control(Wire.ERROR, 71, Wire.obj("code" to "AUDIO_FAILED", "message" to "fatal", "fatal" to true)),
            Wire.control(Wire.ERROR, 71, Wire.obj("code" to "INTERNAL", "message" to "session", "fatal" to false)),
            Wire.control(Wire.STOP, 71, Wire.obj("reason" to "user")),
            Wire.control(Wire.SESSION_END, 71, Wire.obj("reason" to "stopped"))
        )
        for (message in messages) Harness().use { h ->
            h.queueControl(message)
            h.queueControl(Wire.control(Wire.PONG, 71, Wire.obj("nonce" to 17)))
            h.startControlWriter()
            assertEquals(Wire.PING, h.nextControl().type)
            assertEquals(message.type, h.nextControl().type)
            h.assertControlWriterExited()
            assertTrue(h.terminalWriting)
            assertEquals(0L, h.terminalSent.count)
            assertNotNull(h.field("terminalWrittenAt").get(h.sender))
            assertTrue(h.diagnostics.any { it.contains("stop_stage=TERMINAL_SENT") })
            assertEquals(Wire.PONG, checkNotNull(h.pollControl()).type)
            assertNull(h.outcome.failure)
        }
    }

    @Test fun malformedTrackLocalErrorFailsControlWriteRatherThanBecomingNonterminal() {
        for (json in listOf(
            Wire.obj("code" to "AUDIO_FAILED", "message" to "missing identity", "fatal" to false),
            Wire.obj("code" to "AUDIO_FAILED", "message" to "wrong track", "fatal" to false,
                "track" to 1, "generation" to 1, "incarnation" to 2),
            Wire.obj("code" to "AUDIO_FAILED", "message" to "coerced fatal", "fatal" to "false",
                "track" to 2, "generation" to 1, "incarnation" to 2)
        )) Harness().use { h ->
            h.queueControl(Wire.control(Wire.ERROR, 71, json))
            h.startControlWriter()
            assertEquals(Wire.PING, h.nextControl().type)
            h.assertControlWriterExited()
            assertNotNull("Malformed audio ERROR must be reported", h.outcome.failure)
            assertTrue(h.diagnostics.toString(), h.diagnostics.any { it.contains("stop_origin=RECEIVER_WRITE") })
            assertNull(h.field("terminalWrittenAt").get(h.sender))
        }
    }

    @Test fun successfulLateAudioWriteDoesNotTurnStopOrSizeSwitchIntoARecoveryTimeout() {
        for (sizeSwitch in listOf(false, true)) Harness().use { h ->
            h.startWrite()
            if (sizeSwitch) assertTrue(h.sender.stopForSizeSwitch()) else h.sender.stop()
            h.expireRecoveryAndReleaseWrite()
            h.assertDelivered()
            assertNull(h.outcome.failure)
            assertFalse(h.retirements.toString(), h.retirements.any { it.message.orEmpty().contains("deadline") })
            if (sizeSwitch) assertTrue(h.authorization.requested)
        }
    }

    @Test fun successfulLateAudioWriteDuringCaptureRetirementDoesNotRecheckRecovery() {
        Harness().use { h ->
            h.startWrite()
            val captureCleanup = h.field("captureCleanup").get(h.sender)
            val cleanup = Thread(h.sender::retireTransport, "fixture-retirement")
            (h.field("terminalSent").get(h.sender) as CountDownLatch).countDown()
            (h.field("receiverReleased").get(h.sender) as CountDownLatch).countDown()
            (h.field("receiverTerminal").get(h.sender) as AtomicBoolean).set(true)
            try {
                synchronized(captureCleanup) {
                    cleanup.start()
                    await {
                        h.field("closing").getBoolean(h.sender) && cleanup.state == Thread.State.BLOCKED &&
                            cleanup.stackTrace.any { it.methodName == "closeCapture" }
                    }
                    h.expireRecoveryAndReleaseWrite()
                    h.assertDelivered()
                    assertNull(h.outcome.failure)
                    assertFalse(h.retirements.toString(), h.retirements.any { it.message.orEmpty().contains("deadline") })
                }
            } finally {
                h.release.countDown()
                cleanup.join(3000)
            }
            assertFalse(cleanup.isAlive)
            assertNull(h.outcome.failure)
        }
    }

    @Test fun activeLateAudioWriteRetiresOnlyItsIncarnationAtTheRecoveryDeadline() {
        Harness().use { h ->
            h.startWrite()
            h.expireRecoveryAndReleaseWrite()
            h.assertDelivered()
            val timeout = h.retirements.filterIsInstance<SenderV4Lane.AudioUnavailable>().single()
            assertEquals("TIMEOUT", timeout.code)
            assertTrue(timeout.message.orEmpty().contains("original ten-second deadline"))
            assertNull(h.transport.activeIncarnation)
            assertThrows(SenderV4Lane.AudioUnavailable::class.java) { h.transport.attach() }
            assertFalse(h.recovery.isActive(2))
            assertTrue("The healthy video incarnation must remain active", h.recovery.isActive(1))
            assertNull(h.outcome.failure)
        }
    }

    @Test fun transportWriteFailureAfterStopIsRetainedAsLaneFailureNotSuccessfulDelivery() {
        Harness(failWrite = true).use { h ->
            h.startWrite()
            h.sender.stop()
            h.expireRecoveryAndReleaseWrite()
            h.assertNotDelivered()
            assertTrue(h.retirements.toString(),
                h.retirements.any { it.message.orEmpty().startsWith("CONGESTION:") })
            assertNull(h.transport.activeIncarnation)
            assertNull("A retryable media transport failure must not become a control failure", h.outcome.failure)
        }
    }

    private class Harness(failWrite: Boolean = false) : AutoCloseable {
        val now = AtomicLong(1_000_000_000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retirements = ConcurrentLinkedQueue<Exception>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        private val workerErrors = ConcurrentLinkedQueue<Throwable>()
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        private val delivered = CompletableFuture<Message?>()
        private val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                socket.soTimeout = 3000
                val hello = WireV4.read(socket.inputStream)
                assertEquals(2, hello.json().getInt("incarnation"))
                WireV4.write(socket.outputStream, Message.json(Type.HELLO,
                    Wire.obj("channel" to "audio", "incarnation" to 2), 71))
                assertEquals(Type.STREAM_CONFIG, WireV4.read(socket.inputStream).type)
                val message = try { WireV4.read(socket.inputStream) } catch (_: EOFException) { null }
                delivered.complete(message)
                assertEquals(-1, socket.inputStream.read())
            }
        }
        val sender = SenderSession(Mockito.mock(Context::class.java), Settings(),
            ReceiverTarget("127.0.0.1", 1), {}, {}, diagnostic = { diagnostics.add(it) })
        val outcome = field("outcome").get(sender) as SessionOutcome
        val authorization = field("sizeSwitch").get(sender) as SizeSwitchAuthorization
        private val mux = field("mux").get(sender) as MediaBudget
        private val controlWrites = LinkedBlockingQueue<Wire.Message>()
        private var controlWriter: Thread? = null
        val terminalSent get() = field("terminalSent").get(sender) as CountDownLatch
        val terminalWriting get() = field("terminalWriting").getBoolean(sender)
        val controlWriterAlive get() = controlWriter?.isAlive == true
        private val link = ReceiverLink(ReceiverTarget("127.0.0.1", 1))
        private val tracks = SenderV4Tracks(71, ReceiverTarget("127.0.0.1", 1), "a".repeat(64),
            mux, withVideo = true, withAudio = true, requestKeyFrame = {})
        val recovery = tracksField("recovery").get(tracks) as StreamRecoverySenderV4
        private val states = tracksField("tracks").get(tracks) as Map<*, *>
        private val state = checkNotNull(states[2])
        val transport = Mockito.spy(SenderV4Lane(ReceiverTarget("127.0.0.1", server.localPort),
            71, 2, "a".repeat(64), initialIncarnation = 1, writeFrame = { output, message ->
                if (message.type == Type.AUDIO_PACKET) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    if (failWrite) throw IOException("CONGESTION: fixture transport write failed")
                }
                WireV4.write(output, message)
            }))
        private val packet = Wire.Message(Wire.AUDIO_PACKET, 0, 71, 2, 1, 1_000_000, ByteArray(3840))
        private val worker = Thread({
            SenderV4Tracks::class.java.declaredMethods.single { it.name == "write" && it.parameterCount == 2 }
                .apply { isAccessible = true }.invoke(tracks, 2, state)
        }, "fixture-v4-audio-writer").apply {
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> workerErrors.add(error) }
        }

        init {
            StreamRecoverySenderV4::class.java.getDeclaredField("now").apply { isAccessible = true }
                .set(recovery, now::get)
            stateField("transport").set(state, transport)
            stateField("writer").set(state, worker)
            identity(1).set(LaneV4(71, 1, "a".repeat(64), 1))
            identity(2).set(transport.attach())
            transport.configure(1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
            assertTrue(transport.ready(Wire.Message(Wire.STREAM_READY, 0, 71, 2, 1, -1,
                Wire.obj("ok" to true, "incarnation" to 2).toString().toByteArray())))
            Mockito.doAnswer {
                retirements.add(it.getArgument(1))
                it.callRealMethod()
            }.`when`(transport).retire(Mockito.anyInt(), Mockito.any(Exception::class.java)
                ?: IOException("fixture"))
            Mockito.doAnswer {
                retirements.add(it.getArgument(0))
                it.callRealMethod()
            }.`when`(transport).terminateAudio(
                Mockito.any(SenderV4Lane.AudioUnavailable::class.java)
                    ?: SenderV4Lane.AudioUnavailable("TIMEOUT", "fixture"), Mockito.isNull())
            for ((name, value) in listOf("attached" to true, "streamRecovery" to true))
                ReceiverLink::class.java.getDeclaredField(name).apply { isAccessible = true }.setBoolean(link, value)
            ReceiverLink::class.java.getDeclaredField("v4Media").apply { isAccessible = true }.set(link, tracks)
            field("session").setLong(sender, 71)
            field("link").set(sender, link)
            field("v4Tracks").set(sender, tracks)
            for (name in listOf("requestSent", "acceptedSession", "playing", "established"))
                field(name).setBoolean(sender, true)
            recovery.config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
            recovery.config(2, 1, Wire.obj("codec" to "raw", "sampleRate" to 48000, "channels" to 2))
            for (track in 1..2) {
                recovery.attached(track, 1)
                forward(track, 1, checkNotNull(mux.pollV4(track, 1, 1)))
                assertTrue(recovery.ready(track, 1, 1))
            }
            val key = Wire.Message(Wire.VIDEO_FRAME, 1, 71, 1, 1, 1_000_000,
                byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte()))
            recovery.packet(key)
            forward(1, 1, checkNotNull(mux.pollV4(1, 1, 1)))
            assertTrue(recovery.keyProved(1, 1, key.pts))
            assertTrue(recovery.completed(1, 1, 1, key.pts))
            recovery.packet(packet)
            forward(2, 1, checkNotNull(mux.pollV4(2, 1, 1)))
            assertTrue(recovery.completed(2, 1, 1, packet.pts))
            assertTrue(recovery.retired(2, 1))
            recovery.attached(2, 2)
            forward(2, 2, checkNotNull(mux.pollV4(2, 2, 1)))
            assertTrue(recovery.ready(2, 2, 1))
            recovery.packet(packet)
        }

        private fun forward(track: Int, incarnation: Int, message: Wire.Message) {
            assertTrue(mux.beginWriteV4(track, incarnation, message))
            assertTrue(mux.markForwardedV4(track, incarnation, message))
            assertTrue(recovery.written(track, incarnation, message))
            assertTrue(mux.endWriteV4(track, incarnation, message))
        }

        @Suppress("UNCHECKED_CAST")
        private fun identity(track: Int): AtomicReference<LaneV4?> {
            val selected = checkNotNull(states[track])
            return selected.javaClass.getDeclaredField("identity").apply { isAccessible = true }
                .get(selected) as AtomicReference<LaneV4?>
        }
        fun field(name: String) = SenderSession::class.java.getDeclaredField(name).apply { isAccessible = true }
        private fun tracksField(name: String) = SenderV4Tracks::class.java.getDeclaredField(name).apply { isAccessible = true }
        private fun stateField(name: String) = state.javaClass.getDeclaredField(name).apply { isAccessible = true }
        fun startWrite() {
            worker.start()
            assertTrue("Audio write did not start", entered.await(2, TimeUnit.SECONDS))
        }
        fun failAudio(code: String) {
            SenderV4Tracks::class.java.declaredMethods.single { it.name == "terminalAudio" }
                .apply { isAccessible = true }.invoke(tracks, code, "unverified source mapping", false, null)
            assertFalse(tracks.isActive(2))
        }
        fun prepareVideoStartup() {
            assertTrue(recovery.retired(1, 1))
            recovery.attached(1, 2)
            identity(1).set(LaneV4(71, 1, "a".repeat(64), 2))
            forward(1, 2, checkNotNull(mux.pollV4(1, 2, 1000)))
            assertTrue(recovery.ready(1, 2, 1))
        }
        fun pollControl() = mux.pollLane(0, 1000)
        fun queueControl(message: Wire.Message) = mux.offer(message)
        fun startControlWriter() {
            val connected = Mockito.mock(ReceiverLink::class.java)
            Mockito.doAnswer {
                val message = it.getArgument<Wire.Message>(0)
                Wire.write(java.io.ByteArrayOutputStream(), message)
                controlWrites.add(message)
                null
            }.`when`(connected).send(Mockito.any(Wire.Message::class.java)
                ?: Wire.control(Wire.PING, 71, Wire.obj("nonce" to 0)))
            field("link").set(sender, connected)
            field("playing").setBoolean(sender, false)
            (field("trace").get(sender) as SessionStopTrace).phase(SessionStopTrace.Phase.CAPTURE_START)
            controlWriter = Thread({
                SenderSession::class.java.getDeclaredMethod("writeLoop", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(sender, 0)
            }, "fixture-control-writer").apply {
                uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> workerErrors.add(error) }
                start()
            }
        }
        fun nextControl() = checkNotNull(controlWrites.poll(3, TimeUnit.SECONDS)) {
            "Control writer stopped before the queued response or heartbeat"
        }
        fun assertControlWriterExited() {
            checkNotNull(controlWriter).join(3000)
            assertFalse(controlWriterAlive)
            assertNoWorkerErrors()
        }
        fun admitVideoAfterAudioFailure() {
            val frame = Wire.Message(Wire.VIDEO_FRAME, 1, 71, 1, 1, 1_020_000,
                byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte()))
            sender.packet(frame)
            val admitted = checkNotNull(mux.pollV4(1, 2, 1000))
            assertEquals(frame, admitted)
            forward(1, 2, admitted)
            assertTrue(recovery.keyProved(2, 1, admitted.pts))
            assertTrue(recovery.completed(1, 2, 1, admitted.pts))
        }
        fun assertDelivered() {
            val received = checkNotNull(delivered.get(2, TimeUnit.SECONDS))
            assertEquals(Type.AUDIO_PACKET, received.type)
            assertEquals(packet.session, received.session)
            assertEquals(packet.track, received.track)
            assertEquals(packet.generation.toLong(), received.generation)
            assertEquals(packet.pts, received.ptsUs)
            assertEquals(packet.flags, received.flags)
            assertArrayEquals(packet.payload, received.payload)
        }
        fun assertNotDelivered() = assertNull(delivered.get(2, TimeUnit.SECONDS))
        fun expireRecoveryAndReleaseWrite() {
            now.set(11_000_000_000)
            release.countDown()
            val locks = MediaBudget::class.java.getDeclaredField("laneLocks").apply { isAccessible = true }
                .get(mux) as Array<*>
            val conditions = MediaBudget::class.java.getDeclaredField("conditions").apply { isAccessible = true }
                .get(mux) as Array<*>
            val pending = MediaBudget::class.java.getDeclaredField("pendingWrites").apply { isAccessible = true }
                .get(mux) as java.util.concurrent.atomic.AtomicReferenceArray<*>
            val lock = locks[2] as java.util.concurrent.locks.ReentrantLock
            lock.lock()
            try {
                var remaining = TimeUnit.SECONDS.toNanos(3)
                while (pending.get(2) != null && remaining > 0)
                    remaining = (conditions[2] as java.util.concurrent.locks.Condition).awaitNanos(remaining)
                assertNull("Write completion did not finish", pending.get(2))
            } finally { lock.unlock() }
            worker.interrupt()
            worker.join(2000)
            assertFalse(worker.isAlive)
            assertNoWorkerErrors()
        }
        override fun close() {
            release.countDown()
            worker.interrupt()
            controlWriter?.interrupt()
            controlWriter?.join(3000)
            assertFalse(controlWriterAlive)
            link.close()
            tracks.close()
            worker.join(3000)
            (field("timer").get(sender) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
            server.close()
            peer.get(3, TimeUnit.SECONDS)
            assertFalse(worker.isAlive)
            assertNoWorkerErrors()
        }
        private fun assertNoWorkerErrors() {
            workerErrors.peek()?.let { throw AssertionError("Audio writer failed", it) }
        }
    }

    companion object {
        private fun await(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!condition() && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("Write completion did not finish", condition())
        }
    }
}
