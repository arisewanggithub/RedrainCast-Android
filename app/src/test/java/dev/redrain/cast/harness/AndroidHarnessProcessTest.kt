package dev.redrain.cast.harness

import dev.screencopy.sender.*
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.*
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.net.ReceiverControlObservation
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Message as ReceiverMessage
import org.screencopy.receiver.protocol.Wire as ReceiverWire
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class AndroidHarnessProcessTest {
    @Test(timeout = 20000) fun v4ReceiverEvidenceExcludesMediaHelloAndSettles() {
        val observation = ReceiverControlObservation()
        ReceiverServer.forProtocolTests("V4 control evidence", protocolVersionForTests = 4,
            bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
            controlObservation = observation).use { server ->
            server.start()
            val port = boundLoopbackPort(server)
            Socket("127.0.0.1", port).use { control ->
                control.soTimeout = 3000
                val accepted = receiverHandshake(control, false)
                Socket("127.0.0.1", port).use { video ->
                    video.soTimeout = 3000
                    org.screencopy.receiver.protocol.WireV4.write(video.outputStream,
                        ReceiverMessage.json(Type.HELLO, JSONObject().put("role", "media")
                            .put("channel", "video").put("token", accepted.getString("mediaToken"))
                            .put("incarnation", 1), 41))
                    assertEquals(Type.HELLO, org.screencopy.receiver.protocol.WireV4.read(video.inputStream).type)
                    org.screencopy.receiver.protocol.WireV4.write(control.outputStream,
                        ReceiverMessage.json(Type.STOP, JSONObject().put("reason", "test"), 41))
                    assertEquals(Type.SESSION_END,
                        org.screencopy.receiver.protocol.WireV4.read(control.inputStream).type)
                }
            }
        }
        observation.completion.get(3, TimeUnit.SECONDS)
        val records = mutableListOf<JSONObject>()
        HarnessReceiverEvidence(observation, false) { _, fields -> records.add(fields) }.publish()
        assertTrue(records.last().getBoolean("complete"))
        assertEquals(1, records.count { it.optString("stage") == "helloAck" })
        assertEquals(1, records.dropLast(1).map { it.getString("connectionOrdinal") }.distinct().size)
    }

    @Test(timeout = 20000) fun receiverControlEvidenceExcludesBothRealV4MediaHelloReplies() {
        for (selected in listOf(true, false)) {
            val observation = ReceiverControlObservation()
            ReceiverServer.forProtocolTests("Receiver control and media evidence",
                bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
                controlObservation = observation).use { server ->
                server.start()
                val port = boundLoopbackPort(server)
                Socket("127.0.0.1", port).use { control ->
                    control.soTimeout = 3000
                    val accepted = receiverHandshake(control, selected, audio = true)
                    Socket("127.0.0.1", port).use { video ->
                        Socket("127.0.0.1", port).use { audio ->
                            for ((socket, channel) in listOf(video to "video", audio to "audio")) {
                                socket.soTimeout = 3000
                                ReceiverWire.write(socket.outputStream, ReceiverMessage.json(Type.HELLO,
                                    JSONObject().put("role", "media").put("channel", channel)
                                        .put("token", accepted.getString("mediaToken")).put("incarnation", 1), 41))
                                assertEquals(Type.HELLO, ReceiverWire.read(socket.inputStream).type)
                            }
                            ReceiverWire.write(control.outputStream,
                                ReceiverMessage.json(Type.STOP, JSONObject().put("reason", "test"), 41))
                            assertReceiverEnd(control)
                        }
                    }
                }
            }
            observation.completion.get(3, TimeUnit.SECONDS)
            val records = mutableListOf<JSONObject>()
            HarnessReceiverEvidence(observation, selected) { _, fields -> records.add(fields) }.publish()
            assertTrue(records.last().getBoolean("complete"))
            assertEquals(1, records.count { it.optString("stage") == "helloAck" })
            assertEquals(1, records.dropLast(1).map { it.getString("connectionOrdinal") }.distinct().size)
        }
    }

    @Test(timeout = 20000) fun fastPeerRequestCannotOvertakeActualHelloWriteOrHideItsFailure() {
        for (writeFails in listOf(false, true)) {
            val observations = java.util.concurrent.atomic.AtomicInteger()
            val subsequentObservation = java.util.concurrent.CountDownLatch(1)
            val scope = ReceiverControlObservation(clock = {
                if (observations.incrementAndGet() > 2) subsequentObservation.countDown()
                System.nanoTime()
            })
            val flushed = java.util.concurrent.CountDownLatch(1)
            val requestRead = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            ReceiverServer.forProtocolTests("Fast peer control evidence",
                bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
                controlObservation = scope, controlRequestReadForTests = { requestRead.countDown() },
                v4ControlWriteForTests = { socket, message ->
                    ReceiverWire.write(socket.outputStream, message)
                    if (message.type == Type.HELLO) {
                        flushed.countDown()
                        check(release.await(3, TimeUnit.SECONDS))
                        if (writeFails) throw java.io.IOException("modeled failure after HELLO flush")
                    }
                }).use { server ->
                server.start()
                Socket("127.0.0.1", boundLoopbackPort(server)).use { peer ->
                    peer.soTimeout = 3000
                    val handshake = java.util.concurrent.CompletableFuture.supplyAsync { receiverHandshake(peer, false) }
                    try {
                        assertTrue(flushed.await(2, TimeUnit.SECONDS))
                        assertTrue(requestRead.await(2, TimeUnit.SECONDS))
                        assertFalse(subsequentObservation.await(150, TimeUnit.MILLISECONDS))
                        release.countDown()
                        if (writeFails) org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
                            handshake.get(3, TimeUnit.SECONDS)
                        } else {
                            handshake.get(3, TimeUnit.SECONDS)
                            ReceiverWire.write(peer.outputStream,
                                ReceiverMessage.json(Type.STOP, JSONObject().put("reason", "test"), 41))
                            assertReceiverEnd(peer)
                        }
                    } finally { release.countDown() }
                }
            }
            scope.completion.get(3, TimeUnit.SECONDS)
            if (writeFails) {
                assertTrue(scope.failed)
                org.junit.Assert.assertThrows(HarnessFailure::class.java) {
                    HarnessReceiverEvidence(scope, false) { _, _ -> }.publish()
                }
            } else HarnessReceiverEvidence(scope, false) { _, _ -> }.publish()
        }
    }

    private fun assertReceiverEnd(peer: Socket) {
        for (ignored in 0 until 32) {
            val message = ReceiverWire.read(peer.inputStream)
            if (message.type == Type.SESSION_END) return
            assertEquals(Type.STATUS, message.type)
        }
        throw AssertionError("Receiver did not send SESSION_END")
    }

    @Test(timeout = 30000) fun senderCoreAdmissionRequiresReaderAndOuterFinishedCallbackSettlement() {
        for (selected in listOf(true, false)) {
            val observation = senderObservationSession(selected, false)
            var complete = false
            var count = 0
            var fence: JSONObject? = null
            val admitted = mutableListOf<JSONObject>()
            try {
                HarnessSenderEvidence(observation) { name, fields ->
                    if (name == "sender-intake-evidence") {
                        fence = fields
                        complete = fields.getBoolean("complete")
                    } else {
                        count++
                        admitted.add(fields)
                    }
                }.publish()
            } catch (error: HarnessFailure) {
                throw AssertionError("Sender selected=$selected fence=$fence admitted=$admitted", error)
            }
            assertTrue(complete)
            assertEquals(selected, observation.selected)
            if (selected) assertTrue(count >= 2) else assertEquals(0, count)
        }
    }

    @Test(timeout = 15000) fun senderFinishedCallbackFailureCannotCertifySuccessfulLocalIntake() {
        val observation = senderObservationSession(true, true)
        assertTrue(observation.readerSettlementSucceeded)
        assertTrue(!observation.producerCompleted)
        assertTrue(observation.producerSettlement.isCompletedExceptionally)
        assertTrue(observation.failed)
        org.junit.Assert.assertThrows(HarnessFailure::class.java) {
            HarnessSenderEvidence(observation) { _, _ -> }.publish()
        }
    }

    private fun senderObservationSession(selected: Boolean, failFinished: Boolean): SenderIntakeObservation {
        val observation = SenderIntakeObservation()
        val started = java.util.concurrent.CountDownLatch(1)
        val streaming = java.util.concurrent.CountDownLatch(1)
        val periodicWritten = java.util.concurrent.CountDownLatch(1)
        val finishing = java.util.concurrent.CountDownLatch(1)
        val releaseFinished = java.util.concurrent.CountDownLatch(1)
        val source = AtomicReference<ScrcpyAdapter.Sink>()
        val sourceSession = AtomicLong()
        val statuses = ArrayBlockingQueue<String>(16)
        val capture = Mockito.mock(ProjectionCapture::class.java)
        val fallbackSink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(capture)
            .validate(Mockito.any(Settings::class.java) ?: Settings())
        Mockito.doAnswer {
            val sink = it.getArgument<ScrcpyAdapter.Sink>(2)
            source.set(sink)
            sourceSession.set(it.getArgument(1))
            sink.config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
            started.countDown()
            null
        }.`when`(capture).start(
            Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: fallbackSink)
        Mockito.doAnswer {
            checkNotNull(source.get()).packet(Wire.Message(Wire.VIDEO_FRAME, 1, sourceSession.get(), 1, 1,
                System.nanoTime() / 1000, byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())))
            null
        }.`when`(capture).requestKeyFrame()
        ReceiverServer.forProtocolTests("Sender evidence modeled control peer",
            bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, ModeledDecoder({}, {}), generation)
            },
            audioFactory = { _, _, _ -> throw AssertionError("Audio disabled in sender evidence fixture") },
            v4ControlWriteForTests = { socket, message ->
                val written = if (!selected && message.type == Type.HELLO)
                    message.copy(payload = message.json().apply { remove("sessionTelemetry") }.toString().toByteArray())
                else message
                ReceiverWire.write(socket.outputStream, written)
                if (written.type == Type.STATUS && written.json().optString("state") == "session-telemetry" &&
                    !written.json().getBoolean("final")) periodicWritten.countDown()
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply { audio = false },
                ReceiverTarget("127.0.0.1", boundLoopbackPort(receiver)), {
                    if (!statuses.offer(it.take(160))) throw AssertionError("Sender fixture status overflow")
                    if (it == "Streaming") streaming.countDown()
                }, {
                    finishing.countDown()
                    check(releaseFinished.await(5, TimeUnit.SECONDS))
                    if (failFinished) throw IllegalStateException("modeled finished callback failure")
                }, {}, captureFactory = { _, _, _, _ -> capture }, intakeObservation = observation).also {
                    it.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
                }
            val running = java.util.concurrent.CompletableFuture.runAsync { sender.run() }
            try {
                assertTrue("Sender never reached modeled capture", started.await(5, TimeUnit.SECONDS))
                assertTrue("Sender never established modeled streaming: $statuses", streaming.await(5, TimeUnit.SECONDS))
                if (selected) assertTrue("Receiver never wrote periodic telemetry", periodicWritten.await(3, TimeUnit.SECONDS))
                sender.stop()
                assertTrue("Sender cleanup did not reach finished callback", finishing.await(7, TimeUnit.SECONDS))
                assertTrue(observation.readerSettlementSucceeded)
                assertTrue(!observation.producerCompleted)
                releaseFinished.countDown()
                if (failFinished) org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
                    running.get(5, TimeUnit.SECONDS)
                } else running.get(5, TimeUnit.SECONDS)
            } finally {
                releaseFinished.countDown()
                sender.stop()
                if (!running.isDone) {
                    if (failFinished) org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
                        running.get(5, TimeUnit.SECONDS)
                    } else running.get(5, TimeUnit.SECONDS)
                }
            }
        }
        return observation
    }

    @Test(timeout = 20000) fun receiverCorePublishesActualHandshakeFlushAndJoinedControlOnlyStop() {
        for (selected in listOf(true, false)) {
            val observation = ReceiverControlObservation()
            ReceiverServer.forProtocolTests("Receiver evidence control-only test",
                bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
                controlObservation = observation).use { server ->
                server.start()
                Socket("127.0.0.1", boundLoopbackPort(server)).use { peer ->
                    peer.soTimeout = 3000
                    receiverHandshake(peer, selected)
                    ReceiverWire.write(peer.outputStream,
                        ReceiverMessage.json(Type.STOP, JSONObject().put("reason", "test"), 41))
                    var terminal: ReceiverMessage? = null
                    for (ignored in 0 until 32) {
                        val message = ReceiverWire.read(peer.inputStream)
                        if (message.type == Type.SESSION_END) { terminal = message; break }
                        assertEquals(Type.STATUS, message.type)
                    }
                    assertEquals(Type.SESSION_END, checkNotNull(terminal).type)
                }
            }
            observation.completion.get(3, TimeUnit.SECONDS)
            var completed = false
            var fence: JSONObject? = null
            try {
                HarnessReceiverEvidence(observation, selected) { name, fields ->
                    if (name == "receiver-control-evidence") {
                        fence = fields
                        completed = fields.getBoolean("complete")
                    }
                }.publish()
            } catch (error: HarnessFailure) {
                throw AssertionError("Receiver selected=$selected fence=$fence", error)
            }
            assertTrue(completed)
        }
    }

    @Test(timeout = 10000) fun flushedAcceptWithFailingWriteCallbackCannotCertifyReceiverEvidence() {
        val observation = ReceiverControlObservation()
        ReceiverServer.forProtocolTests("Receiver evidence callback failure",
            bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
            controlObservation = observation, v4ControlWriteForTests = { socket, message ->
                ReceiverWire.write(socket.outputStream, message)
                if (message.type == Type.SESSION_ACCEPT) throw java.io.IOException("modeled after-flush callback failure")
            }).use { server ->
            server.start()
            Socket("127.0.0.1", boundLoopbackPort(server)).use { peer ->
                peer.soTimeout = 3000
                receiverHandshake(peer, false)
            }
        }
        observation.completion.get(3, TimeUnit.SECONDS)
        assertTrue(observation.failed)
        org.junit.Assert.assertThrows(HarnessFailure::class.java) {
            HarnessReceiverEvidence(observation, false) { _, _ -> }.publish()
        }
    }

    private fun receiverHandshake(peer: Socket, selected: Boolean, audio: Boolean = false): JSONObject {
        fun write(message: ReceiverMessage) = ReceiverWire.write(peer.outputStream, message)
        fun read() = ReceiverWire.read(peer.inputStream)
        fun capability(body: JSONObject) = body.also {
            if (selected) it.put("sessionTelemetry", dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability())
        }
        val hello = capability(org.screencopy.receiver.protocol.V4Fixtures
            .hello("sender", "modeled control-only peer"))
        write(ReceiverMessage.json(Type.HELLO, hello))
        assertEquals(Type.HELLO, read().type)
        val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,
            "maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},
            "audio":{"enabled":$audio,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
        org.screencopy.receiver.protocol.ReceiverOptionProtocol.apply(request,
            org.screencopy.receiver.protocol.ReceiverOptions(videoQueueLimitMs = 250,
                audioQueueLimitMs = 250.takeIf { audio }),
            videoEnabled = true, audioEnabled = audio)
        org.screencopy.receiver.protocol.VideoClockProtocol.apply(request, true, true, audio)
        write(ReceiverMessage.json(Type.SESSION_REQUEST, capability(request), 41))
        val response = read()
        assertEquals(response.json().optString("message").take(256), Type.SESSION_ACCEPT, response.type)
        return response.json()
    }

    @Test fun process() {
        assumeTrue(System.getProperty("android.harness.child") == "true")
        val output = PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8")
        val owner = HarnessProcess(HarnessCommands(System.`in`), output)
        owner.run()
    }

    @Test(timeout = 10000) fun realListenerBindsOnlyIpv4LoopbackAndReportsItsActualPort() {
        ReceiverServer.forProtocolTests("Loopback binding guard",
            bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false).use { server ->
            server.start()
            val port = boundLoopbackPort(server)
            assertTrue(port in 1..65535)
            assertEquals(server.listeningPort, port)
        }
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            System.setProperty("android.harness.child", "true")
            System.setOut(System.err)
            val result = JUnitCore().run(Request.method(AndroidHarnessProcessTest::class.java, "process"))
            if (!result.wasSuccessful()) {
                result.failures.forEach { System.err.println("harness-test-failure=${it.exception.javaClass.simpleName}") }
                exitProcess(1)
            }
            exitProcess(0)
        }
    }
}

private class HarnessProcess(private val commands: HarnessCommands, output: java.io.OutputStream) {
    private val wake = Semaphore(0)
    private val events = HarnessEvents(output, wake = wake::release)
    private val pending = ArrayBlockingQueue<JSONObject>(64)
    private val failure = AtomicReference<String?>()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "harness-deadline").apply { isDaemon = true } }
    @Volatile private var identity = HarnessIdentity("unknown", "unknown", "unknown")
    private var receiver: ReceiverServer? = null
    private var sender: SenderSession? = null
    private var telemetryEvidence: HarnessTelemetry? = null
    private var receiverObservation: ReceiverControlObservation? = null
    private var senderObservation: SenderIntakeObservation? = null
    private var senderThread: Thread? = null
    private var role = ""
    private var stopped = false
    private val commandIds = mutableSetOf<String>()
    private val accepted = AtomicBoolean()
    private val sessionEnd = AtomicBoolean()
    private val videoProof = AtomicBoolean()
    private val audioProof = AtomicBoolean()
    private val videoDisposed = AtomicBoolean()
    private val audioDisposed = AtomicBoolean()
    private val captureDisposed = AtomicBoolean()
    private val source = AtomicReference<ScrcpyAdapter.Sink?>()
    private val sourceSession = AtomicLong()
    private val keySent = AtomicBoolean()
    private val audioProducer = Executors.newSingleThreadScheduledExecutor { Thread(it, "modeled-capture").apply { isDaemon = true } }

    private fun fail(code: String) {
        failure.compareAndSet(null, code)
        wake.release()
    }

    private fun event(name: String, configure: (JSONObject) -> Unit = {}) {
        val value = identity.event(name)
        configure(value)
        events.offer(value)
    }

    private fun proof(kind: String, track: Int, generation: Long, pts: Long) {
        if (kind == "source-queued" || kind == "video-rendered" || kind == "audio-submitted") {
            if (track == 1) videoProof.set(true) else audioProof.set(true)
        }
        event("proof") { it.put("kind", kind).put("track", track).put("generation", generation)
            .put("ptsUs", pts.toString()) }
    }

    fun run() {
        val reader = Thread({
            try {
                while (true) {
                    val command = commands.next() ?: run { fail("INPUT_EOF"); return@Thread }
                    if (!pending.offer(command)) { fail("COMMAND_QUEUE_OVERFLOW"); return@Thread }
                    wake.release()
                }
            } catch (error: HarnessFailure) { fail(error.code) }
            catch (_: java.io.IOException) { fail("INPUT_IO") }
        }, "harness-command-reader").apply { isDaemon = true; start() }
        timer.schedule({ fail("RUN_TIMEOUT") }, 90, TimeUnit.SECONDS)
        var code = "OK"
        try {
            var done = false
            while (!done) {
                wake.acquire()
                failure.get()?.let { throw HarnessFailure(it) }
                events.failure.get()?.let { throw HarnessFailure(it) }
                while (true) {
                    val command = pending.poll() ?: break
                    val correlation = HarnessIdentity.from(command)
                    if (!commandIds.add(correlation.id)) throw HarnessFailure("DUPLICATE_COMMAND")
                    if (role.isNotEmpty() && (correlation.run != identity.run || correlation.scenario != identity.scenario))
                        throw HarnessFailure("CORRELATION_MISMATCH")
                    identity = correlation
                    val name = command.optString("command")
                    val fields = setOf("run", "scenario", "id", "command") +
                        if (name == "start") setOf("role") + if (command.optString("role") == "sender") setOf("port") else emptySet()
                        else emptySet()
                    if (command.keys().asSequence().toSet() != fields) throw HarnessFailure("INVALID_COMMAND")
                    when (name) {
                        "start" -> {
                            if (role.isNotEmpty()) throw HarnessFailure("ALREADY_STARTED")
                            if (identity.scenario !in setOf("baseline", "telemetry-v2", "telemetry-fallback"))
                                throw HarnessFailure("UNSUPPORTED_SCENARIO")
                            role = command.optString("role")
                            if (identity.scenario != "baseline") {
                                telemetryEvidence = HarnessTelemetry(role, identity.scenario == "telemetry-v2") { name, fields ->
                                    event(name) { value ->
                                        fields.keys().forEach { key -> value.put(key, fields.get(key)) }
                                    }
                                }
                            }
                            when (role) {
                                "receiver" -> startReceiver()
                                "sender" -> {
                                    val port = command.opt("port") as? Int ?: throw HarnessFailure("INVALID_PORT")
                                    if (port !in 1..65535) throw HarnessFailure("INVALID_PORT")
                                    startSender(port)
                                }
                                else -> throw HarnessFailure("INVALID_ROLE")
                            }
                        }
                        "stop" -> {
                            if (role != "sender" || !accepted.get()) throw HarnessFailure("NOT_ACCEPTED")
                            stopped = true
                            event("stop-requested")
                            audioProducer.shutdownNow()
                            checkNotNull(sender).stop()
                        }
                        "finish" -> {
                            if (!sessionEnd.get()) throw HarnessFailure("MISSING_SESSION_END")
                            if (!accepted.get() || !videoProof.get() || !audioProof.get())
                                throw HarnessFailure("MISSING_TRACK_PROOF")
                            telemetryEvidence?.verifyFinal()
                            done = true
                        }
                        else -> throw HarnessFailure("INVALID_COMMAND")
                    }
                }
                events.drain()
                events.failure.get()?.let { throw HarnessFailure(it) }
            }
            if (role == "sender" && !stopped) throw HarnessFailure("MISSING_STOP")
        } catch (error: HarnessFailure) {
            code = error.code
        } catch (_: Exception) {
            code = "HARNESS_EXCEPTION"
        } finally {
            timer.shutdownNow()
            audioProducer.shutdownNow()
            val cleanup = Executors.newSingleThreadExecutor { action ->
                Thread(action, "harness-cleanup").apply { isDaemon = true }
            }
            try {
                cleanup.submit {
                    sender?.stop()
                    senderThread?.join(7000)
                    if (senderThread?.isAlive == true) throw HarnessFailure("CLEANUP_TIMEOUT")
                    receiver?.close()
                }.get(12, TimeUnit.SECONDS)
                if (role == "receiver" && accepted.get() && (!videoDisposed.get() || !audioDisposed.get()))
                    code = "CLEANUP_INCOMPLETE"
                if (role == "sender" && accepted.get() && !captureDisposed.get()) code = "CLEANUP_INCOMPLETE"
            } catch (_: java.util.concurrent.TimeoutException) { code = "CLEANUP_TIMEOUT" }
            catch (_: java.util.concurrent.ExecutionException) { code = "CLEANUP_FAILED" }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); code = "CLEANUP_INTERRUPTED" }
            finally { cleanup.shutdownNow() }
            receiverObservation?.let { observation ->
                try {
                    observation.completion.get(5, TimeUnit.SECONDS)
                } catch (_: java.util.concurrent.TimeoutException) { observation.fail() }
                catch (_: java.util.concurrent.ExecutionException) { observation.fail() }
                catch (_: InterruptedException) { observation.fail(); Thread.currentThread().interrupt() }
                try {
                    HarnessReceiverEvidence(observation, identity.scenario == "telemetry-v2") { name, fields ->
                        event(name) { value -> fields.keys().forEach { key -> value.put(key, fields.get(key)) } }
                    }.publish()
                } catch (error: HarnessFailure) { if (code == "OK") code = error.code }
            }
            senderObservation?.let { observation ->
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                try {
                    observation.producerSettlement.get(5, TimeUnit.SECONDS)
                    observation.readerSettlement.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                } catch (_: java.util.concurrent.TimeoutException) { observation.fail() }
                catch (_: java.util.concurrent.ExecutionException) { observation.fail() }
                catch (_: InterruptedException) { observation.fail(); Thread.currentThread().interrupt() }
                try {
                    HarnessSenderEvidence(observation) { name, fields ->
                        event(name) { value -> fields.keys().forEach { key -> value.put(key, fields.get(key)) } }
                    }.publish()
                } catch (error: HarnessFailure) { if (code == "OK") code = error.code }
            }
            failure.get()?.let { if (code == "OK") code = it }
            events.failure.get()?.let { if (code == "OK") code = it }
            reader.interrupt()
            try {
                if (events.failure.get() == null) events.drain()
                events.terminal(identity, code == "OK", code)
            } catch (_: java.io.IOException) {
                code = "OUTPUT_IO"
            }
        }
        if (code != "OK") throw HarnessFailure(code)
    }

    private fun startReceiver() {
        if (identity.scenario != "baseline") receiverObservation = ReceiverControlObservation()
        receiver = ReceiverServer.forProtocolTests("Android modeled V4 harness", protocolVersionForTests = 4,
            bindAddress = InetAddress.getByName("127.0.0.1"), discoveryEnabled = false,
            controlObservation = receiverObservation,
            onFailure = {
                System.err.println("modeled-receiver-failure=${it.logMessage()}")
                fail("RECEIVER_FAILURE")
            },
            v4ControlWriteForTests = { socket, message ->
                org.screencopy.receiver.protocol.WireV4.write(socket.outputStream, message)
                telemetryEvidence?.observe(message.type.number, message.payload, true)
                if (message.type == Type.SESSION_END) {
                    sessionEnd.set(true)
                    event("session-end-sent")
                }
                if (message.type == Type.SESSION_ACCEPT) {
                    accepted.set(true)
                    event("accepted")
                }
                if (message.type == Type.STATUS) {
                    val json = message.json()
                    val state = json.optString("state")
                    if (state == "stream-recovery-key" || state == "stream-recovery-complete") {
                        val track = json.getInt("track")
                        val field = if (track == 1) "keyPtsUs" else "audioPtsUs"
                        val pts = json.getString(field).toLong()
                        val generation = json.getLong("generation")
                        proof(state, track, generation, pts)
                        if (track == 2 && state == "stream-recovery-complete")
                            proof("audio-submitted", track, generation, pts)
                    }
                }
            },
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed,
                    ModeledDecoder({ pts -> proof("video-rendered", 1, generation, pts) },
                        { videoDisposed.set(true) }), generation)
            },
            audioFactory = { format, clock, failed ->
                check(format.codec == "pcm" && format.sampleRate == 48000 && format.channels == 2)
                testAudioPlayer(format, clock, failed, { ModeledAudio { audioDisposed.set(true) } })
            }).also { it.start() }
        val boundPort = boundLoopbackPort(checkNotNull(receiver))
        event("ready") { it.put("host", "127.0.0.1").put("port", boundPort).put("protocol", 4) }
    }

    private fun startSender(port: Int) {
        val backend = Mockito.mock(ProjectionCapture::class.java)
        val unused = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(backend)
            .validate(Mockito.any(Settings::class.java) ?: Settings())
        Mockito.doAnswer { audioProducer.shutdownNow(); null }.`when`(backend).cancel()
        Mockito.doAnswer { captureDisposed.set(true); null }.`when`(backend).close()
        Mockito.doAnswer {
            sourceSession.set(it.getArgument(1))
            source.set(it.getArgument(2))
            accepted.set(true)
            // Capture starts only after SenderSession has validated ACCEPT and attached its media sockets.
            event("accepted")
            checkNotNull(source.get()).config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
            checkNotNull(source.get()).config(2, 1, CodecConfig.audio("raw", byteArrayOf()))
            audioProducer.scheduleAtFixedRate({
                try {
                    val pts = System.nanoTime() / 1000
                    checkNotNull(source.get()).packet(Wire.Message(Wire.AUDIO_PACKET, 0, sourceSession.get(), 2, 1,
                        pts, ByteArray(3840) { index -> if (index % 2 == 0) 1 else 0 }))
                    proof("source-queued", 2, 1, pts)
                } catch (error: Exception) {
                    if (!audioProducer.isShutdown) {
                        System.err.println("modeled-capture-failure=${error.javaClass.simpleName}")
                        error.stackTrace.take(5).forEach { frame ->
                            System.err.println("modeled-capture-frame=${frame.className}.${frame.methodName}:${frame.lineNumber}")
                        }
                        fail("CAPTURE_FAILED")
                    }
                }
            }, 0, 20, TimeUnit.MILLISECONDS)
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unused)
        Mockito.doAnswer {
            if (keySent.compareAndSet(false, true)) {
                val pts = System.nanoTime() / 1000
                checkNotNull(source.get()).packet(Wire.Message(Wire.VIDEO_FRAME, 1, sourceSession.get(), 1, 1,
                    pts, byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())))
                proof("source-queued", 1, 1, pts)
            }
            null
        }.`when`(backend).requestKeyFrame()
        val controlSocketFactory = {
            ObservedSocket({ message ->
                telemetryEvidence?.observe(message.type, message.payload, false)
                if (message.type == Wire.SESSION_END) {
                    sessionEnd.set(true)
                    event("session-end-observed")
                }
            }, { message ->
                telemetryEvidence?.observe(message.type, message.payload, true)
                if (message.type == Wire.STOP) event("stop-sent")
            })
        }
        if (identity.scenario != "baseline") senderObservation = SenderIntakeObservation()
        sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply {
            audioCodec = "raw"; maxSize = 640; maxFps = 60
        }, ReceiverTarget("127.0.0.1", port), status = {
            if (it.startsWith("Error:")) fail("SENDER_FAILURE")
            if (it == "Streaming") event("streaming")
        }, finished = { event("sender-finished") }, diagnostic = { line ->
            if (line.startsWith("sender_session_failure ")) {
                val json = JSONObject(line.substringAfter(' '))
                System.err.println("modeled-sender-failure phase=${json.optString("phase")} origin=${json.optString("origin")}" +
                    " summary=${json.optString("summary")} root=${json.optString("root_exception")}")
                json.optJSONArray("stack")?.let { frames ->
                    repeat(frames.length()) { System.err.println(frames.getString(it)) }
                }
            }
        },
            controlSocketFactoryForTests = controlSocketFactory, mandatoryV4 = true,
            captureFactory = { _, _, _, _ -> backend },
            intakeObservation = senderObservation).also {
            it.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
        }
        event("started") { it.put("protocol", 4) }
        senderThread = Thread(checkNotNull(sender), "android-v4-core-sender").apply { start() }
    }
}

private fun boundLoopbackPort(server: ReceiverServer): Int {
    val listener = ReceiverServer::class.java.getDeclaredField("listener").apply { isAccessible = true }
        .get(server) as? java.net.ServerSocket ?: throw HarnessFailure("NOT_LISTENING")
    if (!listener.isBound || listener.isClosed || listener.inetAddress.hostAddress != "127.0.0.1" ||
        !listener.inetAddress.isLoopbackAddress || listener.inetAddress.isAnyLocalAddress ||
        listener.localPort !in 1..65535)
        throw HarnessFailure("NON_LOOPBACK_BIND")
    return listener.localPort
}

private class ModeledDecoder(private val proof: (Long) -> Unit,
                             private val disposed: () -> Unit) : VideoDecoder {
    override val description = "modeled H264 decoder (no native decoding)"
    override val supportsRenderedStatistics = true
    private val outputs = ConcurrentLinkedQueue<VideoOutput>()
    private var listener: (Long, Long) -> Unit = { _, _ -> }
    private var pts = -1L
    private val buffer = ByteBuffer.allocate(4096)
    override fun renderedStatistics(listener: (Long, Long) -> Unit) { this.listener = listener }
    override fun dequeueInput() = 0
    override fun input(index: Int): ByteBuffer = buffer.apply { clear() }
    override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
        require(size in 1..4096)
        val accessUnit = ByteArray(size)
        buffer.duplicate().apply { position(0); limit(size) }.get(accessUnit)
        val key = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())
        val delta = byteArrayOf(0, 0, 0, 1, 0x41, 0xc0.toByte())
        require(accessUnit.contentEquals(if (keyFrame) key else delta)) { "Unsupported modeled H264 access unit" }
        outputs.offer(VideoOutput(0, ptsUs, size, 0))
    }
    override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { pts = it.ptsUs }
    override fun releaseOutput(index: Int, renderAtNs: Long?) {
        if (renderAtNs != null) {
            listener(pts, System.nanoTime())
            proof(pts)
        }
    }
    override fun close() = disposed()
}

private class ModeledAudio(private val disposed: () -> Unit) : AudioOutput {
    private val frames = AtomicLong()
    override val underrunCount = 0
    override val playbackActive = true
    override fun play() {}
    override fun pause() {}
    override fun write(samples: ShortArray, offset: Int, count: Int): Int {
        require(offset >= 0 && count >= 0 && offset + count <= samples.size && count % 2 == 0)
        frames.addAndGet(count / 2L)
        return count
    }
    override fun timing(): AudioOutputTiming {
        val n = frames.get()
        return AudioOutputTiming(48000, 5760, n, n, n, 0, AudioClockSource.TIMESTAMP,
            qualifiedTimestampFrames = n.takeIf { it > 0 })
    }
    override fun setSpeed(speed: Float) {}
    override fun close() = disposed()
}

/** Observes only already-read control bytes; never publishes payloads, tokens, or HELLO fields. */
private class ObservedSocket(private val observe: (Wire.Message) -> Unit,
                             private val written: (Wire.Message) -> Unit) : Socket() {
    private var observedInput: InputStream? = null
    private var observedOutput: java.io.OutputStream? = null
    private fun rawInput(): InputStream = super.getInputStream()
    private fun rawOutput(): java.io.OutputStream = super.getOutputStream()
    override fun getOutputStream(): java.io.OutputStream = observedOutput ?: object : java.io.OutputStream() {
        private val output = rawOutput()
        private val recorder = ControlFrameRecorder(written)
        override fun write(value: Int) { output.write(value); recorder.record(value) }
        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            output.write(bytes, offset, count)
            repeat(count) { recorder.record(bytes[offset + it].toInt() and 255) }
        }
        override fun flush() = output.flush()
    }.also { observedOutput = it }
    override fun getInputStream(): InputStream = observedInput ?: object : InputStream() {
        private val input = rawInput()
        private val recorder = ControlFrameRecorder(observe)
        override fun read(): Int = input.read().also { if (it >= 0) recorder.record(it) }
        override fun read(bytes: ByteArray, offset: Int, count: Int): Int =
            input.read(bytes, offset, count).also { n ->
                if (n > 0) repeat(n) { recorder.record(bytes[offset + it].toInt() and 255) }
            }
    }.also { observedInput = it }
}

private class ControlFrameRecorder(private val observe: (Wire.Message) -> Unit) {
    private val frame = ByteArray(40 + Wire.MAX_CONTROL)
    private var size = 0
    private var target = 40
    fun record(value: Int) {
        frame[size++] = value.toByte()
        if (size == 40) {
            val payload = ByteBuffer.wrap(frame, 8, 4).int
            if (payload !in 0..Wire.MAX_CONTROL) throw java.io.IOException("CONTROL_OVERFLOW")
            target = 40 + payload
        }
        if (size == target) {
            val message = org.screencopy.receiver.protocol.WireV4.read(ByteArrayInputStream(frame, 0, size))
            observe(Wire.Message(message.type.number, message.flags, message.session, message.track,
                message.generation.toInt(), message.ptsUs, message.payload))
            size = 0
            target = 40
        }
    }
}
