package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.BeforeClass
import org.mockito.Mockito
import org.screencopy.receiver.media.*
import org.screencopy.receiver.protocol.*
import org.screencopy.receiver.ui.FailureDiagnostic
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicBoolean

class OrderlyStopReceiverTest {
    @Test(timeout = 10_000) fun acceptedPeerFatalWinsOverLocalStopWhileFailureCallbackIsBlocked() {
        val failed = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val wroteStop = AtomicBoolean()
        val failures = ConcurrentLinkedQueue<String>()
        ReceiverServer.forProtocolTests("Receiver", onFailure = {
            failures.add(it.code)
            failed.countDown()
            check(releaseFailure.await(5, TimeUnit.SECONDS))
        }, v4ControlWriteForTests = { socket, message ->
            if (message.type == Type.STOP) wroteStop.set(true)
            WireV4.write(socket.outputStream, message)
        }).use { server ->
            server.start()
            control(server).use { peer ->
                negotiate(peer, withAudio = true, audioLed = true)
                val owner = owner(server)
                try {
                    send(peer, Type.ERROR, JSONObject().put("code", "PROTOCOL").put("message", "test").put("fatal", true))
                    assertTrue(failed.await(3, TimeUnit.SECONDS))
                    server.disconnect("test")
                    assertFalse((field(owner, "stopping") as AtomicBoolean).get())
                } finally { releaseFailure.countDown() }
                await { !server.busyForUpdate }
                assertFalse(wroteStop.get())
                assertEquals(listOf("PROTOCOL"), failures.toList())
            }
        }
    }

    @Test(timeout = 15_000) fun peerFatalBeforeAcceptClaimCancelsAcceptanceWhileFailureCallbackIsBlocked() {
        val atClaim = CountDownLatch(1)
        val releaseClaim = CountDownLatch(1)
        val atFailure = CountDownLatch(1)
        val releaseFailure = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<String>()
        ReceiverServer.forProtocolTests("Receiver", beforeSessionAcceptClaimForTests = {
            atClaim.countDown()
            check(releaseClaim.await(5, TimeUnit.SECONDS))
        }, controlObservedForTests = { message, boundary ->
            if (message.type == Type.SESSION_ACCEPT && boundary == "CANCELLED") cancelled.countDown()
        }, onFailure = {
            failures.add(it.code)
            atFailure.countDown()
            check(releaseFailure.await(5, TimeUnit.SECONDS))
        }).use { server ->
            server.start()
            control(server).use { peer ->
                sendNegotiation(peer, withAudio = true, audioLed = true)
                try {
                    assertTrue(atClaim.await(3, TimeUnit.SECONDS))
                    val owner = owner(server)
                    send(peer, Type.ERROR, JSONObject().put("code", "PROTOCOL").put("message", "test").put("fatal", true))
                    assertTrue(atFailure.await(3, TimeUnit.SECONDS))
                    releaseClaim.countDown()
                    assertTrue(cancelled.await(3, TimeUnit.SECONDS))
                    assertFalse(field(owner, "sessionAccepted") as Boolean)
                } finally {
                    releaseClaim.countDown()
                    releaseFailure.countDown()
                }
                await { !server.busyForUpdate }
                assertEquals(listOf("PROTOCOL"), failures.toList())
            }
        }
    }

    @Test(timeout = 10_000) fun fatalMediaFailureFencesBeforePublishingErrorAndRejectsPendingAdmission() {
        val probe = AtomicReference<(() -> Unit)?>(null)
        val failureThread = AtomicReference<Thread>()
        val failures = ConcurrentLinkedQueue<String>()
        ReceiverServer.forProtocolTests("Receiver", onFailure = { failures.add(it.code) }, timeMilliseconds = {
            if (Thread.currentThread() === failureThread.get()) probe.getAndSet(null)?.invoke()
            100_000L
        }).use { server ->
            server.start()
            control(server).use { peer ->
                negotiate(peer, withAudio = true, audioLed = true)
                val owner = owner(server)
                val error = field(owner, "connectionError") as AtomicReference<*>
                val presentation = checkNotNull((field(owner, "v4Lanes") as ReceiverV4Lanes).presentation)
                val worker = Any()
                presentation.install(1, worker)
                val clock = VideoSchedulingClock(-1, 100_000_000, 0, 21)
                val fatal = owner.javaClass.getDeclaredMethod("terminateMediaFailure", Exception::class.java,
                    String::class.java, Int::class.javaPrimitiveType, Long::class.javaObjectType,
                    Long::class.javaObjectType, Boolean::class.javaPrimitiveType,
                    Function0::class.java).apply { isAccessible = true }
                assertNull(presentation.admit(worker, 20, AudioLedPresentation.Mode.RECOVERY, true, false,
                    clock, { true }) {
                    val task = java.util.concurrent.FutureTask {
                        fatal.invoke(owner, ProtocolException("TIMEOUT", "test"), null, 0, null, null, true, null)
                    }
                    val thread = Thread(task, "fatal-media-test").also(failureThread::set)
                    synchronized(checkNotNull(field(server, "active"))) {
                        probe.set {
                            assertEquals("TIMEOUT", (error.get() as Pair<*, *>).first)
                            assertNull(presentation.admit(worker, 20, AudioLedPresentation.Mode.RECOVERY, true, false,
                                clock, { true }) { clock.readAtNs })
                        }
                        thread.start()
                        await { thread.state == Thread.State.BLOCKED || task.isDone }
                        assertNull(error.get())
                    }
                    assertEquals(true, task.get(3, TimeUnit.SECONDS))
                    clock.readAtNs
                })
                assertNull(probe.get())
                assertEquals(listOf("TIMEOUT"), failures.toList())
            }
        }
    }

    @Test(timeout = 15_000) fun preAcceptWatchdogAndStopKeepTheFirstOutcomeWithoutLiveDiagnostics() {
        for (stopFirst in listOf(false, true)) {
            val now = AtomicLong(1_000_000_000)
            val atWriter = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val failures = ConcurrentLinkedQueue<String>()
            val stopOnTimeout = AtomicReference<(() -> Unit)?>(null)
            ReceiverServer.forProtocolTests("Receiver", v4ControlTimeForTests = now::get,
                onFailure = { failures.add(it.code) },
                onStatus = { title, _ -> if (title == "Session timed out") stopOnTimeout.get()?.invoke() },
                beforeSessionAcceptClaimForTests = {
                    atWriter.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }).use { server ->
                server.start()
                control(server).use { peer ->
                    sendNegotiation(peer, withAudio = true, audioLed = true)
                    try {
                        assertTrue(atWriter.await(3, TimeUnit.SECONDS))
                        val owner = owner(server)
                        if (stopFirst) server.disconnect("test")
                        else stopOnTimeout.set { server.disconnect("test") }
                        now.addAndGet(10_000_000_000)
                        tick(owner)
                        assertEquals(-1, peer.inputStream.read())
                    } finally { resume.countDown() }
                    await { !server.busyForUpdate }
                    assertEquals(if (stopFirst) emptyList<String>() else listOf("TIMEOUT"), failures.toList())
                }
            }
        }
    }

    @Test(timeout = 15_000) fun localStopBeforeSessionAcceptClaimClosesWithoutTerminalFrame() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", beforeSessionAcceptClaimForTests = {
            entered.countDown()
            check(resume.await(5, TimeUnit.SECONDS))
        }).use { server ->
            server.start()
            control(server).use { peer ->
                sendNegotiation(peer, withAudio = true, audioLed = true)
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    assertFalse(field(owner(server), "sessionAccepted") as Boolean)
                    server.disconnect("test")
                    assertEquals(-1, peer.inputStream.read())
                } finally { resume.countDown() }
                await { !server.busyForUpdate }
            }
        }
    }

    @Test(timeout = 15_000) fun localStopAfterSessionAcceptClaimWritesAcceptBeforeStop() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failed = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", onFailure = failed::add, v4ControlWriteForTests = { socket, message ->
            if (message.type == Type.SESSION_ACCEPT) {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            WireV4.write(socket.outputStream, message)
        }).use { server ->
            server.start()
            control(server).use { peer ->
                sendNegotiation(peer, withAudio = true, audioLed = true)
                val stop = Thread { server.disconnect("test") }
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    val owner = owner(server)
                    assertTrue(field(owner, "sessionAccepted") as Boolean)
                    stop.start()
                    await { (field(owner, "stopping") as AtomicBoolean).get() }
                } finally { resume.countDown() }
                expect(peer, Type.SESSION_ACCEPT)
                expect(peer, Type.STOP)
                send(peer, Type.SESSION_END, JSONObject().put("reason", "Stopped"))
                stop.join(3_000)
                assertFalse(stop.isAlive)
                await { !server.busyForUpdate }
                assertTrue(failed.toString(), failed.isEmpty())
            }
        }
    }

    @Test(timeout = 15_000) fun listenerCloseCancelsSessionAcceptWaitingForWriterAdmission() {
        val queuedAtWriter = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val written = AtomicBoolean()
        ReceiverServer.forProtocolTests("Receiver", beforeSessionAcceptClaimForTests = {
            queuedAtWriter.countDown()
            check(resume.await(5, TimeUnit.SECONDS))

        }, v4ControlWriteForTests = { socket, message ->
            if (message.type == Type.SESSION_ACCEPT) written.set(true)
            WireV4.write(socket.outputStream, message)
        }).use { server ->
            server.start()
            control(server).use { peer ->
                sendNegotiation(peer, withAudio = true, audioLed = true)
                assertTrue(queuedAtWriter.await(3, TimeUnit.SECONDS))
                val failure = AtomicReference<Throwable?>()
                val closer = Thread { try { server.close() } catch (e: Throwable) { failure.set(e) } }.apply { start() }
                try { await { !(field(server, "running") as AtomicBoolean).get() } }
                finally { resume.countDown(); closer.join(7_000) }
                assertFalse(closer.isAlive)
                assertNull(failure.get())
                assertFalse(written.get())
            }
        }
    }

    @Test(timeout = 15_000) fun listenerCloseDoesNotWaitForSessionAcceptIoBeforePublishingShutdown() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", v4ControlWriteForTests = { socket, message ->
            if (message.type == Type.SESSION_ACCEPT) {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
            }
            WireV4.write(socket.outputStream, message)
        }).use { server ->
            server.start()
            control(server).use { peer ->
                sendNegotiation(peer, withAudio = true, audioLed = true)
                val failure = AtomicReference<Throwable?>()
                val closer = Thread { try { server.close() } catch (e: Throwable) { failure.set(e) } }
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS))
                    assertTrue(field(owner(server), "sessionAccepted") as Boolean)
                    closer.start()
                    await { !(field(server, "running") as AtomicBoolean).get() }
                } finally { resume.countDown(); closer.join(7_000) }
                assertFalse(closer.isAlive)
                assertNull(failure.get())
                assertFalse(server.busyForUpdate)
            }
        }
    }

    @Test(timeout = 10_000) fun controlWatchdogsFenceAdmissionBeforeStatusCallback() {
        for (write in listOf(false, true)) {
            val now = AtomicLong(100_000)
            val readNs = AtomicLong(1_000_000_000)
            val probe = AtomicReference<(() -> Long?)?>(null)
            val rejected = AtomicBoolean()
            val reported = CountDownLatch(1)
            val writeEntered = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val failureCode = AtomicReference<String>()
            val failed = CountDownLatch(1)
            ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = now::get, v4ControlTimeForTests = readNs::get,
                onFailure = { failureCode.set(it.code); failed.countDown() },
                v4ControlWriteForTests = { socket, message ->
                    if (write && message.type == Type.PONG) {
                        writeEntered.countDown()
                        check(releaseWrite.await(5, TimeUnit.SECONDS))
                    }
                    WireV4.write(socket.outputStream, message)
                },
                onStatus = { title, _ ->
                    if (title == if (write) "Connection stalled" else "Session timed out") {
                        rejected.set(probe.get()?.invoke() == null)
                        reported.countDown()
                    }
                }).use { server ->
                server.start()
                control(server).use { peer ->
                    negotiate(peer, withAudio = true, audioLed = true)
                    val owner = owner(server)
                    val presentation = checkNotNull((field(owner, "v4Lanes") as ReceiverV4Lanes).presentation)
                    val worker = Any()
                    presentation.install(1, worker)
                    val clock = VideoSchedulingClock(-1, 100_000_000, 0, 21)
                    val admit = {
                        presentation.admit(worker, 20, AudioLedPresentation.Mode.RECOVERY, true, false,
                            clock, { true }) { clock.readAtNs }
                    }
                    assertEquals(clock.readAtNs, admit())
                    probe.set(admit)
                    try {
                        if (write) {
                            send(peer, Type.PING, JSONObject().put("nonce", 42))
                            assertTrue(writeEntered.await(3, TimeUnit.SECONDS))
                            now.addAndGet(10_000)
                        } else readNs.addAndGet(10_000_000_000)
                        tick(owner)
                        assertTrue(reported.await(2, TimeUnit.SECONDS))
                        assertTrue(rejected.get())
                        assertTrue(failed.await(2, TimeUnit.SECONDS))
                        assertEquals("TIMEOUT", failureCode.get())
                    } finally { releaseWrite.countDown() }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun peerFatalFencesPresentationBeforeReportingFailure() {
        val probe = AtomicReference<(() -> Long?)?>(null)
        val rejected = AtomicBoolean()
        val reported = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", onFailure = {
            rejected.set(probe.get()?.invoke() == null)
            reported.countDown()
        }).use { server ->
            server.start()
            control(server).use { peer ->
                negotiate(peer, withAudio = true, audioLed = true)
                val presentation = checkNotNull((field(owner(server), "v4Lanes") as ReceiverV4Lanes).presentation)
                val worker = Any()
                presentation.install(1, worker)
                val clock = VideoSchedulingClock(-1, 100_000_000, 0, 21)
                val admit = {
                    presentation.admit(worker, 20, AudioLedPresentation.Mode.RECOVERY, true, false,
                        clock, { true }) { clock.readAtNs }
                }
                assertEquals(clock.readAtNs, admit())
                probe.set(admit)
                send(peer, Type.ERROR, JSONObject().put("code", "PROTOCOL").put("message", "test").put("fatal", true))
                assertTrue(reported.await(3, TimeUnit.SECONDS))
                assertTrue(rejected.get())
            }
        }
    }

    @Test(timeout = 10_000) fun localStopFencesPresentationBeforePublishingStopping() {
        val probe = AtomicReference<(() -> Unit)?>(null)
        val atFence = CountDownLatch(1)
        val stopThread = Thread.currentThread()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = {
            if (Thread.currentThread() === stopThread) probe.getAndSet(null)?.invoke()
            100_000L
        }).use { server ->
            server.start()
            control(server).use { peer ->
                negotiate(peer, withAudio = true, audioLed = true)
                val owner = owner(server)
                val presentation = checkNotNull((field(owner, "v4Lanes") as ReceiverV4Lanes).presentation)
                val worker = Any()
                presentation.install(1, worker)
                val clock = VideoSchedulingClock(-1, 100_000_000, 0, 21)
                fun admit() = presentation.admit(worker, 20, AudioLedPresentation.Mode.RECOVERY, true, false,
                    clock, { true }) { clock.readAtNs }
                assertEquals(clock.readAtNs, admit())
                probe.set {
                    assertFalse((field(owner, "stopping") as AtomicBoolean).get())
                    assertNull(admit())
                    atFence.countDown()
                }
                server.disconnect("test")
                assertEquals(0L, atFence.count)
                expect(peer, Type.STOP)
                send(peer, Type.SESSION_END, JSONObject().put("reason", "Stopped"))
                await { !server.busyForUpdate }
            }
        }
    }

    @Test(timeout = 15_000) fun stopHaltsHealthyOutputBeforeRecoveryRetirementAndRejectsLateReplacement() {
        for (duringCreation in listOf(false, true)) {
            val clock = AtomicLong(100_000)
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val paused = CountDownLatch(1)
            val leaseClosed = CountDownLatch(1)
            val firstVideoRetired = CountDownLatch(1)
            val active = AtomicBoolean()
            val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
            val events = ConcurrentLinkedQueue<String>()
            val statuses = ConcurrentLinkedQueue<String>()
            val players = ConcurrentLinkedQueue<VideoPlayer>()
            val output = Mockito.mock(AudioOutput::class.java)
            Mockito.`when`(output.timing()).thenReturn(
                AudioOutputTiming(48000, 6240, 0, 0, 0, 0, AudioClockSource.TIMESTAMP))
            Mockito.`when`(output.playbackActive).thenAnswer { active.get() }
            Mockito.doAnswer { active.set(true); null }.`when`(output).play()
            Mockito.doAnswer { active.set(false); paused.countDown(); null }.`when`(output).pause()
            val preparedPlayers = (1L..2L).associateWith { generation ->
                Mockito.mock(VideoPlayer::class.java).also { player ->
                    Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
                    if (!duringCreation && generation == 1L) Mockito.doAnswer {
                        entered.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        null
                    }.`when`(player).close()
                }
            }
            ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add,
                onDiscoveryDiagnostic = events::add,
                onStatus = { title, detail -> statuses.add("$title: ${detail.take(240)}") },
                acquireSession = { AutoCloseable { leaseClosed.countDown() } },
                v4RetiredForTests = { track, incarnation ->
                    if (track == 1 && incarnation == 1) firstVideoRetired.countDown()
                },
                videoFactory = { _, _, _, generation ->
                    if (duringCreation && generation == 2L) {
                        entered.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                    }
                    preparedPlayers.getValue(generation).also(players::add)
                },
                audioFactory = { format, clock, failed ->
                    testAudioPlayer(format, clock, failed, { output }, opusFactory = {
                        object : OpusPacketDecoder {
                            override fun decode(packet: ByteArray) = ShortArray(1920)
                            override fun close() {}
                        }
                    })
                }).use { server ->
                try {
                    server.start()
                    control(server).use { peer ->
                        MediaSockets.attach(server, negotiate(peer, withAudio = true)).use { media ->
                            val connection = owner(server)
                            await({ "Media owners did not commit both HELLO acknowledgements: $events" }) {
                                (0..1).all { field(mediaLane(connection, it), "phase") == "Media" }
                            }
                            clock.addAndGet(2000)
                            tick(connection)
                            fun videoConfig(generation: Long) = Message.json(Type.STREAM_CONFIG,
                                JSONObject().put("codec", "h265").put("width", 720).put("height", 1280)
                                    .put("csd", JSONArray().put("AAAAAQE=")), ID, 1, generation)
                            media.configure(videoConfig(1))
                            try {
                                assertEquals(1, expect(peer, Type.STREAM_READY).track)
                            } catch (error: Exception) {
                                throw AssertionError("duringCreation=$duringCreation events=$events statuses=$statuses", error)
                            }
                            val head = "OpusHead".toByteArray() +
                                byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
                            media.configure(Message.json(Type.STREAM_CONFIG,
                                JSONObject().put("codec", "opus").put("sampleRate", 48000).put("channels", 2)
                                    .put("csd", JSONArray().put(java.util.Base64.getEncoder().encodeToString(head)))
                                    .put("codecDelayNs", 6_500_000).put("seekPrerollNs", 80_000_000)
                                    .put("audioRecovery", AudioRecoveryCommit.MODE), ID, 2, 1))
                            val audioReady = expect(peer, Type.STREAM_READY)
                            assertEquals(2, audioReady.track)
                            AudioRecoveryCommit.requireReady(audioReady.json())
                            output.play()
                            media.configure(videoConfig(2)) {
                                if (duringCreation) assertTrue(firstVideoRetired.await(2, TimeUnit.SECONDS))
                            }
                            assertTrue(entered.await(2, TimeUnit.SECONDS))
                            assertTrue(active.get())
                            val stopping = java.util.concurrent.CompletableFuture.runAsync { server.disconnect("user") }
                            try {
                                expect(peer, Type.STOP)
                            } catch (error: Exception) {
                                val stopThreads = Thread.getAllStackTraces().filterValues { trace ->
                                    trace.any { it.methodName in setOf("requestStop", "stopPlaybackAndRecovery") }
                                }.map { (thread, trace) -> "${thread.name}: ${trace.take(12).joinToString(" <- ")}" }
                                throw AssertionError("duringCreation=$duringCreation stopDone=${stopping.isDone} " +
                                    "failures=$failures stopThreads=$stopThreads", error)
                            }
                            assertTrue("Healthy output must halt before waiting for recovery retirement",
                                paused.await(1, TimeUnit.SECONDS))
                            assertFalse(active.get())
                            assertEquals("Pending native recovery must retain session ownership", 1L, leaseClosed.count)
                            resume.countDown()
                            stopping.get(3, TimeUnit.SECONDS)
                            send(peer, Type.SESSION_END, JSONObject().put("reason", "user"))
                            assertEquals(-1, peer.inputStream.read())
                            await { !server.busyForUpdate }
                            assertTrue(leaseClosed.await(2, TimeUnit.SECONDS))
                            assertEquals(if (duringCreation) 2 else 1, players.size)
                            for (player in players) Mockito.verify(player).close()
                            assertTrue(failures.toString(), failures.isEmpty())
                        }
                    }
                } finally { resume.countDown() }
            }
        }
    }

    @Test(timeout = 10_000) fun crossedStopWaitsForSerializedStopWriteInsteadOfAbortingStartedControl() {
        val clock = AtomicLong(100_000)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add,
            v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.PONG) {
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
                Wire.write(socket.outputStream, message)
            }).use { server ->
            try {
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use {
                        val owner = owner(server)
                        send(peer, Type.PING, JSONObject().put("nonce", 19))
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        server.disconnect("user")
                        send(peer, Type.STOP, JSONObject().put("reason", "crossed user Stop"))
                        clock.addAndGet(3000)
                        tick(owner)
                        assertNull(field(owner, "stopWrittenAt"))
                        assertTrue(server.busyForUpdate)
                        assertTrue(failures.toString(), failures.isEmpty())
                        resume.countDown()
                        assertEquals(Type.PONG, Wire.read(peer.inputStream).type)
                        assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                        assertEquals(-1, peer.inputStream.read())
                        await { !server.busyForUpdate }
                        assertTrue(failures.toString(), failures.isEmpty())
                    }
                }
            } finally { resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun peerStopRacingLocalStopArbitratesBeforeClosingMediaOrChoosingTerminal() {
        val clock = AtomicLong(100_000)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add,
            v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.PONG) {
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
                Wire.write(socket.outputStream, message)
            }).use { server ->
            try {
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use {
                        val owner = owner(server)
                        send(peer, Type.PING, JSONObject().put("nonce", 23))
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        synchronized(checkNotNull(field(owner, "playbackLock"))) {
                            send(peer, Type.STOP, JSONObject().put("reason", "racing sender Stop"))
                            await {
                                Thread.getAllStackTraces().any { (thread, trace) ->
                                    thread.state == Thread.State.BLOCKED &&
                                        trace.any { it.methodName == "receiveStop" }
                                }
                            }
                            server.disconnect("racing receiver Stop")
                        }
                        clock.addAndGet(3000)
                        tick(owner)
                        assertTrue("Queued control terminal must retain session ownership", server.busyForUpdate)
                        assertTrue(failures.toString(), failures.isEmpty())
                        resume.countDown()
                        assertEquals(Type.PONG, Wire.read(peer.inputStream).type)
                        assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                        assertEquals(-1, peer.inputStream.read())
                        await { !server.busyForUpdate }
                        assertTrue(failures.toString(), failures.isEmpty())
                    }
                }
            } finally { resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun controlEofOrFatalPeerErrorDuringStopCannotBecomeCleanRetirement() {
        for (peerError in listOf(false, true)) {
            val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
            ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add).use { server ->
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use {
                        server.disconnect("user")
                        assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                        if (peerError) send(peer, Type.ERROR, JSONObject().put("code", "TIMEOUT")
                            .put("message", "Started sender write timed out").put("fatal", true))
                        else peer.shutdownOutput()
                        await { !server.busyForUpdate }
                        assertEquals(if (peerError) "TIMEOUT" else "PROTOCOL", failures.single().code)
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun listenerShutdownDoesNotMisclassifyItsOwnClosedStopWriterAsPeerFailure() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val target = AtomicReference<Socket>()
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add,
            v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.STOP) {
                    target.set(socket)
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                    throw IOException("local shutdown closed writer")
                }
                Wire.write(socket.outputStream, message)
            }).use { server ->
            try {
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use {
                        server.disconnect("user")
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        val shutdown = java.util.concurrent.CompletableFuture.runAsync { server.close() }
                        await { target.get().isClosed }
                        resume.countDown()
                        shutdown.get(3, TimeUnit.SECONDS)
                        assertTrue(failures.toString(), failures.isEmpty())
                    }
                }
            } finally { resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun startedControlFrameStillHasTenSecondDeadlineInsideAckWindow() {
        val clock = AtomicLong(100_000)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add).use { server ->
            server.start()
            control(server).use { peer ->
                MediaSockets.attach(server, negotiate(peer)).use {
                    val owner = owner(server)
                    server.disconnect("user")
                    assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                    peer.outputStream.write(0x53)
                    await { field(owner, "readStartedAt") != null }
                    clock.addAndGet(9_999)
                    tick(owner)
                    assertTrue(failures.toString(), failures.isEmpty())
                    clock.incrementAndGet()
                    tick(owner)
                    await { !server.busyForUpdate }
                    assertEquals("TIMEOUT", failures.single().code)
                }
            }
        }
    }

    @Test(timeout = 10_000) fun ackWindowStartsAtSuccessfulStopWriteNotEnqueueOrEarlierControlWrite() {
        val clock = AtomicLong(100_000)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add,
            v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.PONG) {
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                }
                Wire.write(socket.outputStream, message)
            }).use { server ->
            try {
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use {
                        val owner = owner(server)
                        send(peer, Type.PING, JSONObject().put("nonce", 7))
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        server.disconnect("user")
                        clock.addAndGet(3_000)
                        tick(owner)
                        assertNull(field(owner, "stopWrittenAt"))
                        assertTrue(server.busyForUpdate)
                        assertTrue(failures.toString(), failures.isEmpty())
                        resume.countDown()
                        assertEquals(Type.PONG, Wire.read(peer.inputStream).type)
                        assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                        await { field(owner, "stopWrittenAt") != null }
                        assertEquals(clock.get(), field(owner, "stopWrittenAt"))
                        clock.addAndGet(21_999)
                        tick(owner)
                        assertTrue("22 seconds starts after STOP, not the previous PONG or enqueue", server.busyForUpdate)
                        assertTrue(failures.toString(), failures.isEmpty())
                        send(peer, Type.SESSION_END, JSONObject().put("reason", "user"))
                        await { !server.busyForUpdate }
                        clock.incrementAndGet()
                        tick(owner)
                        assertTrue(failures.toString(), failures.isEmpty())
                    }
                }
            } finally { resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun completeStartedFrameAndLateRecoveryAreDiscardedWithoutAdmissionOrRevival() {
        val clock = AtomicLong(100_000)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        val creations = AtomicLong()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add,
            videoFactory = { _, _, _, _ -> creations.incrementAndGet(); error("Stop must not create a decoder") }).use { server ->
            server.start()
            control(server).use { peer ->
                val accepted = negotiate(peer)
                MediaSockets.attach(server, accepted).use { media ->
                    val owner = owner(server)
                    val lane = mediaLane(owner, 0)
                    val bytes = frameBytes()
                    media.video.outputStream.write(bytes, 0, 12)
                    await { field(lane, "readStartedAt") != null }
                    server.disconnect("user")
                    assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                    control(server).use { replacement ->
                        Wire.write(replacement.outputStream, Message.json(Type.HELLO,
                            JSONObject().put("role", "media").put("channel", "video")
                                .put("token", accepted.json().getString("mediaToken"))
                                .put("incarnation", 2), ID))
                        assertEquals(Type.ERROR, Wire.read(replacement.inputStream).type)
                    }
                    clock.addAndGet(2_500)
                    tick(owner); tick(lane)
                    assertTrue(failures.toString(), failures.isEmpty())
                    media.video.outputStream.write(bytes, 12, bytes.size - 12)
                    await { field(lane, "readStartedAt") == null }
                    clock.incrementAndGet()
                    Wire.write(media.video.outputStream, Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "h264").put("recoveryPtsUs", 0).put("incarnation", 1), ID, 1, 2))
                    await({
                        "lastRead=${field(lane, "lastRead")} clock=${clock.get()} " +
                            "started=${field(lane, "readStartedAt")} lanePhase=${field(lane, "phase")} " +
                            "ownerStopping=${field(owner, "stopping")} ownerError=${field(owner, "terminalError")} " +
                            "failures=$failures"
                    }) { field(lane, "lastRead") == clock.get() && field(lane, "readStartedAt") == null }
                    clock.incrementAndGet()
                    Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, ID, 1, 2, 1,
                        payload = byteArrayOf(1)))
                    await { field(lane, "lastRead") == clock.get() && field(lane, "readStartedAt") == null }
                    assertEquals(0L, creations.get())
                    assertNull(field(owner, "video"))
                    assertFalse(field(owner, "tracksReady") as Boolean)
                    clock.addAndGet(10_001)
                    tick(owner)
                    assertTrue("Control idle wait must not retain its old 10-second Stop cutoff", server.busyForUpdate)
                    send(peer, Type.SESSION_END, JSONObject().put("reason", "drained"))
                    await { !server.busyForUpdate }
                    assertTrue(failures.toString(), failures.isEmpty())
                }
            }
        }
    }

    @Test(timeout = 10_000) fun startedMediaFrameRetainsOriginalAbsoluteTenSecondDeadlineDuringStop() {
        val clock = AtomicLong(100_000)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add).use { server ->
            server.start()
            control(server).use { peer ->
                MediaSockets.attach(server, negotiate(peer)).use { media ->
                    val owner = owner(server)
                    val lane = mediaLane(owner, 0)
                    media.video.outputStream.write(frameBytes(), 0, 12)
                    await { field(lane, "readStartedAt") != null }
                    clock.addAndGet(3_000)
                    server.disconnect("user")
                    assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                    clock.addAndGet(6_999)
                    tick(lane)
                    assertTrue(failures.toString(), failures.isEmpty())
                    clock.incrementAndGet()
                    tick(lane)
                    await { !server.busyForUpdate }
                    assertEquals("TIMEOUT", failures.single().code)
                }
            }
        }
    }

    @Test(timeout = 10_000) fun truncatedStartedMediaFrameIsFatalDuringStopButIdleMediaEofIsClean() {
        for (partial in listOf(false, true)) {
            val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
            ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add).use { server ->
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use { media ->
                        val owner = owner(server)
                        val lane = mediaLane(owner, 0)
                        if (partial) {
                            media.video.outputStream.write(frameBytes(), 0, 12)
                            await { field(lane, "readStartedAt") != null }
                        }
                        server.disconnect("user")
                        assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                        media.video.shutdownOutput()
                        if (!partial) send(peer, Type.SESSION_END, JSONObject().put("reason", "drained"))
                        await { !server.busyForUpdate }
                        if (partial) assertEquals("PROTOCOL", failures.single().code)
                        else assertTrue(failures.toString(), failures.isEmpty())
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun blockedStopWriteKeepsTenSecondWriteDeadlineAndDoesNotStartAckTimer() {
        val clock = AtomicLong(100_000)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add,
            v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.STOP) {
                    entered.countDown()
                    check(resume.await(5, TimeUnit.SECONDS))
                    throw IOException("failed started STOP")
                }
                Wire.write(socket.outputStream, message)
            }).use { server ->
            try {
                server.start()
                control(server).use { peer ->
                    MediaSockets.attach(server, negotiate(peer)).use {
                        val owner = owner(server)
                        server.disconnect("user")
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        clock.addAndGet(2_001)
                        tick(owner)
                        assertNull(field(owner, "stopWrittenAt"))
                        assertTrue(failures.toString(), failures.isEmpty())
                        clock.addAndGet(7_999)
                        tick(owner)
                        assertEquals("TIMEOUT", failures.single().code)
                        resume.countDown()
                        await { !server.busyForUpdate }
                        assertNull(field(owner, "stopWrittenAt"))
                    }
                }
            } finally { resume.countDown() }
        }
    }

    @Test(timeout = 10_000) fun failedStopWriteIsFatalAndNeverPublishesSuccessfulWriteFence() {
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", onFailure = failures::add,
            v4ControlWriteForTests = { socket, message ->
                if (message.type == Type.STOP) throw IOException("broken pipe")
                Wire.write(socket.outputStream, message)
            }).use { server ->
            server.start()
            control(server).use { peer ->
                MediaSockets.attach(server, negotiate(peer)).use {
                    val owner = owner(server)
                    server.disconnect("user")
                    await { !server.busyForUpdate }
                    assertNull(field(owner, "stopWrittenAt"))
                    assertEquals("PROTOCOL", failures.single().code)
                }
            }
        }
    }

    @Test(timeout = 10_000) fun missingAckFailsAtExactlyTwentyTwoSecondsWithoutLegacyTimeoutFallback() {
        val clock = AtomicLong(100_000)
        val failures = ConcurrentLinkedQueue<FailureDiagnostic>()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = clock::get, onFailure = failures::add).use { server ->
            server.start()
            control(server).use { peer ->
                MediaSockets.attach(server, negotiate(peer)).use {
                    val owner = owner(server)
                    server.disconnect("user")
                    assertEquals(Type.STOP, Wire.read(peer.inputStream).type)
                    await { field(owner, "stopWrittenAt") != null }
                    val deadline = 22_000L
                    clock.addAndGet(deadline - 1)
                    tick(owner)
                    peer.soTimeout = 100
                    assertThrows(SocketTimeoutException::class.java) { peer.inputStream.read() }
                    clock.incrementAndGet()
                    tick(owner)
                    await { !server.busyForUpdate }
                    assertEquals("TIMEOUT", failures.single().code)
                }
            }
        }
    }

    private fun control(server: ReceiverServer) = Socket("127.0.0.1", server.listeningPort).apply { soTimeout = 3000 }
    private fun negotiate(peer: Socket, withAudio: Boolean = false, audioLed: Boolean = false): Message {
        sendNegotiation(peer, withAudio, audioLed)
        return Wire.read(peer.inputStream).also { assertEquals(Type.SESSION_ACCEPT, it.type) }
    }

    private fun sendNegotiation(peer: Socket, withAudio: Boolean, audioLed: Boolean) {
        val hello = V4Fixtures.hello("sender", "Fixture")
        if (audioLed) VideoClockProtocol.offerAudioLed(hello)
        Wire.write(peer.outputStream, Message.json(Type.HELLO, hello))
        assertEquals(Type.HELLO, Wire.read(peer.inputStream).type)
        val settings = dev.screencopy.sender.Settings().apply {
            audio = withAudio
            if (withAudio) { videoCodec = "h265"; audioCodec = if (audioLed) "raw" else "opus" }
        }
        val request = settings.request()
        ReceiverOptionProtocol.apply(request, ReceiverOptions(
            videoQueueLimitMs = settings.videoQueueLimitMs,
            audioQueueLimitMs = settings.audioQueueLimitMs.takeIf { withAudio }),
            videoEnabled = true, audioEnabled = withAudio)
        if (withAudio) VideoClockProtocol.apply(request, true, true, true, audioLed = audioLed)
        send(peer, Type.SESSION_REQUEST, request)
    }

    private fun send(peer: Socket, type: Type, json: JSONObject) = Wire.write(peer.outputStream, Message.json(type, json, ID))
    private fun expect(peer: Socket, type: Type): Message {
        val message = V4Fixtures.readControl(peer)
        assertEquals(ID, message.session)
        assertEquals(type, message.type)
        return message
    }

    private fun frameBytes() = ByteArrayOutputStream().apply {
        Wire.write(this, Message(Type.VIDEO_FRAME, ID, 1, 1, 0, payload = ByteArray(1024)))
    }.toByteArray()
    private fun owner(server: ReceiverServer): Any =
        (ReceiverServer::class.java.getDeclaredField("active").apply { isAccessible = true }.get(server) as AtomicReference<*>).get()!!
    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
    private fun mediaLane(owner: Any, index: Int): Any = (field(owner, "mediaChannels") as Array<*>)[index]!!
    private fun tick(target: Any) { target.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(target) }
    private fun await(description: () -> String = { "Condition did not become true" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(description(), condition())
    }
    companion object {
        private const val ID = 81L

        @BeforeClass @JvmStatic fun prepareNativeFixtureTypes() {
            // Bytecode instrumentation is setup, not part of the timed native/wire scenario.
            Mockito.mock(AudioOutput::class.java)
            Mockito.mock(VideoPlayer::class.java)
        }
    }
}
