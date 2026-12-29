package org.screencopy.receiver.net

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import org.mockito.Mockito
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.PlaybackClock
import org.screencopy.receiver.media.QueueLimit
import org.screencopy.receiver.media.QueuePressure
import org.screencopy.receiver.media.AudioOutput
import org.screencopy.receiver.media.AudioIsolationOutputFence
import org.screencopy.receiver.media.AudioOutputTiming
import org.screencopy.receiver.media.AudioClockSource
import org.screencopy.receiver.media.IdentityPcmResampler
import org.screencopy.receiver.media.testAudioPlayer
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.TrackWorker
import org.screencopy.receiver.protocol.*
import org.screencopy.receiver.ui.ReceiverScreenEvent
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import dev.redrain.cast.diagnostics.DiagnosticKind
import dev.redrain.cast.diagnostics.DiagnosticPoint
import dev.redrain.cast.diagnostics.DiagnosticStage
import dev.redrain.cast.diagnostics.IncidentEvidence
import dev.redrain.cast.diagnostics.ReceiverTelemetrySession
import dev.redrain.cast.diagnostics.TelemetryRegistry
import dev.redrain.cast.diagnostics.CausalEvidence
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import dev.redrain.cast.diagnostics.TelemetryHistory
import dev.redrain.cast.diagnostics.TelemetryReport

class ThreeSocketReceiverTest {
    private val ownedDiagnosticSessions = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    @get:Rule
    val nativeAttemptIsolation = TestRule { test, _ ->
        object : Statement() {
            override fun evaluate() {
                try {
                    withIsolatedNativeAttempts { test.evaluate() }
                } finally {
                    if (nativeAttemptSlots().all { it.get()?.settled() != false }) {
                        val recorder = dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder
                        val before = recorder.status()
                        val target = before.optJSONObject("target")
                        val targetSession = target?.optString("session")?.toLongOrNull()
                        assertFalse("Test returned with an active diagnostic owner",
                            before.getString("state") == "collecting" &&
                                target?.optString("role") == "receiver" &&
                                targetSession != null && targetSession in ownedDiagnosticSessions)
                        fun registrations(status: JSONObject): Set<Pair<String, Long>> {
                            val entries = status.getJSONArray("sessions")
                            return (0 until entries.length()).map {
                                val entry = entries.getJSONObject(it)
                                entry.getString("role") to entry.getString("session").toLong()
                            }.toSet()
                        }
                        val unrelated = registrations(before).filterNot {
                            it.first == "receiver" && it.second in ownedDiagnosticSessions
                        }.toSet()
                        ownedDiagnosticSessions.forEach {
                            recorder.sessionEnded("receiver", it)
                        }
                        assertTrue("Diagnostic cleanup removed an unrelated registration",
                            registrations(recorder.status()).containsAll(unrelated))
                    }
                }
            }
        }
    }

    @Test(timeout = 40000) fun audioPredecodeCutsUseRealIngressAndRecoverWithoutBlockingVideo() {
        for (cut in listOf("RECEIVE_DROP", "QUEUE_DROP")) {
            val initialAudio = CountDownLatch(1)
            val restoredAudio = CountDownLatch(1)
            val active = CountDownLatch(1)
            val retired = CountDownLatch(1)
            val cutPacket = CountDownLatch(1)
            val videoContinued = CountDownLatch(1)
            val videoInputs = AtomicInteger()
            val audioPackets = AtomicInteger()
            val audioInstances = AtomicInteger()
            val outputFences = AtomicInteger()
            val audioOwner = AtomicReference<AudioPlayer>()
            ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
                videoFactory = { format, clock, failed, generation ->
                    val delegate = RenderingDecoder(AtomicInteger())
                    val decoder = object : VideoDecoder by delegate {
                        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
                            delegate.queueInput(index, size, ptsUs, keyFrame)
                            if (videoInputs.incrementAndGet() == 2) videoContinued.countDown()
                        }
                    }
                    VideoPlayer(format, clock, failed, decoder, generation)
                }, audioFactory = { format, clock, failed ->
                    val instance = audioInstances.incrementAndGet()
                    val frames = AtomicLong()
                    val output = object : AudioOutput, AudioIsolationOutputFence {
                        @Volatile var playing = false
                        override val underrunCount = 0
                        override val playbackActive: Boolean get() = playing
                        override fun play() { playing = true }
                        override fun pause() { playing = false }
                        override fun fenceForIsolation() {
                            pause()
                            outputFences.incrementAndGet()
                        }
                        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
                            frames.addAndGet(count / 2L)
                            if ((offset until offset + count).any { samples[it] != 0.toShort() }) {
                                if (instance == 1) initialAudio.countDown() else restoredAudio.countDown()
                            }
                            return count
                        }
                        override fun timing(): AudioOutputTiming {
                            val n = frames.get()
                            return AudioOutputTiming(48000, 5760, n, n, n, 0, AudioClockSource.TIMESTAMP,
                                qualifiedTimestampFrames = n, timestampAtNs = System.nanoTime())
                        }
                        override fun setSpeed(speed: Float) {}
                        override fun close() { if (instance == 1) retired.countDown() }
                    }
                    testAudioPlayer(format, clock, failed, { output }).also { player ->
                        if (instance == 1) player.onIsolationAppliedForTests = { active.countDown() }
                        audioOwner.set(player)
                    }
                }, afterMediaAdmission = { track ->
                    if (track == 2 && audioPackets.incrementAndGet() == 2) cutPacket.countDown()
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 946, recovery = true, telemetry = true,
                        audio = true, videoClock = true, liveDiagnostics = true)).use { media ->
                        fun mode(sequence: Long, requested: String): JSONObject {
                            val id = "a${sequence}_${requested}"
                            send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                                .put("message", "metadata").put("run", "1".repeat(32)).put("requestId", id)
                                .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0)
                                .put("setMode", JSONObject().put("session", "946").put("sequence", sequence.toString())
                                    .put("track", 2).put("cut", requested)), 946)
                            repeat(30) {
                                val message = readTrackControl(owner)
                                if (message.type == Type.STATUS && message.json().optString("requestId") == id)
                                    return message.json().getJSONObject("result")
                            }
                            throw AssertionError("Missing audio mode response")
                        }
                        fun frame(pts: Long, key: Boolean) = Wire.write(media.video.outputStream,
                            Message(Type.VIDEO_FRAME, session = 946, track = 1, generation = 1,
                                ptsUs = pts, flags = if (key) 1 else 0,
                                payload = byteArrayOf(0, 0, 0, 1, (if (key) 0x65 else 0x41).toByte())))
                        fun packet(generation: Long, pts: Long) = Wire.write(media.audio.outputStream,
                            Message(Type.AUDIO_PACKET, session = 946, track = 2, generation = generation,
                                ptsUs = pts, payload = ByteArray(3840).apply { this[0] = 1 }))
                        val config = Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "raw")
                            .put("sampleRate", 48000).put("channels", 2).put("sampleFormat", "s16le")
                            .put("csd", JSONArray()), 946, 2, 1)
                        configure(media.video, 946)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        media.write(config)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        frame(1_000_000, true)
                        packet(1, 1_000_000)
                        assertTrue(initialAudio.await(3, TimeUnit.SECONDS))
                        val initialConnection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        val written = initialConnection.javaClass.getDeclaredField("v4AudioProof")
                            .apply { isAccessible = true }.get(initialConnection) as AtomicReference<*>
                        await { written.get() != null }
                        val activation = mode(1, cut)
                        assertEquals(activation.toString(), "accepted", activation.getString("status"))
                        assertTrue(active.await(3, TimeUnit.SECONDS))
                        assertEquals(1, outputFences.get())
                        assertEquals(cut, mode(1, cut).getString("effectiveMode"))
                        val oldPlayer = audioOwner.get()
                        packet(1, 1_020_000)
                        frame(1_033_333, false)
                        assertTrue(cutPacket.await(3, TimeUnit.SECONDS))
                        assertTrue(videoContinued.await(3, TimeUnit.SECONDS))
                        val ingress = checkNotNull(checkNotNull(oldPlayer.isolationIngress).snapshot())
                        assertEquals(1L, ingress.units)
                        assertEquals(3840L, ingress.bytes)
                        assertEquals(if (cut == "QUEUE_DROP") 1L else 0L, ingress.admitted)
                        assertEquals(if (cut == "RECEIVE_DROP") 1L else 0L, ingress.disposed)
                        assertTrue(mode(2, "NORMAL").getBoolean("pending"))
                        assertTrue(retired.await(3, TimeUnit.SECONDS))
                        var recovery = false
                        repeat(30) {
                            if (!recovery) {
                                val message = readTrackControl(owner)
                                recovery = message.type == Type.STATUS &&
                                    message.json().optString("state") == "stream-recovery-request" &&
                                    message.json().optInt("track") == 2
                            }
                        }
                        assertTrue(recovery)
                        media.write(config.copy(generation = 2,
                            payload = config.json().put("recoveryPtsUs", "1100000").toString().toByteArray()))
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        packet(2, 1_100_000)
                        assertTrue(restoredAudio.await(3, TimeUnit.SECONDS))
                        var completed = false
                        repeat(30) {
                            if (!completed) {
                                val message = readTrackControl(owner)
                                completed = message.type == Type.STATUS &&
                                    message.json().optString("state") == StreamRecoveryProtocol.COMPLETE &&
                                    message.json().optInt("track") == 2
                            }
                        }
                        assertTrue(completed)
                        val connection = checkNotNull((ReceiverServer::class.java.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        val controller = checkNotNull((connection.javaClass.getDeclaredField("audioIsolation")
                            .apply { isAccessible = true }.get(connection) as AtomicReference<*>).get())
                            as ReceiverAudioIsolation
                        val timer = ReceiverAudioIsolation::class.java.getDeclaredField("timer")
                            .apply { isAccessible = true }.get(controller) as java.util.concurrent.ScheduledThreadPoolExecutor
                        val normal = timer.schedule(java.util.concurrent.Callable { controller.status() },
                            100, TimeUnit.MILLISECONDS).get(3, TimeUnit.SECONDS)
                        assertEquals("NORMAL", normal.getString("effectiveMode"))
                        assertTrue(normal.getBoolean("normalRecoveryConfirmed"))
                        send(owner, Type.STOP, JSONObject().put("reason", "done"), 946)
                        var ended = false
                        repeat(30) { if (!ended) ended = readTrackControl(owner).type == Type.SESSION_END }
                        assertTrue(ended)
                    }
                }
            }
        }
    }

    @Test(timeout = 10_000) fun offerCrossingReceiveActivationCannotCertifyPureCoverage() {
        val player = mockVideoPlayer()
        val real = VideoPlayer(
            org.screencopy.receiver.media.VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, object : VideoDecoder by IdleDecoder() {
                override fun dequeueInput() = 0
                override fun input(index: Int): ByteBuffer = ByteBuffer.allocate(1024)
            }, generation = 1)
        val controller = ReceiverVideoIsolation(943, { true }, { real }, { it === real })
        val published = AtomicReference<org.screencopy.receiver.media.VideoIsolationIngress?>()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val admitted = CountDownLatch(1)
        Mockito.`when`(player.generation).thenReturn(1L)
        Mockito.doAnswer { published.get() }.`when`(player).isolationIngress
        Mockito.doAnswer {
            entered.countDown()
            check(resume.await(3, TimeUnit.SECONDS))
            null
        }.`when`(player).tryOffer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver", videoFactory = { _, _, _, _ -> player },
                afterMediaAdmission = { if (it == 1) admitted.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 943, recovery = true)).use { media ->
                        configure(media.video, 943)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        val connection = checkNotNull((ReceiverServer::class.java.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        @Suppress("UNCHECKED_CAST")
                        val slot = connection.javaClass.getDeclaredField("videoIsolation").apply { isAccessible = true }
                            .get(connection) as AtomicReference<ReceiverVideoIsolation?>
                        slot.set(controller)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 943,
                            track = 1, generation = 1, ptsUs = 101, flags = 1,
                            payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        assertTrue(entered.await(3, TimeUnit.SECONDS))
                        val step = VideoPlayer::class.java.getDeclaredMethod("step").apply { isAccessible = true }
                        real.offer(AccessUnit(100, byteArrayOf(1), true))
                        step.invoke(real)
                        controller.setMode(JSONObject().put("session", "943").put("sequence", "1")
                            .put("track", 1).put("cut", "RECEIVE_DROP"))
                        step.invoke(real)
                        val ingress = checkNotNull(real.isolationIngress)
                        ingress.validated(AccessUnit(101, byteArrayOf(1), true))
                        ingress.completed(admission = null, intentional = true)
                        assertEquals("video_validated_receive", controller.status().getString("coverage"))
                        published.set(ingress)
                        resume.countDown()
                        assertTrue(admitted.await(3, TimeUnit.SECONDS))
                        assertEquals("unknown", controller.status().getString("coverage"))
                        assertTrue(controller.status().getBoolean("receiveTransitionOverlap"))
                        send(owner, Type.STOP, JSONObject().put("reason", "done"), 943)
                        assertEquals(Type.SESSION_END, readTrackControl(owner).type)
                    }
                }
            }
        } finally {
            resume.countDown()
            real.close()
        }
    }

    @Test(timeout = 10_000) fun publishedReceiveIngressBeforeModeMarksFallbackAdmissionAsOverlap() {
        val player = mockVideoPlayer()
        val ingress = org.screencopy.receiver.media.VideoIsolationIngress(1,
            VideoPlayer.IsolationMode.RECEIVE_DROP,
            org.screencopy.receiver.media.VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            true, 100)
        val modePublished = AtomicBoolean()
        val admitted = CountDownLatch(1)
        val calls = AtomicInteger()
        val queueOwner = VideoPlayer(
            org.screencopy.receiver.media.VideoFormat("video/avc", 640, 360, listOf(byteArrayOf(1)), 30),
            PlaybackClock(), { _, _ -> }, IdleDecoder())
        Mockito.`when`(player.generation).thenReturn(1L)
        Mockito.doAnswer {
            calls.incrementAndGet()
            modePublished.get()
        }.`when`(player).receiveIsolationCurrent(ingress)
        Mockito.doAnswer { invocation ->
            val pressure = queueOwner.tryOffer(invocation.getArgument<AccessUnit>(0),
                invocation.getArgument<Long>(1))
            modePublished.set(true)
            pressure
        }.`when`(player).tryOffer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver", videoFactory = { _, _, _, _ -> player },
                afterMediaAdmission = { if (it == 1) admitted.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 942, recovery = true)).use { media ->
                        configure(media.video, 942)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        // Pause publication logically between ingress and mode, without timing a worker.
                        Mockito.`when`(player.isolationIngress).thenReturn(ingress)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 942,
                            track = 1, generation = 1, ptsUs = 101, flags = 1,
                            payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        assertTrue(admitted.await(3, TimeUnit.SECONDS))
                        assertEquals(1, calls.get())
                        assertTrue(modePublished.get())
                        val snapshot = checkNotNull(ingress.snapshot())
                        assertTrue(snapshot.transitionOverlap)
                        assertEquals(1, snapshot.admitted)
                        assertEquals(0, snapshot.disposed)
                        send(owner, Type.STOP, JSONObject().put("reason", "done"), 942)
                        assertEquals(Type.SESSION_END, readTrackControl(owner).type)
                    }
                }
            }
        } finally { queueOwner.close() }
    }

    @Test(timeout = 20_000) fun admittedPredecodeCutsCannotReviveTimedOutRestorationWithFreshKey() {
        for (cut in listOf("RECEIVE_DROP", "QUEUE_DROP")) {
            val player = AtomicReference<VideoPlayer>()
            val activated = CountDownLatch(1)
            val initialRendered = CountDownLatch(1)
            val restoredRendered = CountDownLatch(1)
            val cutReceived = CountDownLatch(1)
            val nativeInputs = AtomicInteger()
            val retiredOn = AtomicReference<String>()
            val received = AtomicInteger()
            ReceiverServer.forProtocolTests("Receiver", videoFactory = { format, clock, failed, generation ->
                val delegate = RenderingDecoder(AtomicInteger())
                val decoder = object : VideoDecoder by delegate {
                    override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
                        nativeInputs.incrementAndGet()
                        delegate.queueInput(index, size, ptsUs, keyFrame)
                    }
                    override fun releaseOutput(index: Int, renderAtNs: Long?) {
                        delegate.releaseOutput(index, renderAtNs)
                        if (renderAtNs != null) {
                            if (generation == 1L) initialRendered.countDown() else restoredRendered.countDown()
                        }
                    }
                    override fun close() {
                        if (generation == 1L) retiredOn.set(Thread.currentThread().name)
                    }
                }
                VideoPlayer(format, clock, failed, decoder, generation).also {
                    player.set(it)
                    it.onPlaybackStep = { if (it.predecodeIsolation()) activated.countDown() }
                }
            }, afterMediaAdmission = { track ->
                if (track == 1 && received.incrementAndGet() == 2) cutReceived.countDown()
            }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 941, recovery = true, telemetry = true,
                        liveDiagnostics = true)).use { media ->
                        fun mode(sequence: Long, mode: String): JSONObject {
                            val id = "mode${sequence}_${mode}"
                            send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                                .put("message", "metadata").put("run", "1".repeat(32)).put("requestId", id)
                                .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0)
                                .put("setMode", JSONObject().put("session", "941").put("sequence", sequence.toString())
                                    .put("track", 1).put("cut", mode)), 941)
                            repeat(30) {
                                val message = readTrackControl(owner)
                                if (message.type == Type.STATUS && message.json().optString("requestId") == id)
                                    return message.json().getJSONObject("result")
                            }
                            throw AssertionError("Missing mode response")
                        }
                        fun frame(generation: Long, pts: Long, key: Boolean) =
                            Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 941,
                                track = 1, generation = generation, ptsUs = pts, flags = if (key) 1 else 0,
                                payload = byteArrayOf(0, 0, 0, 1, (if (key) 0x65 else 0x41).toByte())))
                        configure(media.video, 941)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        frame(1, 1_000_000, true)
                        assertTrue(initialRendered.await(3, TimeUnit.SECONDS))
                        videoProof(owner, 1)
                        assertEquals("accepted", mode(1, cut).getString("status"))
                        assertTrue(activated.await(3, TimeUnit.SECONDS))
                        assertEquals(cut, mode(1, cut).getString("effectiveMode"))
                        frame(1, 1_033_333, false)
                        assertTrue(cutReceived.await(3, TimeUnit.SECONDS))
                        val cutIngress = checkNotNull(checkNotNull(player.get()).isolationIngress)
                        val ingress = checkNotNull(cutIngress.snapshot())
                        assertEquals(1, ingress.units)
                        assertEquals(5, ingress.bytes)
                        assertEquals(if (cut == "QUEUE_DROP") 1L else 0L, ingress.admitted)
                        assertEquals(if (cut == "RECEIVE_DROP") 1L else 0L, ingress.disposed)
                        assertEquals(1, nativeInputs.get())
                        assertTrue(mode(2, "NORMAL").getBoolean("pending"))
                        var requestedRecovery = false
                        repeat(30) {
                            if (!requestedRecovery) {
                                val message = readTrackControl(owner)
                                requestedRecovery = message.type == Type.STATUS &&
                                    message.json().optString("state") == "stream-recovery-request"
                            }
                        }
                        assertTrue(requestedRecovery)
                        assertEquals("ScreenCopy-video", retiredOn.get())
                        assertTrue(mode(2, "NORMAL").getBoolean("pending"))
                        val connection = checkNotNull((ReceiverServer::class.java.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        val controller = checkNotNull((connection.javaClass.getDeclaredField("videoIsolation")
                            .apply { isAccessible = true }.get(connection) as AtomicReference<*>).get())
                            as ReceiverVideoIsolation
                        ReceiverVideoIsolation::class.java.getDeclaredMethod("transitionTimedOut", Long::class.javaPrimitiveType)
                            .apply { isAccessible = true }.invoke(controller, 2L)
                        assertEquals("BLOCKED", controller.status().getString("state"))
                        assertFalse(controller.status().getBoolean("pending"))
                        Wire.write(media.video.outputStream, videoConfig(941).copy(generation = 2))
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        frame(2, 1_066_666, false)
                        frame(2, 1_100_000, true)
                        assertTrue(restoredRendered.await(3, TimeUnit.SECONDS))
                        videoProof(owner, 2)
                        assertEquals("dependent picture reached the new decoder", 2, nativeInputs.get())
                        assertFalse(player.get().receiveIsolationCurrent(cutIngress))
                        val normal = controller.status()
                        assertEquals("UNKNOWN", normal.getString("effectiveMode"))
                        assertEquals("BLOCKED:OWNER_CHANGED", normal.getString("state"))
                        assertFalse(normal.getBoolean("normalRecoveryConfirmed"))
                        assertTrue(normal.isNull("normalVideoGeneration"))
                        val confirmed = mode(2, "NORMAL")
                        assertEquals("UNKNOWN", confirmed.getString("effectiveMode"))
                        assertFalse(confirmed.getBoolean("pending"))
                        assertFalse(confirmed.getJSONObject("metrics").getBoolean("normalRecoveryConfirmed"))
                        send(owner, Type.STOP, JSONObject().put("reason", "done"), 941)
                        var ended = false
                        repeat(30) {
                            if (!ended) ended = readTrackControl(owner).type == Type.SESSION_END
                        }
                        assertTrue(ended)
                    }
                }
            }
        }
    }

    @Test(timeout = 20_000) fun blockedObserverFinalLossAndLocalMetricsRemainSessionScoped() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val retired = CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val session = 314L
        try {
            ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
                discoveryEnabled = false, acquireSession = { AutoCloseable { retired.countDown() } },
                controlObservedForTests = { message, boundary ->
                    if (message.type == Type.PONG && boundary == "WRITING") {
                        entered.countDown()
                        check(release.await(8, TimeUnit.SECONDS))
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    negotiate(owner, session, telemetry = true)
                    val activeField = ReceiverServer::class.java.getDeclaredField("active").apply { isAccessible = true }
                    val connection = checkNotNull((activeField.get(server) as java.util.concurrent.atomic.AtomicReference<*>).get())
                    val id = connection.javaClass.getDeclaredField("connectionId").apply { isAccessible = true }
                        .getLong(connection)
                    assertNotNull(server.controlRetirementMetrics(id, session))
                    assertNull(server.controlRetirementMetrics(id + 1, session))
                    assertNull(server.controlRetirementMetrics(id, session + 1))
                    send(owner, Type.PING, JSONObject().put("nonce", 3), session)
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    executor.submit { server.disconnect("receiver stop") }.get(2, TimeUnit.SECONDS)
                    var terminal: Message? = null
                    var finalLoss: dev.redrain.cast.diagnostics.ControlRetirementLoss? = null
                    repeat(16) {
                        if (terminal == null) {
                            val message = readTrackControl(owner)
                            if (message.type == Type.STATUS) {
                                val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(message.payload)
                                if (batch.final) finalLoss = batch.controlRetirementLoss
                            }
                            if (message.type == Type.STOP) terminal = message
                        }
                    }
                    assertEquals(Type.STOP, terminal?.type)
                    assertTrue(checkNotNull(finalLoss).observerPending > 0)
                    send(owner, Type.SESSION_END, JSONObject().put("reason", "stopped"), session)
                    assertTrue(retired.await(3, TimeUnit.SECONDS))
                    assertTrue(checkNotNull(server.controlRetirementMetrics(id, session)).pending > 0)
                    assertNull(server.controlRetirementMetrics(id + 1, session))
                    release.countDown()
                }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 20_000) fun stalledRecoverySubscriberCannotDelayRequestOrTrackReconfiguration() {
        val subscriberEntered = CountDownLatch(1)
        val releaseSubscriber = CountDownLatch(1)
        val creates = AtomicInteger()
        val video = mockVideoPlayer()
        Mockito.doAnswer {
            QueuePressure(1, QueueLimit.PACKETS, 1, 4, 2, 8, 0, 1, 4, 1000)
        }.`when`(video).tryOffer(Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
                discoveryEnabled = false, videoFactory = { _, _, _, _ ->
                    if (creates.incrementAndGet() == 2) video else mockVideoPlayer()
                }, onDiscoveryDiagnostic = { line ->
                    if (line.startsWith("event=V4_LANE_RETIRED track=1")) {
                        subscriberEntered.countDown()
                        check(releaseSubscriber.await(8, TimeUnit.SECONDS))
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 313, recovery = true)).use { media ->
                        media.write(videoConfig(313))
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        media.video.shutdownOutput()
                        assertTrue(subscriberEntered.await(2, TimeUnit.SECONDS))
                        media.write(videoConfig(313).copy(generation = 2))
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 313,
                            track = 1, generation = 2, ptsUs = 0, flags = 1,
                            payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        val pressure = readTrackControl(owner)
                        assertEquals(Type.STATUS, pressure.type)
                        assertEquals("stream-recovery-request", pressure.json().getString("state"))
                        assertEquals(2, pressure.json().getInt("generation"))
                        media.write(videoConfig(313).copy(generation = 3))
                        val ready = readTrackControl(owner)
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(3L, ready.generation)
                        assertEquals(3, creates.get())
                        send(owner, Type.STOP, JSONObject().put("reason", "done"), 313)
                        assertEquals(Type.SESSION_END, readTrackControl(owner).type)
                    }
                }
            }
        } finally { releaseSubscriber.countDown() }
    }

    @Test(timeout = 20_000) fun stalledControlObservationDoesNotHoldEitherTrackOrDelayStopFence() {
        val controlEntered = CountDownLatch(1)
        val releaseControl = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        val audioAdmitted = CountDownLatch(1)
        val leaseClosed = CountDownLatch(1)
        val renders = AtomicInteger()
        val failures = java.util.concurrent.CopyOnWriteArrayList<String>()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val audio = mockAudioPlayer().also {
            Mockito.`when`(it.decoderDescription).thenReturn("fixture")
            Mockito.doAnswer { audioAdmitted.countDown(); null }.`when`(it).tryOffer(
                Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        }
        try {
            ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
                discoveryEnabled = false, videoClockImplementedForTests = true,
                videoFactory = { format, clock, failed, generation ->
                    val delegate = RenderingDecoder(renders)
                    val decoder = object : VideoDecoder by delegate {
                        override fun releaseOutput(index: Int, renderAtNs: Long?) {
                            delegate.releaseOutput(index, renderAtNs)
                            if (renderAtNs != null) rendered.countDown()
                        }
                    }
                    VideoPlayer(format, clock, failed, decoder, generation)
                },
                audioFactory = { _, _, _ -> audio },
                acquireSession = { AutoCloseable { leaseClosed.countDown() } },
                onFailure = { failures.add(it.logMessage()) },
                controlObservedForTests = { message, boundary ->
                    if (message.type == Type.PONG && boundary == "WRITING") {
                        controlEntered.countDown()
                        check(releaseControl.await(8, TimeUnit.SECONDS))
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 312, recovery = true, audio = true,
                        videoClock = true)).use { media ->
                        send(owner, Type.PING, JSONObject().put("nonce", 91), 312)
                        assertTrue(controlEntered.await(2, TimeUnit.SECONDS))
                        configure(media.video, 312)
                        media.write(Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 312, 2, 1))
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 312,
                            track = 1, generation = 1, ptsUs = 1_000_000, flags = 1,
                            payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 312,
                            track = 2, generation = 1, ptsUs = 1_000_000, payload = ByteArray(4)))
                        assertTrue("Video playback waited for control diagnostics", rendered.await(2, TimeUnit.SECONDS))
                        assertTrue("Audio admission waited for control diagnostics", audioAdmitted.await(2, TimeUnit.SECONDS))
                        executor.submit { server.disconnect("receiver stop") }.get(2, TimeUnit.SECONDS)
                        assertEquals(Type.PONG, readTrackControl(owner).type)
                        var terminal: Message? = null
                        repeat(16) {
                            if (terminal == null) {
                                val message = readTrackControl(owner)
                                if (message.type == Type.STOP) terminal = message
                            }
                        }
                        assertEquals("STOP waited for the blocked observer", Type.STOP, terminal?.type)
                        releaseControl.countDown()
                        send(owner, Type.SESSION_END, JSONObject().put("reason", "stopped"), 312)
                        assertTrue(leaseClosed.await(3, TimeUnit.SECONDS))
                        assertEquals(1, renders.get())
                        assertTrue(failures.toString(), failures.isEmpty())
                    }
                }
            }
        } finally {
            releaseControl.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 15_000) fun negotiatedTrackStartsBeforeSiblingSocketAttaches() {
        for (first in listOf(1, 2)) {
            val admitted = CountDownLatch(1)
            ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                videoFactory = { _, _, _, _ -> mockVideoPlayer() },
                audioFactory = { _, _, _ -> mockAudioPlayer().also {
                    Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                } },
                afterMediaAdmission = { if (it == first) admitted.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    val accepted = negotiate(owner, 311, recovery = true, audio = true, videoClock = true)
                    MediaSockets.connect(server, 311, accepted.json().getString("mediaToken"),
                        if (first == 1) "video" else "audio").use { lane ->
                        val config = if (first == 1) videoConfig(311)
                        else Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "raw")
                            .put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()).put("incarnation", 1), 311, 2, 1)
                        Wire.write(lane.outputStream, config)
                        val ready = readTrackControl(owner)
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(first, ready.track)
                        val packet = if (first == 1) Message(Type.VIDEO_FRAME, session = 311,
                            track = 1, generation = 1, ptsUs = 1_000_000, flags = 1,
                            payload = byteArrayOf(0, 0, 0, 1, 0x65))
                        else Message(Type.AUDIO_PACKET, session = 311, track = 2, generation = 1,
                            ptsUs = 1_000_000, payload = ByteArray(4))
                        Wire.write(lane.outputStream, packet)
                        assertTrue("Initial playback waited for sibling attachment",
                            admitted.await(2, TimeUnit.SECONDS))
                        stop(owner, 311)
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun audioRecoveryClockCallbacksRunOutsidePlaybackStateLocks() {
        val clock = PlaybackClock()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val admitted = CountDownLatch(1)
        val firstAdmitted = CountDownLatch(1)
        val admissions = AtomicInteger()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                clockFactory = { clock },
                audioFactory = { _, _, _ -> mockAudioPlayer().also {
                    Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                } },
                afterMediaAdmission = {
                    if (it == 2) {
                        if (admissions.incrementAndGet() == 1) firstAdmitted.countDown()
                        else admitted.countDown()
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 310, recovery = true, audio = true,
                        videoClock = true)).use { media ->
                        val config = Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "raw")
                            .put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), 310, 2, 1)
                        media.write(config)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        media.write(config.copy(generation = 2,
                            payload = config.json().put("recoveryPtsUs", "1000000").toString().toByteArray()))
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        val player = connection.javaClass.getDeclaredField("audio")
                            .apply { isAccessible = true }.get(connection) as AudioPlayer
                        media.write(Message(Type.AUDIO_PACKET, session = 310,
                            track = 2, generation = 2, ptsUs = 1_000_000, payload = ByteArray(4)))
                        assertTrue(firstAdmitted.await(2, TimeUnit.SECONDS))
                        clock.mappingObserved = { values, _, _ ->
                            if (values[0] == CausalEvidence.Mapping.RECOVERY_END.ordinal.toLong()) {
                                entered.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                        }
                        val completion = executor.submit {
                            player.onAudibleSource(1_000_000L)
                        }
                        try {
                            assertTrue(entered.await(2, TimeUnit.SECONDS))
                            Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 310,
                                track = 2, generation = 2, ptsUs = 1_000_020, payload = ByteArray(4)))
                            assertTrue("Audio clock callback held playback state", admitted.await(2, TimeUnit.SECONDS))
                            assertEquals(StreamRecoveryProtocol.COMPLETE,
                                readTrackControl(owner).json().getString("state"))
                        } finally { release.countDown() }
                        completion.get(2, TimeUnit.SECONDS)
                        stop(owner, 310)
                    }
                }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 30_000) fun negotiatedTrackConfiguresAdmitsAndRecoversWithoutSessionOrSiblingStateLock() {
        for (first in listOf(1, 2)) for (holdSession in listOf(true, false)) {
            val initialAdmitted = CountDownLatch(1)
            val recoveryAdmitted = CountDownLatch(1)
            val admissions = AtomicInteger()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
                    bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                    videoFactory = { _, _, _, _ -> mockVideoPlayer() },
                    audioFactory = { _, _, _ -> mockAudioPlayer().also {
                        Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                    } },
                    afterMediaAdmission = { track ->
                        if (track == first) {
                            if (admissions.incrementAndGet() == 1) initialAdmitted.countDown()
                            else recoveryAdmitted.countDown()
                        }
                    }).use { server ->
                    server.start()
                    control(server).use { owner ->
                        MediaSockets.attach(server, negotiate(owner, 309, recovery = true, audio = true,
                            videoClock = true)).use { media ->
                            val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                                .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                            val lock = if (holdSession)
                                connection.javaClass.getDeclaredField("playbackLock")
                                    .apply { isAccessible = true }.get(connection)
                            else (connection.javaClass.getDeclaredField("trackPlaybackState")
                                .apply { isAccessible = true }.get(connection) as Array<*>)[3 - first]
                            val holder = executor.submit {
                                synchronized(checkNotNull(lock)) {
                                    entered.countDown()
                                    check(release.await(10, TimeUnit.SECONDS))
                                }
                            }
                            try {
                                assertTrue(entered.await(2, TimeUnit.SECONDS))
                                val channel = if (first == 1) media.video else media.audio
                                val config = if (first == 1) videoConfig(309)
                                else Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "raw")
                                    .put("sampleRate", 48000).put("channels", 2)
                                    .put("sampleFormat", "s16le").put("csd", JSONArray()), 309, 2, 1)
                                val packet = if (first == 1) Message(Type.VIDEO_FRAME, session = 309,
                                    track = 1, generation = 1, ptsUs = 1_000_000, flags = 1,
                                    payload = byteArrayOf(0, 0, 0, 1, 0x65))
                                else Message(Type.AUDIO_PACKET, session = 309, track = 2, generation = 1,
                                    ptsUs = 1_000_000, payload = ByteArray(4))
                                media.write(config)
                                val initialReady = readTrackControl(owner)
                                assertEquals(Type.STREAM_READY, initialReady.type)
                                assertEquals(first, initialReady.track)
                                Wire.write(channel.outputStream, packet)
                                assertTrue("Initial admission waited for another lane",
                                    initialAdmitted.await(2, TimeUnit.SECONDS))
                                val recoveryConfig = if (first == 1) config.copy(generation = 2)
                                else config.copy(generation = 2, payload = config.json()
                                    .put("recoveryPtsUs", "1000000").toString().toByteArray())
                                media.write(recoveryConfig)
                                val recoveredReady = readTrackControl(owner)
                                assertEquals(Type.STREAM_READY, recoveredReady.type)
                                assertEquals(first, recoveredReady.track)
                                assertEquals(2L, recoveredReady.generation)
                                media.write(packet.copy(generation = 2))
                                assertTrue("Recovery admission waited for another lane",
                                    recoveryAdmitted.await(2, TimeUnit.SECONDS))
                            } finally {
                                release.countDown()
                            }
                            holder.get(2, TimeUnit.SECONDS)
                            stop(owner, 309)
                        }
                    }
                }
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test(timeout = 20_000) fun independentQueueLimitsReachInitialAndRecoveryTrackFactories() {
        val videoSpans = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val audioSpans = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
            videoFactoryWithQueueLimit = { _, _, _, _, span ->
                videoSpans.add(span)
                mockVideoPlayer()
            },
            audioFactoryWithQueueLimit = { _, _, _, span ->
                audioSpans.add(span)
                mockAudioPlayer().also {
                    Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                }
            }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 308, recovery = true, audio = true,
                    videoClock = true, videoQueueLimitMs = 500, audioQueueLimitMs = 1000)).use { media ->
                    val audioConfig = Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), 308, 2, 1)
                    media.write(audioConfig)
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    configure(media.video, 308)
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    Wire.write(media.video.outputStream, videoConfig(308).copy(generation = 2))
                    val videoReady = Wire.read(owner.inputStream)
                    assertEquals(Type.STREAM_READY, videoReady.type)
                    assertEquals(2L, videoReady.generation)
                    media.write(audioConfig.copy(generation = 2,
                        payload = audioConfig.json().put("recoveryPtsUs", "1000000").toString().toByteArray()))
                    val audioReady = Wire.read(owner.inputStream)
                    assertEquals(Type.STREAM_READY, audioReady.type)
                    assertEquals(2L, audioReady.generation)
                    assertEquals(listOf(500_000L, 500_000L), videoSpans.toList())
                    assertEquals(listOf(1_000_000L, 1_000_000L), audioSpans.toList())
                    stop(owner, 308)
                }
            }
        }
    }

    @Test(timeout = 20_000) fun independentVideoProgressesWhileAudioRecoveryWaitsForItsClock() {
        val clock = PlaybackClock()
        val renders = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
                clockFactory = { clock },
                videoFactory = { format, shared, failed, generation ->
                    VideoPlayer(format, shared, failed, RenderingDecoder(renders), generation)
                },
                audioFactory = { _, _, _ -> mockAudioPlayer().also {
                    Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                } }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 307, recovery = true, audio = true,
                        videoClock = true)).use { media ->
                        val audioConfig = Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 307, 2, 1)
                        media.write(audioConfig)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        configure(media.video, 307)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        val frame = Message(Type.VIDEO_FRAME, session = 307, track = 1, generation = 1,
                            ptsUs = 1_000_000, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65))
                        Wire.write(media.video.outputStream, frame)
                        assertEquals(StreamRecoveryProtocol.KEY, Wire.read(owner.inputStream).json().getString("state"))
                        assertEquals(StreamRecoveryProtocol.COMPLETE, Wire.read(owner.inputStream).json().getString("state"))
                        await { renders.get() == 1 }
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        val generation = connection.javaClass.getDeclaredField("audioGeneration").apply { isAccessible = true }
                        val holder = executor.submit {
                            synchronized(clock) {
                                entered.countDown()
                                check(release.await(5, TimeUnit.SECONDS))
                            }
                        }
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        media.write(audioConfig.copy(generation = 2,
                            payload = audioConfig.json().put("recoveryPtsUs", "1000000").toString().toByteArray()))
                        await { generation.getLong(connection) == 2L }
                        Wire.write(media.video.outputStream, frame.copy(flags = 0))
                        await { renders.get() == 2 }
                        release.countDown()
                        holder.get(2, TimeUnit.SECONDS)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        stop(owner, 307)
                    }
                }
            }
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 20_000) fun audioRecoveryDoesNotRequestVideoRefresh() {
        val clock = PlaybackClock()
        val renders = AtomicInteger()
        val players = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
            clockFactory = { clock },
            videoFactory = { format, shared, failed, generation ->
                players.incrementAndGet()
                VideoPlayer(format, shared, failed, RenderingDecoder(renders), generation)
            },
            audioFactory = { _, _, _ -> mockAudioPlayer().also {
                Mockito.`when`(it.decoderDescription).thenReturn("fixture")
            } }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 306, recovery = true, audio = true,
                    videoClock = true)).use { media ->
                    media.write(Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), 306, 2, 1))
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    configure(media.video, 306)
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    val key = Message(Type.VIDEO_FRAME, session = 306, track = 1, generation = 1,
                        ptsUs = 1_000_000, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65))
                    Wire.write(media.video.outputStream, key)
                    assertEquals(StreamRecoveryProtocol.KEY, Wire.read(owner.inputStream).json().getString("state"))
                    assertEquals(StreamRecoveryProtocol.COMPLETE, Wire.read(owner.inputStream).json().getString("state"))
                    await { renders.get() == 1 }
                    owner.soTimeout = 250
                    try {
                        Wire.read(owner.inputStream)
                        fail("Healthy startup unexpectedly requested a refresh")
                    } catch (_: SocketTimeoutException) { }
                    owner.soTimeout = 3000
                    val recoveringAudio = Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray())
                            .put("recoveryPtsUs", "1000000"), 306, 2, 2)
                    media.write(recoveringAudio)
                    val ready = Wire.read(owner.inputStream)
                    assertEquals(Type.STREAM_READY, ready.type)
                    assertEquals(2L, ready.generation)
                    owner.soTimeout = 250
                    try {
                        Wire.read(owner.inputStream)
                        fail("Audio recovery unexpectedly requested a video refresh")
                    } catch (_: SocketTimeoutException) { }
                    assertEquals(1, renders.get())
                    assertEquals(1, players.get())
                    owner.soTimeout = 3000
                    stop(owner, 306)
                }
            }
        }
    }

    @Test(timeout = 20_000) fun negotiatedTracksAdmitMediaAndProveVideoBeforeOtherTrackIsReady() {
        for (first in listOf(1, 2)) {
            val admitted = arrayOf(CountDownLatch(0), CountDownLatch(1), CountDownLatch(1))
            val renders = AtomicInteger()
            val audio = mockAudioPlayer().also {
                Mockito.`when`(it.decoderDescription).thenReturn("fixture")
            }
            ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
                videoFactory = { format, clock, failed, generation ->
                    VideoPlayer(format, clock, failed, RenderingDecoder(renders), generation)
                },
                audioFactory = { _, _, _ -> audio },
                afterMediaAdmission = { admitted[it].countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 302, recovery = true, audio = true,
                        videoClock = true)).use { media ->
                        fun configureTrack(track: Int) {
                            if (track == 1) configure(media.video, 302)
                            else media.write(Message.json(Type.STREAM_CONFIG,
                                JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                    .put("sampleFormat", "s16le").put("csd", JSONArray()), 302, 2, 1))
                            val ready = Wire.read(owner.inputStream)
                            assertEquals(Type.STREAM_READY, ready.type)
                            assertEquals(track, ready.track)
                        }
                        fun sendTrack(track: Int) {
                            val message = if (track == 1)
                                Message(Type.VIDEO_FRAME, session = 302, track = 1, generation = 1,
                                    ptsUs = 1_000_000, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65))
                            else Message(Type.AUDIO_PACKET, session = 302, track = 2, generation = 1,
                                ptsUs = 1_000_000, payload = ByteArray(4))
                            Wire.write(if (track == 1) media.video.outputStream else media.audio.outputStream, message)
                            assertTrue("Track $track did not admit its own media", admitted[track].await(3, TimeUnit.SECONDS))
                        }
                        configureTrack(first)
                        sendTrack(first)
                        if (first == 1) {
                            assertEquals(StreamRecoveryProtocol.KEY, Wire.read(owner.inputStream).json().getString("state"))
                            assertEquals(StreamRecoveryProtocol.COMPLETE, Wire.read(owner.inputStream).json().getString("state"))
                        }
                        configureTrack(3 - first)
                        sendTrack(3 - first)
                        if (first == 2) {
                            assertEquals(StreamRecoveryProtocol.KEY, Wire.read(owner.inputStream).json().getString("state"))
                            assertEquals(StreamRecoveryProtocol.COMPLETE, Wire.read(owner.inputStream).json().getString("state"))
                        }
                        await { renders.get() == 1 }
                        assertEquals(1, renders.get())
                        stop(owner, 302)
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun unimplementedMandatoryVideoClockRejectsV4BeforeAdmission() {
        ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = false).use { server ->
            server.start()
            control(server).use { owner ->
                send(owner, Type.HELLO, V4Fixtures.hello("sender", "test"))
                val rejection = Wire.read(owner.inputStream)
                assertEquals(Type.ERROR, rejection.type)
                assertEquals("UNSUPPORTED_CONFIG", rejection.json().getString("code"))
                assertClosed(owner)
                assertFalse(server.busyForUpdate)
            }
        }
    }

    @Test(timeout = 15_000) fun missingInitialTrackExpiresIndependentlyWhileReadyTrackContinues() {
        val now = AtomicLong(1000)
        val admitted = CountDownLatch(1)
        val continued = CountDownLatch(1)
        val admissions = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
            timeMilliseconds = now::get,
            audioFactory = { _, _, _ -> mockAudioPlayer().also {
                Mockito.`when`(it.decoderDescription).thenReturn("fixture")
            } },
            afterMediaAdmission = {
                if (it == 2) {
                    if (admissions.incrementAndGet() == 1) admitted.countDown()
                    else continued.countDown()
                }
            }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 303, recovery = true, audio = true,
                    videoClock = true)).use { media ->
                    media.write(Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), 303, 2, 1))
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 303, track = 2,
                        generation = 1, ptsUs = 1_000_000, payload = ByteArray(4)))
                    assertTrue(admitted.await(3, TimeUnit.SECONDS))
                    val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                        .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                    val player = connection.javaClass.getDeclaredField("audio")
                        .apply { isAccessible = true }.get(connection) as AudioPlayer
                    player.onAudibleSource(1_000_000)
                    assertEquals(StreamRecoveryProtocol.COMPLETE,
                        V4Fixtures.expect(owner, Type.STATUS).json().getString("state"))
                    val tick = connection.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }
                    now.set(10_999)
                    tick.invoke(connection)
                    val error = connection.javaClass.getDeclaredField("connectionError")
                        .apply { isAccessible = true }.get(connection) as AtomicReference<*>
                    assertNull(error.get())
                    now.set(11_001)
                    tick.invoke(connection)
                    assertClosed(media.video)
                    assertNull(error.get())
                    ping(owner, 303)
                    media.write(Message(Type.AUDIO_PACKET, session = 303, track = 2,
                        generation = 1, ptsUs = 1_000_020, payload = ByteArray(4)))
                    assertTrue(continued.await(3, TimeUnit.SECONDS))
                    stop(owner, 303)
                    assertClosed(media.audio)
                }
            }
        }
    }

    @Test(timeout = 20_000) fun negotiatedConcurrentRecoveriesProveEachTrackIndependently() {
        val videoPackets = AtomicInteger()
        val admittedVideo = CountDownLatch(1)
        val admittedAudio = CountDownLatch(1)
        val clock = PlaybackClock({ 0L }) {}
        ReceiverServer.forProtocolTests("Receiver", videoClockImplementedForTests = true,
            clockFactory = { clock },
            videoFactory = { _, _, _, _ -> mockVideoPlayer() },
            audioFactory = { _, _, _ -> mockAudioPlayer().also {
                Mockito.`when`(it.decoderDescription).thenReturn("fixture")
            } },
            afterMediaAdmission = {
                if (it == 1 && videoPackets.incrementAndGet() == 2) admittedVideo.countDown()
                if (it == 2) admittedAudio.countDown()
            }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 304, recovery = true, audio = true,
                    videoClock = true)).use { media ->
                    val audioConfig = Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), 304, 2, 1)
                    configure(media.video, 304)
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    media.write(audioConfig)
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    val source = clock.anchorObservedAudio(0, 48000)
                    clock.audioWritten(100_000)
                    clock.observeAudio(source, 0, 0)
                    val key = Message(Type.VIDEO_FRAME, session = 304, track = 1, generation = 1,
                        ptsUs = 1_000_000, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65))
                    Wire.write(media.video.outputStream, key)
                    await { videoPackets.get() == 1 }
                    val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                        .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                    val videoField = connection.javaClass.getDeclaredField("video").apply { isAccessible = true }
                    val original = videoField.get(connection) as VideoPlayer
                    original.onDecoded(1_000_000L)
                    assertEquals(StreamRecoveryProtocol.KEY, Wire.read(owner.inputStream).json().getString("state"))
                    owner.soTimeout = 150
                    assertThrows(SocketTimeoutException::class.java) { Wire.read(owner.inputStream) }
                    owner.soTimeout = 3000
                    original.onRendered(1_000_000L)
                    assertEquals(StreamRecoveryProtocol.COMPLETE, Wire.read(owner.inputStream).json().getString("state"))
                    Wire.write(media.video.outputStream, videoConfig(304).copy(generation = 2))
                    media.write(audioConfig.copy(generation = 2,
                        payload = audioConfig.json().put("recoveryPtsUs", "1000000").toString().toByteArray()))
                    val ready = listOf(Wire.read(owner.inputStream), Wire.read(owner.inputStream))
                    assertEquals(setOf(1, 2), ready.map { it.track }.toSet())
                    assertTrue(ready.all { it.type == Type.STREAM_READY && it.generation == 2L })
                    original.onDecoded(1_000_000L)
                    original.onRendered(1_000_000L)
                    owner.soTimeout = 150
                    assertThrows(SocketTimeoutException::class.java) { Wire.read(owner.inputStream) }
                    owner.soTimeout = 3000
                    Wire.write(media.video.outputStream, key.copy(generation = 2))
                    Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 304, track = 2,
                        generation = 2, ptsUs = 1_000_000, payload = ByteArray(4)))
                    assertTrue(admittedVideo.await(3, TimeUnit.SECONDS))
                    assertTrue(admittedAudio.await(3, TimeUnit.SECONDS))
                    val replacement = videoField.get(connection) as VideoPlayer
                    replacement.onDecoded(1_000_000L)
                    assertEquals(StreamRecoveryProtocol.KEY, Wire.read(owner.inputStream).json().getString("state"))
                    owner.soTimeout = 150
                    assertThrows(SocketTimeoutException::class.java) { Wire.read(owner.inputStream) }
                    owner.soTimeout = 3000
                    replacement.onRendered(1_000_000L)
                    assertEquals(StreamRecoveryProtocol.COMPLETE, Wire.read(owner.inputStream).json().getString("state"))
                    val audio = connection.javaClass.getDeclaredField("audio").apply { isAccessible = true }
                        .get(connection) as AudioPlayer
                    audio.onAudibleSource(1_000_000L)
                    val audioProof = Wire.read(owner.inputStream).json()
                    assertEquals(StreamRecoveryProtocol.COMPLETE, audioProof.getString("state"))
                    assertEquals(2, audioProof.getInt("track"))
                    stop(owner, 304)
                }
            }
        }
    }

    @Test(timeout = 15_000) fun audioOnlyNegotiationRejectsVideoLaneAndReadiesOnlyAudioWithoutVideoDecoder() {
        val videoCreated = AtomicInteger()
        val audioCreated = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver",
            videoFactory = { _, _, _, _ ->
                videoCreated.incrementAndGet()
                error("Audio-only must not create a video decoder")
            },
            audioFactory = { _, _, _ ->
                audioCreated.incrementAndGet()
                mockAudioPlayer().also {
                    Mockito.`when`(it.decoderDescription).thenReturn("test audio decoder")
                }
            }).use { server ->
            server.start()
                fun beginAudioOnly(owner: Socket, session: Long): MediaSockets {
                    send(owner, Type.HELLO, V4Fixtures.hello("sender", "test").put("audioOnlyVersion", 1))
                    val hello = Wire.read(owner.inputStream)
                    assertEquals(Type.HELLO, hello.type)
                    assertEquals(1, hello.json().getInt("audioOnlyVersion"))
                    val request = JSONObject().put("video", JSONObject()
                        .put("enabled", false).put("codec", "h264").put("encoder", "")
                        .put("bitrate", 8_000_000).put("maxSize", 1920).put("maxFps", 0)
                        .put("displayId", 0).put("orientation", "0").put("crop", JSONObject.NULL)
                        .put("codecOptions", ""))
                        .put("audio", JSONObject().put("enabled", true).put("codec", "raw")
                            .put("encoder", "").put("bitrate", 192_000).put("source", "playback")
                            .put("codecOptions", ""))
                    ReceiverOptionProtocol.apply(request,
                        ReceiverOptions(audioQueueLimitMs = 250), videoEnabled = false, audioEnabled = true)
                    send(owner, Type.SESSION_REQUEST, request, session)
                    val accepted = Wire.read(owner.inputStream)
                    assertEquals(Type.SESSION_ACCEPT, accepted.type)
                    val tracks = accepted.json().getJSONArray("tracks")
                    assertEquals(1, tracks.length())
                    assertEquals(2, tracks.getInt(0))
                    rejectMedia(server, session, accepted.json().getString("mediaToken"), "video")
                    return MediaSockets.attach(server, accepted)
                }
                fun configureAudio(owner: Socket, media: MediaSockets, session: Long) {
                    media.write(Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), session, 2, 1))
                    var ready: Message
                    do { ready = Wire.read(owner.inputStream) }
                    while (ready.type == Type.STATUS || ready.type == Type.PING)
                    assertEquals(Type.STREAM_READY, ready.type)
                    assertEquals(2, ready.track)
                }
                fun currentTicket(session: Long): Triple<Long, Long, Long> {
                    val active = checkNotNull((server.javaClass.getDeclaredField("active")
                        .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                    fun longField(name: String) = active.javaClass.getDeclaredField(name)
                        .apply { isAccessible = true }.getLong(active)
                    return Triple(longField("connectionId"), session, longField("audioEpoch"))
                }
                var firstTicket: Triple<Long, Long, Long>? = null
            control(server).use { owner ->
                    val media = beginAudioOnly(owner, 301)
                    media.use {
                    assertTrue(media.audio.isConnected)
                    owner.soTimeout = 150
                        try {
                            while (true) {
                                val pending = Wire.read(owner.inputStream)
                                assertEquals("Only non-readiness status is allowed before audio config",
                                    Type.STATUS, pending.type)
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                    }
                    owner.soTimeout = 3000
                        configureAudio(owner, media, 301)
                    assertEquals(1, audioCreated.get())
                    assertEquals(0, videoCreated.get())
                        firstTicket = currentTicket(301)
                        assertTrue(server.audioSubmissionCurrent(firstTicket!!.first, firstTicket!!.second, firstTicket!!.third))
                    send(owner, Type.STOP, JSONObject().put("reason", "test"), 301)
                    var terminal: Message
                    do { terminal = Wire.read(owner.inputStream) }
                    while (terminal.type == Type.STATUS || terminal.type == Type.PING)
                    assertEquals(Type.SESSION_END, terminal.type)
                }
            }
                await { !server.busyForUpdate }
                assertFalse(server.audioSubmissionCurrent(firstTicket!!.first, firstTicket!!.second, firstTicket!!.third))
                control(server).use { replacement ->
                    val media = beginAudioOnly(replacement, 301)
                    media.use {
                        configureAudio(replacement, media, 301)
                        val freshTicket = currentTicket(301)
                        assertNotEquals(firstTicket!!.first, freshTicket.first)
                        assertFalse(server.audioSubmissionCurrent(firstTicket!!.first, firstTicket!!.second, firstTicket!!.third))
                        assertTrue(server.audioSubmissionCurrent(freshTicket.first, freshTicket.second, freshTicket.third))
                        send(replacement, Type.STOP, JSONObject().put("reason", "test"), 301)
                        var terminal: Message
                        do { terminal = Wire.read(replacement.inputStream) }
                        while (terminal.type == Type.STATUS || terminal.type == Type.PING)
                        assertEquals(Type.SESSION_END, terminal.type)
                }
                }
        }
    }

    @Test(timeout = 15_000) fun obsoleteValidationFailureDoesNotTerminateRecovery() {
        val blockNext = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val initialAdmitted = CountDownLatch(1)
        val finished = CountDownLatch(3)
        val player = mockVideoPlayer()
        Mockito.doAnswer { initialAdmitted.countDown(); null }.`when`(player).tryOffer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver",
                videoFactory = { _, _, _, generation -> if (generation == 1L) player else mockVideoPlayer() },
                beforeMediaValidation = {
                    if (it == 1 && blockNext.compareAndSet(true, false)) {
                        entered.countDown()
                        release.await()
                    }
                }, afterMediaAdmission = { if (it == 1) finished.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 220, recovery = true)).use { media ->
                        media.write(videoConfig(220))
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 220, 1, 1, 0,
                            flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        assertTrue(initialAdmitted.await(2, TimeUnit.SECONDS))
                        blockNext.set(true)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 220, 1, 1, 1,
                            payload = byteArrayOf(1)))
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        media.write(videoConfig(220).copy(generation = 2))
                        val ready = V4Fixtures.expect(owner, Type.STREAM_READY)
                        assertEquals(2L, ready.generation)
                        media.write(Message(Type.VIDEO_FRAME, 220, 1, 2, 0,
                            flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        release.countDown()
                        assertTrue(finished.await(2, TimeUnit.SECONDS))
                        ping(owner, 220)
                        stop(owner, 220)
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 15_000) fun retiredAdmissionPressureCannotRecoverReplacementVideo() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(2)
        val events = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val old = mockVideoPlayer()
        val replacement = mockVideoPlayer()
        Mockito.doAnswer {
            entered.countDown()
            release.await()
            QueuePressure(1, QueueLimit.PACKETS, 1, 4, 2, 8, 0, 1, 4, 1000)
        }.`when`(old).tryOffer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver",
                videoFactory = { _, _, _, generation -> if (generation == 1L) old else replacement },
                onDiscoveryDiagnostic = events::add,
                afterMediaAdmission = { if (it == 1) finished.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 219, recovery = true)).use { media ->
                        try {
                        media.write(videoConfig(219))
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        val frame = Message(Type.VIDEO_FRAME, session = 219, track = 1, generation = 1,
                            ptsUs = 0, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65))
                        Wire.write(media.video.outputStream, frame)
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        media.write(videoConfig(219).copy(generation = 2))
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        media.write(frame.copy(generation = 2))
                        release.countDown()
                        assertTrue(finished.await(2, TimeUnit.SECONDS))
                        ping(owner, 219)
                        assertFalse(events.any { it.startsWith("event=STREAM_RECOVERY_REQUEST track=1") })
                        stop(owner, 219)
                        } finally { release.countDown() }
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 30_000) fun slowVideoValidationDoesNotBlockAudioOrRouteAfterStop() {
        for (recovery in listOf(false, true)) slowVideoValidationDoesNotBlockAudioOrRouteAfterStop(recovery)
    }

    private fun slowVideoValidationDoesNotBlockAudioOrRouteAfterStop(recovery: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val audioOffered = CountDownLatch(1)
        val videoFinished = CountDownLatch(1)
        val videoPlayer = mockVideoPlayer()
        val audioPlayer = mockAudioPlayer()
        Mockito.`when`(audioPlayer.decoderDescription).thenReturn("fixture")
        Mockito.doAnswer { audioOffered.countDown(); null }.`when`(audioPlayer).offer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        Mockito.doAnswer { audioOffered.countDown(); null }.`when`(audioPlayer).tryOffer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver",
                videoFactory = { _, _, _, _ -> videoPlayer },
                audioFactory = { _, _, _ -> audioPlayer },
                beforeMediaValidation = { track ->
                    if (track == 1) { entered.countDown(); release.await() }
                }, afterMediaAdmission = { track -> if (track == 1) videoFinished.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 215, recovery = recovery, audio = true)).use { media ->
                        configure(media.video, 215)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        media.write(Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 215, 2, 1))
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 215, track = 1,
                            generation = 1, ptsUs = 0, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 215, track = 2,
                            generation = 1, ptsUs = 0, payload = ByteArray(4)))
                        assertTrue("audio admission blocked by video validation", audioOffered.await(2, TimeUnit.SECONDS))
                        stop(owner, 215)
                        release.countDown()
                        assertTrue(videoFinished.await(2, TimeUnit.SECONDS))
                        Mockito.verify(videoPlayer, Mockito.never()).offer(
                            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                        Mockito.verify(videoPlayer, Mockito.never()).tryOffer(
                            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 15_000) fun slowAudioClockObservationDoesNotBlockVideoRecoveryKey() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val videoOffered = CountDownLatch(1)
        val audioOffered = CountDownLatch(1)
        val clock = PlaybackClock(nanoTime = { 0L })
        val video = mockVideoPlayer()
        Mockito.doAnswer { videoOffered.countDown(); null }.`when`(video).tryOffer(
            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
        try {
            ReceiverServer.forProtocolTests("Receiver", clockFactory = { clock },
                videoFactory = { _, _, _, _ -> video },
                audioFactory = { _, _, _ ->
                    mockAudioPlayer().also {
                        Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                        Mockito.doAnswer { audioOffered.countDown(); null }.`when`(it).tryOffer(
                            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 217, recovery = true, audio = true)).use { media ->
                        configure(media.video, 217)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        val config = Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 217, 2, 1)
                        media.write(config)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        clock.anchorAudio(0) { entered.countDown(); release.await(); 0 }
                        val observation = CompletableFuture.runAsync { clock.currentUs() }
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        Wire.write(media.video.outputStream, videoConfig(217).copy(generation = 2))
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = 217, track = 1,
                            generation = 2, ptsUs = 0, flags = 1, payload = byteArrayOf(0, 0, 0, 1, 0x65)))
                        assertTrue("video key blocked by audio clock callback", videoOffered.await(2, TimeUnit.SECONDS))
                        Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 217, track = 2,
                            generation = 1, ptsUs = 1_000_000, payload = ByteArray(4)))
                        assertTrue(audioOffered.await(2, TimeUnit.SECONDS))
                        release.countDown()
                        observation.get(2, TimeUnit.SECONDS)
                        stop(owner, 217)
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 15_000) fun delayedRecoveryRequestDoesNotPublishAfterNewGenerationReady() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val configured = CountDownLatch(1)
        val requested = CountDownLatch(1)
        val blockNextTrackPoll = AtomicBoolean(false)
        try {
            ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
                discoveryEnabled = false,
                videoFactory = { _, _, _, _ -> mockVideoPlayer() },
                audioFactory = { _, _, _ ->
                    mockAudioPlayer().also {
                        Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                        Mockito.doReturn(QueuePressure(2, QueueLimit.PACKETS, 1, 4,
                            2, 8, 0, 1, 4, 1000)).`when`(it).tryOffer(
                            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                    }
                }, controlQueuedForTests = {
                    if (it.type == Type.STREAM_READY && it.track == 2 && it.generation == 2L)
                        configured.countDown()
                    if (it.type == Type.STATUS && it.json().optString("state") == StreamRecoveryProtocol.REQUEST &&
                        it.json().optInt("track") == 2) requested.countDown()
                }, beforeTrackPollForTests = {
                    if (blockNextTrackPoll.compareAndSet(true, false)) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 218, recovery = true, audio = true)).use { media ->
                        try {
                        configure(media.video, 218)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        val config = Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 218, 2, 1)
                        media.write(config)
                        assertEquals(Type.STREAM_READY, readTrackControl(owner).type)
                        blockNextTrackPoll.set(true)
                        Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 218,
                            track = 2, generation = 1, ptsUs = 0, payload = ByteArray(4)))
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        assertTrue(requested.await(2, TimeUnit.SECONDS))
                        media.write(config.copy(generation = 2,
                            payload = config.json().put("recoveryPtsUs", "0").toString().toByteArray()))
                        assertTrue(configured.await(2, TimeUnit.SECONDS))
                        release.countDown()
                        val ready = readTrackControl(owner)
                        assertEquals(Type.STREAM_READY, ready.type)
                        assertEquals(2L, ready.generation)
                        ping(owner, 218)
                        stop(owner, 218)
                        } finally { release.countDown() }
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 30_000) fun mediaMessageFailureCapturesMessageTrackAndGenerationAfterAudioConfiguration() {
        for (case in 0..3) {
            val failures = java.util.concurrent.ConcurrentLinkedQueue<org.screencopy.receiver.ui.FailureDiagnostic>()
            val statuses = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val session = 280L + case
            ReceiverServer.forProtocolTests("Receiver", onFailure = { failures.add(it) },
                onStatus = { phase, detail -> statuses.add("$phase: $detail") },
                videoFactory = { _, _, _, generation ->
                    if (case == 1 && generation == 2L) throw IllegalStateException("fixture")
                    if (case == 3 && generation == 3L)
                        throw org.screencopy.receiver.ui.ReceiverOrientationException()
                    mockVideoPlayer()
                }, audioFactory = { _, _, _ ->
                    mockAudioPlayer().also {
                        Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, session, telemetry = true, audio = true)).use { media ->
                        fun ready() {
                            var message: Message
                            do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                            assertEquals(Type.STREAM_READY, message.type)
                            Wire.write(owner.outputStream, Message.json(Type.PING,
                                JSONObject().put("nonce", 17), session))
                            do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                            assertEquals(Type.PONG, message.type)
                            assertEquals(17, message.json().getInt("nonce"))
                        }
                        configure(media.video, session)
                        ready()
                        if (case != 1) {
                            Wire.write(media.video.outputStream, videoConfig(session).copy(generation = 2))
                            ready()
                        }
                        media.write(Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), session, 2, 1))
                        ready()
                        if (case != 1) {
                            val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                                .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                            val terminate = connection.javaClass.getDeclaredMethod("terminateMediaFailure",
                                Exception::class.java, String::class.java, Int::class.javaPrimitiveType,
                                java.lang.Long::class.java, java.lang.Long::class.java,
                                Boolean::class.javaPrimitiveType, Function0::class.java).apply { isAccessible = true }
                            assertEquals(false, terminate.invoke(connection, IllegalStateException("retired"),
                                null, 1, 1L, 1L, true, null))
                            assertTrue(failures.isEmpty())
                        }
                        val generation = if (case in 2..3) 3L else 2L
                        if (case == 1 || case == 3)
                            Wire.write(media.video.outputStream, videoConfig(session).copy(generation = generation))
                        else Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, session = session,
                            track = 1, generation = generation, flags = if (case == 2) 0 else 2,
                            ptsUs = 0, payload = byteArrayOf(1)))
                        var final: SessionTelemetryProtocol.Batch? = null
                        var message: Message
                        do {
                            message = try {
                                Wire.read(owner.inputStream)
                            } catch (error: java.net.SocketTimeoutException) {
                                throw AssertionError("case=$case failures=$failures statuses=$statuses", error)
                            }
                            if (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry") {
                                val batch = SessionTelemetryProtocol.parse(message.payload, "receiver")
                                if (batch.final) final = batch
                            }
                        } while (message.type == Type.STATUS)
                        assertEquals(Type.ERROR, message.type)
                        val batch = checkNotNull(final)
                        assertEquals(1, checkNotNull(batch.firstFailure).track)
                        val capture = batch.events.single {
                            it.kind == CausalEvidence.KIND && it.stage == CausalEvidence.Stage.CAPTURE.ordinal
                        }
                        assertEquals(generation.toInt(), capture.generation)
                        assertEquals(1L, capture.detail[4])
                        if (case == 3) {
                            assertEquals(org.screencopy.receiver.ui.FailureOrigin.PRESENTATION, failures.single().origin)
                            assertEquals(org.screencopy.receiver.ui.FailureReason.RECEIVER_ORIENTATION, failures.single().reason)
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun receiverInitializationFailureCapturesFailingTrackGeneration() {
        for (track in 1..2) {
            val session = 290L + track
            ReceiverServer.forProtocolTests("Receiver",
                videoFactory = { _, _, _, _ ->
                    if (track == 1) throw IllegalStateException("fixture")
                    mockVideoPlayer()
                }, audioFactory = { _, _, _ -> throw IllegalStateException("fixture") }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, session, telemetry = true, audio = track == 2)).use { media ->
                        configure(media.video, session)
                        if (track == 2) {
                            var ready: Message
                            do { ready = Wire.read(owner.inputStream) } while (ready.type == Type.STATUS)
                            assertEquals(Type.STREAM_READY, ready.type)
                            media.write(Message.json(Type.STREAM_CONFIG,
                                JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                    .put("sampleFormat", "s16le").put("csd", JSONArray()), session, 2, 1))
                        }
                        var final: SessionTelemetryProtocol.Batch? = null
                        var message: Message
                        do {
                            message = Wire.read(owner.inputStream)
                            if (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry") {
                                val batch = SessionTelemetryProtocol.parse(message.payload, "receiver")
                                if (batch.final) final = batch
                            }
                        } while (message.type == Type.STATUS)
                        assertEquals(Type.ERROR, message.type)
                        val batch = checkNotNull(final)
                        val first = checkNotNull(batch.firstFailure)
                        assertEquals(DiagnosticKind.RECOVERY.ordinal + 1, first.kind)
                        assertEquals(DiagnosticStage.FAILED.ordinal, first.stage)
                        assertEquals(track, first.track)
                        assertEquals(1, first.generation)
                        assertEquals(DiagnosticPoint.RECOVERY_CONSTRUCT.ordinal.toLong(), first.detail[3])
                        val capture = batch.events.single {
                            it.kind == CausalEvidence.KIND && it.stage == CausalEvidence.Stage.CAPTURE.ordinal
                        }
                        assertEquals(1, capture.generation)
                        assertEquals(track.toLong(), capture.detail[4])
                    }
                }
            }
        }
    }

    @Test(timeout = 30_000) fun v4PlayerFailureRetiresCurrentLaneAndFatalCaptureUsesCurrentMessageGeneration() {
        for (track in 1..2) for (generation in 1..2) {
            val callbacks = java.util.concurrent.ConcurrentHashMap<Int, (String, String) -> Unit>()
            val audioCreations = AtomicInteger()
            val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val session = 300L + track * 10 + generation
            ReceiverServer.forProtocolTests("Receiver", onFailure = { failures.add(it.code) },
                videoFactory = { _, _, failed, videoGeneration ->
                    if (track == 1) callbacks[videoGeneration.toInt()] = failed
                    mockVideoPlayer()
                }, audioFactory = { _, _, failed ->
                    if (track == 2) callbacks[audioCreations.incrementAndGet()] = failed
                    mockAudioPlayer().also {
                        Mockito.`when`(it.decoderDescription).thenReturn("fixture")
                    }
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, session, telemetry = true,
                        recovery = track == 1, audio = track == 2)).use { media ->
                        fun ready(expectedGeneration: Long) {
                            var message: Message
                            do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                            assertEquals(Type.STREAM_READY, message.type)
                            assertEquals(expectedGeneration, message.generation)
                        }
                        media.write(videoConfig(session))
                        ready(1)
                        val audioConfig = Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), session, 2, 1)
                        if (track == 2) {
                            media.write(audioConfig)
                            ready(1)
                        }
                        if (generation == 2) {
                            val replacement = if (track == 1) videoConfig(session).copy(generation = 2)
                                else audioConfig.copy(generation = 2,
                                    payload = audioConfig.json().put("recoveryPtsUs", "0").toString().toByteArray())
                            if (track == 1) Wire.write(media.video.outputStream, replacement)
                            else media.write(replacement)
                            ready(2)
                            checkNotNull(callbacks[1])("DECODER_FAILED", "retired callback")
                            val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                                .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                            connection.javaClass.getDeclaredMethod("playbackFailed", String::class.java, String::class.java,
                                org.screencopy.receiver.ui.FailureOrigin::class.java, java.lang.Long.TYPE,
                                java.lang.Long::class.java).apply { isAccessible = true }.invoke(
                                connection, "DECODER_FAILED", "retired after callback check",
                                if (track == 1) org.screencopy.receiver.ui.FailureOrigin.VIDEO
                                else org.screencopy.receiver.ui.FailureOrigin.AUDIO, 1L,
                                if (track == 2) 1L else null)
                            assertTrue(failures.toString(), failures.isEmpty())
                        }
                        val code = if (track == 1) "DECODER_FAILED" else "AUDIO_FAILED"
                        checkNotNull(callbacks[generation])(code, "current callback")
                        assertClosed(if (track == 1) media.video else media.audio)
                        assertTrue(failures.toString(), failures.isEmpty())
                        ping(owner, session)
                        val nextGeneration = generation + 1L
                        media.write(if (track == 1) videoConfig(session).copy(generation = nextGeneration)
                            else audioConfig.copy(generation = nextGeneration))
                        ready(nextGeneration)
                        checkNotNull(callbacks[generation])(code, "retired after replacement")
                        assertTrue(failures.toString(), failures.isEmpty())
                        Wire.write(media.output(track), Message(if (track == 1) Type.VIDEO_FRAME else Type.AUDIO_PACKET,
                            session = session, track = track, generation = nextGeneration,
                            flags = if (track == 1) 4 else 0, ptsUs = 0,
                            payload = ByteArray(if (track == 1) 4 else 3)))
                        var final: SessionTelemetryProtocol.Batch? = null
                        var message: Message
                        do {
                            message = Wire.read(owner.inputStream)
                            if (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry") {
                                val batch = SessionTelemetryProtocol.parse(message.payload, "receiver")
                                if (batch.final) final = batch
                            }
                        } while (message.type == Type.STATUS)
                        assertEquals(Type.ERROR, message.type)
                        assertEquals("PROTOCOL", message.json().getString("code"))
                        assertEquals(listOf("PROTOCOL"), failures.toList())
                        val batch = checkNotNull(final)
                        assertEquals(0, checkNotNull(batch.firstFailure).generation)
                        assertEquals(track, checkNotNull(batch.firstFailure).track)
                        val capture = batch.events.single {
                            it.kind == CausalEvidence.KIND && it.stage == CausalEvidence.Stage.CAPTURE.ordinal
                        }
                        assertEquals(nextGeneration.toInt(), capture.generation)
                        assertEquals(track.toLong(), capture.detail[4])
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun v4RawAdmissionRetainsDurationGapAndBurstAndRejectsLegacyOversizePacket() {
        val now = AtomicLong(1_000_000_000)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val offered = CountDownLatch(4)
        val arrivals = AtomicInteger()
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        try {
            ReceiverServer.forProtocolTests("Receiver",
                onFailure = { failures.add(it.logMessage()) },
                videoFactory = { _, _, _, _ -> mockVideoPlayer() },
                clockFactory = { PlaybackClock(now::get) },
                audioFactoryWithQueueLimit = { format, clock, failed, spanUs ->
                    val actual = AudioPlayer(format, clock, failed,
                        { Mockito.mock(AudioOutput::class.java) },
                        resamplerFactory = { _, channels -> IdentityPcmResampler(channels) }, threadCpuNs = { 0 },
                        prepareThread = { entered.countDown(); release.await() }, audioQueueSpanUs = spanUs)
                    val player = Mockito.mock(AudioPlayer::class.java, org.mockito.AdditionalAnswers.delegatesTo<Any>(actual))
                    Mockito.doAnswer { invocation ->
                        now.addAndGet(when (arrivals.incrementAndGet()) {
                            1 -> 0L
                            2 -> 20_000_000L
                            3 -> 1_000_000L
                            else -> 300_000_000L
                        })
                        val pressure = actual.tryOffer(invocation.getArgument(0), invocation.getArgument(1))
                        assertNull("Raw admission fixture exceeded its negotiated queue budget", pressure)
                        offered.countDown()
                        pressure
                    }.`when`(player).tryOffer(
                        Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                    player
                }
            ).use { server ->
                server.start()
                control(server).use { owner ->
                    val acceptance = negotiate(owner, 216, telemetry = true, audio = true, audioOnly = true,
                        audioQueueLimitMs = 1000)
                    MediaSockets.attach(server, acceptance).use { media ->
                        media.write(Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 216, 2, 1))
                        var response: Message
                        do { response = Wire.read(owner.inputStream) } while (response.type == Type.STATUS)
                        assertEquals("failures=$failures response=${response.json()}", Type.STREAM_READY, response.type)
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        for ((pts, bytes) in listOf(1_000_000L to 3840, 1_020_000L to 3840,
                            1_200_000L to 3840, 1_220_000L to 23040)) {
                            Wire.write(media.audio.outputStream,
                                Message(Type.AUDIO_PACKET, session = 216, track = 2, generation = 1,
                                    ptsUs = pts, payload = ByteArray(bytes)))
                        }
                        assertTrue(offered.await(2, TimeUnit.SECONDS))
                        assertTrue(failures.toString(), failures.isEmpty())
                        Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 216,
                            track = 2, generation = 1, ptsUs = 1_340_000, payload = ByteArray(48000)))
                        var final: ByteArray? = null
                        do {
                            response = Wire.read(owner.inputStream)
                            if (response.type == Type.STATUS && SessionTelemetryProtocol.parse(response.payload).final)
                                final = response.payload
                        } while (response.type == Type.STATUS)
                        assertEquals(Type.ERROR, response.type)
                        assertEquals("PROTOCOL", response.json().getString("code"))
                        assertTrue(response.json().getString("message").contains("120 ms budget"))
                        assertEquals("Oversize RAW packet must not enter the queue", 4, arrivals.get())
                        assertNotNull("terminal=${response.json()} failures=$failures", final)
                        val payload = checkNotNull(final)
                        val batch = SessionTelemetryProtocol.parse(payload, "receiver")
                        val history = TelemetryHistory(true)
                        history.accept(TelemetryHistory.Endpoint.RECEIVER, payload, 1)
                        history.terminal(TelemetryHistory.Endpoint.RECEIVER, batch.sequence, true, 1)
                        val report = StrictJson.decode(TelemetryReport.encode(checkNotNull(history.finish(1))))
                        assertTrue(TelemetryReport.validate(report))
                        val stored = report.getJSONObject("receiver").getJSONArray("blocks")
                            .getJSONArray(0).getJSONObject(1).toString().toByteArray()
                        val input = SessionTelemetryProtocol.parse(stored, "receiver").events.single {
                            it.kind == CausalEvidence.KIND && it.stage == CausalEvidence.Stage.INPUT.ordinal &&
                                it.value == 1L
                        }
                        assertEquals(120_000L, input.detail[4])
                        assertTrue(input.detail[5] > 0)
                        assertEquals(180_000L, input.detail[6])
                        assertEquals(1L, input.detail[9])
                        assertEquals(4L, input.detail[10])
                        assertEquals(1_220_000L, input.detail[12])
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 15_000) fun releaseFaultsStillCloseLeaseAndClearOwnership() {
        fatalReleaseHardening(fault = true)
    }

    @Test(timeout = 15_000) fun lateResourceFailureVetoesAvailabilityButNotOwnershipRelease() {
        fatalReleaseHardening(fault = false)
    }

    private fun fatalReleaseHardening(fault: Boolean) {
        val playerClosing = CountDownLatch(1)
        val releasePlayer = CountDownLatch(1)
        val controlEnding = CountDownLatch(1)
        val releaseControl = CountDownLatch(1)
        val leaseClosed = CountDownLatch(1)
        val releaseException = AtomicReference<Throwable>()
        val controlThread = AtomicReference<Thread>()
        val leaseCloses = AtomicInteger()
        val available = AtomicInteger()
        val admitted = AtomicBoolean()
        val status = AtomicReference<String>()
        val cleanupLog = AtomicReference<String>()
        val cleanupLogDelivered = CountDownLatch(1)
        val connectionRef = AtomicReference<Any>()
        val player = mockVideoPlayer()
        Mockito.doAnswer {
            playerClosing.countDown()
            check(releasePlayer.await(5, TimeUnit.SECONDS))
            null
        }.`when`(player).close()
        val access = object : DiagnosticSessionAccess {
            override fun admitted(session: Long, requested: Boolean, ownerActive: () -> Boolean, report: (String) -> Unit) {}
            override fun revoked(session: Long) {}
            override fun ended(session: Long) {
                if (fault) {
                    val thread = Thread.currentThread()
                    controlThread.set(thread)
                    thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                        releaseException.set(error)
                    }
                }
                controlEnding.countDown()
                check(releaseControl.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            ReceiverServer.forProtocolTests("Receiver",
                acquireSession = {
                    AutoCloseable {
                        leaseCloses.incrementAndGet()
                        val connection = checkNotNull(connectionRef.get())
                        if (fault) {
                            connection.javaClass.getDeclaredMethod("finishFatalCleanup",
                                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                                Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                                .invoke(connection, true, false, false)
                            leaseClosed.countDown()
                            throw IllegalStateException("lease failed")
                        } else {
                            (connection.javaClass.getDeclaredField("resourceRetirementFailed")
                                .apply { isAccessible = true }.get(connection) as AtomicBoolean).set(true)
                            leaseClosed.countDown()
                        }
                    }
                },
                onStatus = { title, detail ->
                    if (title == "Session cleanup failed") {
                        status.set(detail)
                        if (fault) throw IllegalStateException("notification failed")
                    }
                },
                onScreenEvent = {
                    if (admitted.get() && it == ReceiverScreenEvent.CleanupFinished) available.incrementAndGet()
                },
                onDiscoveryDiagnostic = {
                    if (it.startsWith("event=SESSION_CLEANUP_FAILED")) {
                        cleanupLog.set(it)
                        cleanupLogDelivered.countDown()
                    }
                },
                diagnosticSessionAccess = access,
                videoFactory = { _, _, _, _ -> player }).use { server ->
                try {
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 214, telemetry = true)).use { media ->
                        admitted.set(true)
                        configure(media.video, 214)
                        var message: Message
                        do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                        assertEquals(Type.STREAM_READY, message.type)
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        connectionRef.set(connection)
                        fun field(name: String) = connection.javaClass.getDeclaredField(name).apply { isAccessible = true }
                        Wire.write(media.video.outputStream, videoConfig(214).copy(generation = 2,
                            payload = videoConfig(214).json().put("codec", "invalid").toString().toByteArray()))
                        assertTrue(playerClosing.await(3, TimeUnit.SECONDS))
                        val workerFinished = CountDownLatch(1)
                        (field("recoveryExecutor").get(connection) as ExecutorService).execute { workerFinished.countDown() }
                        owner.shutdownOutput()
                        assertTrue(controlEnding.await(3, TimeUnit.SECONDS))
                        releasePlayer.countDown()
                        assertTrue(workerFinished.await(4, TimeUnit.SECONDS))
                        assertEquals("RETIRED", (field("fatalWork").get(connection) as AtomicReference<*>).get().toString())
                        assertFalse((field("resourceRetirementFailed").get(connection) as AtomicBoolean).get())
                        if (fault) {
                            val oldTelemetry = field("telemetry").get(connection) as ReceiverTelemetrySession
                            TelemetryRegistry.end("receiver", oldTelemetry)
                            val failingTelemetry = Mockito.mock(ReceiverTelemetrySession::class.java) { invocation ->
                                if (invocation.method.name == "requestFinal") throw IllegalStateException("telemetry failed")
                                Mockito.RETURNS_DEFAULTS.answer(invocation)
                            }
                            field("telemetry").set(connection, failingTelemetry)
                            TelemetryRegistry.beginReceiver(214, failingTelemetry)
                            assertTrue(TelemetryRegistry.has("receiver", 214))
                        }
                        val finish = connection.javaClass.getDeclaredMethod("finishFatalCleanup",
                            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                        releaseControl.countDown()
                        assertTrue(leaseClosed.await(3, TimeUnit.SECONDS))
                        if (fault) {
                            synchronized(checkNotNull(field("retirementLock").get(connection))) { }
                            assertEquals("telemetry failed", status.get())
                            assertTrue(cleanupLogDelivered.await(3, TimeUnit.SECONDS))
                            val log = checkNotNull(cleanupLog.get())
                            assertTrue(log.contains("telemetry failed"))
                            assertTrue(log.contains("lease failed"))
                            assertTrue(log.contains("notification failed"))
                        }
                        synchronized(checkNotNull(field("retirementLock").get(connection))) { }
                        assertEquals(1, leaseCloses.get())
                        assertNull(field("sessionLease").get(connection))
                        assertFalse(server.busyForUpdate)
                        assertFalse(TelemetryRegistry.has("receiver", 214))
                        assertEquals(0, available.get())
                        assertTrue(field("ownershipReleased").getBoolean(connection))
                        finish.invoke(connection, true, false, false)
                        assertEquals(1, leaseCloses.get())
                    }
                }
                } finally {
                    releasePlayer.countDown()
                    releaseControl.countDown()
                }
            }
            if (fault) {
                val thread = checkNotNull(controlThread.get())
                thread.join(3_000)
                assertFalse(thread.isAlive)
                assertNull("Routine release exceptions must not escape", releaseException.get())
            }
        } finally {
            releasePlayer.countDown()
            releaseControl.countDown()
        }
    }

    @Test(timeout = 15_000) fun fatalRetirementWaitsForControlCleanupBeforeReleasingOwnership() {
        fatalOwnershipAccounting(writerFails = false, duplicateCompletion = false)
    }

    @Test(timeout = 15_000) fun fatalRetirementSurvivesLaterTerminalWriterFailureWithoutHealthyAvailability() {
        fatalOwnershipAccounting(writerFails = true, duplicateCompletion = false)
    }

    @Test(timeout = 15_000) fun duplicateFatalCompletionReleasesAndNotifiesAtMostOnce() {
        fatalOwnershipAccounting(writerFails = false, duplicateCompletion = true)
    }

    private fun fatalOwnershipAccounting(writerFails: Boolean, duplicateCompletion: Boolean) {
        val playerClosing = CountDownLatch(1)
        val releasePlayer = CountDownLatch(1)
        val controlEnding = CountDownLatch(1)
        val releaseControl = CountDownLatch(1)
        val leaseClosed = CountDownLatch(1)
        val leases = AtomicInteger()
        val available = AtomicInteger()
        val availableSignal = CountDownLatch(1)
        val admitted = AtomicBoolean()
        val player = mockVideoPlayer()
        Mockito.doAnswer {
            playerClosing.countDown()
            check(releasePlayer.await(5, TimeUnit.SECONDS))
            null
        }.`when`(player).close()
        val access = object : DiagnosticSessionAccess {
            override fun admitted(session: Long, requested: Boolean, ownerActive: () -> Boolean, report: (String) -> Unit) {}
            override fun revoked(session: Long) {}
            override fun ended(session: Long) {
                controlEnding.countDown()
                check(releaseControl.await(5, TimeUnit.SECONDS))
            }
        }
        try {
            ReceiverServer.forProtocolTests("Receiver",
                acquireSession = { AutoCloseable { leases.incrementAndGet(); leaseClosed.countDown() } },
                onScreenEvent = {
                    if (admitted.get() && it == ReceiverScreenEvent.CleanupFinished) {
                        available.incrementAndGet()
                        availableSignal.countDown()
                    }
                },
                diagnosticSessionAccess = access,
                videoFactory = { _, _, _, _ -> player }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 212, telemetry = true)).use { media ->
                        admitted.set(true)
                        configure(media.video, 212)
                        var message: Message
                        do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                        assertEquals(Type.STREAM_READY, message.type)
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        fun field(name: String) = connection.javaClass.getDeclaredField(name).apply { isAccessible = true }
                        Wire.write(media.video.outputStream, videoConfig(212).copy(generation = 2,
                            payload = videoConfig(212).json().put("codec", "invalid").toString().toByteArray()))
                        assertTrue(playerClosing.await(3, TimeUnit.SECONDS))
                        val workerFinished = CountDownLatch(1)
                        (field("recoveryExecutor").get(connection) as ExecutorService).execute { workerFinished.countDown() }
                        owner.shutdownOutput()
                        assertTrue(controlEnding.await(3, TimeUnit.SECONDS))
                        if (writerFails) (field("writer").get(connection) as AutoCloseable).close()
                        releasePlayer.countDown()
                        assertTrue(workerFinished.await(4, TimeUnit.SECONDS))
                        val fatalWork = field("fatalWork").get(connection) as AtomicReference<*>
                        assertEquals("RETIRED", fatalWork.get().toString())
                        assertEquals(writerFails, field("retirementFailed").getBoolean(connection))
                        val finish = connection.javaClass.getDeclaredMethod("finishFatalCleanup",
                            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                        if (duplicateCompletion) finish.invoke(connection, false, true, false)
                        assertEquals("RETIRED", fatalWork.get().toString())
                        assertTrue(server.busyForUpdate)
                        assertEquals(0, leases.get())
                        control(server).use { peer ->
                            assertEquals("BUSY", negotiate(peer, 213, expected = Type.REJECT).json().getString("code"))
                        }
                        releaseControl.countDown()
                        assertTrue(leaseClosed.await(3, TimeUnit.SECONDS))
                        synchronized(checkNotNull(field("retirementLock").get(connection))) { }
                        assertFalse(server.busyForUpdate)
                        if (!writerFails) assertTrue(availableSignal.await(3, TimeUnit.SECONDS))
                        if (duplicateCompletion) {
                            finish.invoke(connection, false, true, false)
                            finish.invoke(connection, true, false, false)
                        }
                        assertEquals(1, leases.get())
                        assertEquals(if (writerFails) 0 else 1, available.get())
                        assertEquals("RETIRED", fatalWork.get().toString())
                    }
                }
            }
        } finally {
            releasePlayer.countDown()
            releaseControl.countDown()
        }
    }

    @Test(timeout = 15_000) fun localStopFinalIncludesQueuedReadyCancellationBeforeTerminal() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readyQueued = CountDownLatch(1)
        val session = 209L
        val player = mockVideoPlayer()
        try {
            ReceiverServer.forProtocolTests("Receiver",
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                videoFactory = { _, _, _, _ -> player },
                controlQueuedForTests = { if (it.type == Type.STREAM_READY) readyQueued.countDown() },
                v4ControlWriteForTests = { socket, message ->
                    if (message.type == Type.PONG) {
                        writing.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    Wire.write(socket.outputStream, message)
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, session, telemetry = true)).use { media ->
                        send(owner, Type.PING, JSONObject().put("nonce", 1), session)
                        assertTrue(writing.await(3, TimeUnit.SECONDS))
                        media.write(videoConfig(session))
                        assertTrue(readyQueued.await(3, TimeUnit.SECONDS))
                        server.disconnect("receiver stop")
                        release.countDown()
                        assertEquals(Type.PONG, Wire.read(owner.inputStream).type)
                        val rows = mutableListOf<dev.redrain.cast.diagnostics.TelemetryRow>()
                        var batch: dev.redrain.cast.diagnostics.SessionTelemetryProtocol.Batch
                        do {
                            val status = V4Fixtures.readControl(owner)
                            assertEquals(Type.STATUS, status.type)
                            batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(status.payload, "receiver")
                            rows.addAll(batch.events)
                        } while (!batch.final)
                        assertTrue(batch.events.any { it.stage == IncidentEvidence.Stage.READY_CANCELLED.ordinal })
                        val ready = rows.filter {
                            it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND &&
                                it.stage in setOf(IncidentEvidence.Stage.READY_ENQUEUED.ordinal,
                                    IncidentEvidence.Stage.READY_CANCELLED.ordinal,
                                    IncidentEvidence.Stage.READY_WRITING.ordinal,
                                    IncidentEvidence.Stage.READY_WRITTEN.ordinal)
                        }
                        assertEquals(listOf(IncidentEvidence.Stage.READY_ENQUEUED.ordinal,
                            IncidentEvidence.Stage.READY_CANCELLED.ordinal), ready.map { it.stage })
                        assertTrue(ready.all { it.track == 1 && it.generation == 1 })
                        assertTrue(ready[1].atNs >= ready[0].atNs)
                        val terminal = Wire.read(owner.inputStream)
                        assertEquals(Type.STOP, terminal.type)
                        assertEquals(batch.sequence.toString(), terminal.json().getString("finalSeq"))
                        assertTrue(terminal.json().getBoolean("cleanupSucceeded"))
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 15_000) fun admittedControlFatalFailedPauseKeepsNativeLeaseQuarantinedAfterDestruction() {
        val leaseClosed = CountDownLatch(1)
        val audioPlayer = AtomicReference<AudioPlayer>()
        val output = Mockito.mock(AudioOutput::class.java)
        Mockito.`when`(output.timing()).thenReturn(
            AudioOutputTiming(48000, 6240, 0, 0, 0, 0, AudioClockSource.TIMESTAMP))
        Mockito.doThrow(IllegalStateException("pause failed")).`when`(output).pause()
        ReceiverServer.forProtocolTests("Receiver",
            acquireSession = { AutoCloseable { leaseClosed.countDown() } },
            videoFactory = { _, _, _, _ -> mockVideoPlayer() },
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { output }).also { audioPlayer.set(it) }
            }
        ).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 201, telemetry = true, audio = true)).use { media ->
                    configure(media.video, 201)
                    var message: Message
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.STREAM_READY, message.type)
                    media.write(Message.json(Type.STREAM_CONFIG,
                        JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                            .put("sampleFormat", "s16le").put("csd", JSONArray()), 201, 2, 1))
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.STREAM_READY, message.type)
                    send(owner, Type.ERROR, JSONObject().put("code", "AUDIO_FAILED")
                        .put("message", "sender failure").put("fatal", true), 201)
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.ERROR, message.type)
                    assertFalse(message.json().getBoolean("cleanupSucceeded"))
                    assertTrue(server.busyForUpdate)
                    assertEquals(1L, leaseClosed.count)
                    val thread = TrackWorker::class.java.getDeclaredField("thread")
                        .apply { isAccessible = true }.get(audioPlayer.get()) as Thread
                    assertFalse("Native output must close only after its worker has joined", thread.isAlive)
                    Mockito.verify(output, Mockito.times(1)).close()
                    control(server).use { peer ->
                        assertEquals("BUSY", negotiate(peer, 202, expected = Type.REJECT).json().getString("code"))
                    }
                }
            }
        }
        assertEquals(1L, leaseClosed.count)
        val quarantined = checkNotNull(nativeAttemptSlots()[1].get())
        assertTrue(quarantined.settled())
        assertNotNull(quarantined.cleanupFailure())
    }

    @Test(timeout = 18_000) fun halfClosedControlWaitsForFatalDeadlineWhileRetirementIsBlocked() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val leaseClosed = CountDownLatch(1)
        val player = mockVideoPlayer()
        Mockito.doAnswer {
            entered.countDown()
            check(release.await(12, TimeUnit.SECONDS))
            null
        }.`when`(player).close()
        try {
            ReceiverServer.forProtocolTests("Receiver",
                acquireSession = { AutoCloseable { leaseClosed.countDown() } },
                videoFactory = { _, _, _, _ -> player }).use { server ->
                server.start()
                control(server).use { owner ->
                    owner.soTimeout = 10_000
                    MediaSockets.attach(server, negotiate(owner, 203, telemetry = true)).use { media ->
                        configure(media.video, 203)
                        var message: Message
                        do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                        assertEquals(Type.STREAM_READY, message.type)
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        Wire.write(media.video.outputStream, videoConfig(203).copy(generation = 2,
                            payload = videoConfig(203).json().put("codec", "invalid").toString().toByteArray()))
                        assertTrue(entered.await(3, TimeUnit.SECONDS))
                        owner.shutdownOutput()
                        val finished = connection.javaClass.getDeclaredField("controlCleanupFinished")
                            .apply { isAccessible = true }.get(connection) as CountDownLatch
                        assertTrue(finished.await(3, TimeUnit.SECONDS))
                        do {
                            message = Wire.read(owner.inputStream)
                            if (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry") {
                                assertFalse(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(message.payload, "receiver").final)
                            }
                        } while (message.type != Type.ERROR)
                        assertFalse(message.json().getBoolean("cleanupSucceeded"))
                        assertTrue(message.json().isNull("finalSeq"))
                        assertEquals("UNAVAILABLE", message.json().getString("finalSkipReason"))
                        assertTrue(server.busyForUpdate)
                        assertEquals(1L, leaseClosed.count)
                        release.countDown()
                        assertTrue(leaseClosed.await(4, TimeUnit.SECONDS))
                    }
                }
            }
        } finally { release.countDown() }
    }

    @Test(timeout = 20_000) fun recoveryRetirementFailureQuarantinesNativeLeaseButConstructionFailureReleasesIt() {
        for (retirementFails in listOf(true, false)) withIsolatedNativeAttempts {
            val leaseClosed = CountDownLatch(1)
            val constructions = AtomicInteger()
            val player = mockVideoPlayer()
            if (retirementFails) Mockito.doThrow(IllegalStateException("detached close failed"))
                .`when`(player).close()
            ReceiverServer.forProtocolTests("Receiver",
                acquireSession = { AutoCloseable { leaseClosed.countDown() } },
                videoFactory = { _, _, _, generation ->
                    constructions.incrementAndGet()
                    if (generation == 2L) throw IllegalStateException("construction failed")
                    player
                }).use { server ->
                server.start()
                control(server).use { owner ->
                    owner.soTimeout = 8_000
                    MediaSockets.attach(server, negotiate(owner, 204, telemetry = true, recovery = true)).use { media ->
                        configure(media.video, 204)
                        var message: Message
                        do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                        assertEquals(Type.STREAM_READY, message.type)
                        val slot = nativeAttemptSlots()[0]
                        val attempt = checkNotNull(slot.get())
                        Wire.write(media.video.outputStream, videoConfig(204).copy(generation = 2))
                        if (retirementFails) {
                            assertClosed(media.video)
                            attempt.await(TimeUnit.SECONDS.toNanos(2))
                            assertTrue(attempt.settled())
                            assertNotNull(attempt.cleanupFailure())
                            assertSame(attempt, slot.get())
                            assertEquals("Failed cleanup must not reconstruct native output", 1, constructions.get())
                            ping(owner, 204)
                            assertTrue(server.busyForUpdate)
                            assertEquals(1L, leaseClosed.count)
                            control(server).use { peer ->
                                assertEquals("BUSY", negotiate(peer, 205, expected = Type.REJECT).json().getString("code"))
                            }
                            send(owner, Type.STOP, JSONObject().put("reason", "failed lane"), 204)
                            do { message = V4Fixtures.readControl(owner) } while (message.type == Type.STATUS)
                            assertEquals(Type.SESSION_END, message.type)
                            assertFalse(message.json().getBoolean("cleanupSucceeded"))
                            assertTrue(server.busyForUpdate)
                            assertEquals(1L, leaseClosed.count)
                        } else {
                            do { message = V4Fixtures.readControl(owner) } while (message.type == Type.STATUS)
                            assertEquals(Type.ERROR, message.type)
                            assertTrue(message.json().getBoolean("cleanupSucceeded"))
                            assertEquals(2, constructions.get())
                            assertTrue(leaseClosed.await(3, TimeUnit.SECONDS))
                        }
                    }
                }
            }
            if (retirementFails) {
                assertEquals(1L, leaseClosed.count)
                val quarantined = checkNotNull(nativeAttemptSlots()[0].get())
                assertTrue(quarantined.settled())
                assertNotNull(quarantined.cleanupFailure())
                val events = java.util.concurrent.CopyOnWriteArrayList<org.screencopy.receiver.ui.ReceiverScreenEvent>()
                val roleAttempts = AtomicInteger()
                ReceiverServer.forProtocolTests("Replacement", acquireSession = {
                    roleAttempts.incrementAndGet()
                    null
                },
                    onScreenEvent = { events.add(it) }).use { replacement ->
                    replacement.start()
                    assertEquals("busy", StrictJson.decode(replacement.advertisement()).string("state"))
                    assertTrue(events.contains(org.screencopy.receiver.ui.ReceiverScreenEvent.AdmissionBlocked))
                    replacement.javaClass.getDeclaredMethod("publishListener").apply { isAccessible = true }.invoke(replacement)
                    assertFalse(events.contains(org.screencopy.receiver.ui.ReceiverScreenEvent.CleanupFinished))
                    control(replacement).use { peer ->
                        assertEquals("BUSY", negotiate(peer, 205, expected = Type.REJECT).json().getString("code"))
                    }
                    assertEquals(0, roleAttempts.get())
                }
            } else {
                assertTrue(leaseClosed.await(2, TimeUnit.SECONDS))
                assertNull(nativeAttemptSlots()[0].get())
            }
            Mockito.verify(player, Mockito.times(1)).close()
        }
    }

    @Test(timeout = 25_000) fun stopRacingRealRecoveryJoinFailureKeepsNativeLeaseQuarantined() {
        for (receiverInitiated in listOf(false, true)) withIsolatedNativeAttempts {
            val workerEntered = CountDownLatch(1)
            val workerRelease = CompletableFuture<Unit>()
            val recoveryCloseStarted = CountDownLatch(1)
            val stopHaltedVideo = CountDownLatch(1)
            val leaseClosed = CountDownLatch(1)
            val player = AtomicReference<AudioPlayer>()
            val output = Mockito.mock(AudioOutput::class.java)
            Mockito.doAnswer { recoveryCloseStarted.countDown(); null }.`when`(output).pause()
            val video = mockVideoPlayer()
            Mockito.doAnswer { stopHaltedVideo.countDown(); null }.`when`(video).halt()
            try {
                ReceiverServer.forProtocolTests("Receiver",
                    acquireSession = { AutoCloseable { leaseClosed.countDown() } },
                    videoFactory = { _, _, _, _ -> video },
                    audioFactory = { format, clock, failed ->
                        AudioPlayer(format, clock, failed, { output },
                            resamplerFactory = { _, channels -> IdentityPcmResampler(channels) },
                            threadCpuNs = { 0 }, prepareThread = {
                                workerEntered.countDown()
                                workerRelease.join()
                            }).also { player.set(it) }
                    }).use { server ->
                    server.start()
                    control(server).use { owner ->
                        owner.soTimeout = 8_000
                        MediaSockets.attach(server, negotiate(owner, 206, telemetry = true, recovery = true, audio = true)).use { media ->
                            configure(media.video, 206)
                            var message: Message
                            do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                            assertEquals(Type.STREAM_READY, message.type)
                            val audioConfig = Message.json(Type.STREAM_CONFIG,
                                JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                    .put("sampleFormat", "s16le").put("csd", JSONArray()), 206, 2, 1)
                            media.write(audioConfig)
                            do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                            assertEquals(Type.STREAM_READY, message.type)
                            assertTrue(workerEntered.await(2, TimeUnit.SECONDS))
                            media.configure(audioConfig.copy(generation = 2,
                                payload = audioConfig.json().put("recoveryPtsUs", "0").toString().toByteArray()))
                            assertTrue(recoveryCloseStarted.await(2, TimeUnit.SECONDS))
                            val stop = if (receiverInitiated)
                                CompletableFuture.runAsync { server.disconnect("receiver stop") }
                            else {
                                send(owner, Type.STOP, JSONObject().put("reason", "sender stop"), 206)
                                null
                            }
                            assertTrue(stopHaltedVideo.await(2, TimeUnit.SECONDS))
                            do {
                                message = Wire.read(owner.inputStream)
                                if (message.type == Type.PING)
                                    send(owner, Type.PONG, JSONObject().put("nonce", message.json().getInt("nonce")), 206)
                            } while (message.type == Type.STATUS || message.type == Type.PING)
                            assertEquals(if (receiverInitiated) Type.STOP else Type.SESSION_END, message.type)
                            assertFalse(message.json().getBoolean("cleanupSucceeded"))
                            stop?.get(3, TimeUnit.SECONDS)
                            val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                                .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                            if (receiverInitiated)
                                send(owner, Type.SESSION_END, JSONObject().put("reason", "receiver stop"), 206)
                            val finished = connection.javaClass.getDeclaredField("controlCleanupFinished")
                                .apply { isAccessible = true }.get(connection) as CountDownLatch
                            assertTrue(finished.await(3, TimeUnit.SECONDS))
                            assertTrue(server.busyForUpdate)
                            assertEquals(1L, leaseClosed.count)
                            control(server).use { peer ->
                                assertEquals("BUSY", negotiate(peer, 207, expected = Type.REJECT).json().getString("code"))
                            }
                        }
                    }
                }
                assertEquals(1L, leaseClosed.count)
                assertNativeQuarantined(2)
            } finally {
                workerRelease.complete(Unit)
                player.get()?.close()
            }
        }
    }

    @Test(timeout = 15_000) fun ordinaryStopInstalledPlayerCloseFailureKeepsNativeLeaseQuarantined() {
        val leaseClosed = CountDownLatch(1)
        val player = mockVideoPlayer()
        Mockito.doThrow(IllegalStateException("close failed")).`when`(player).close()
        ReceiverServer.forProtocolTests("Receiver",
            acquireSession = { AutoCloseable { leaseClosed.countDown() } },
            videoFactory = { _, _, _, _ -> player }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 208, telemetry = true)).use { media ->
                    configure(media.video, 208)
                    var message: Message
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.STREAM_READY, message.type)
                    send(owner, Type.STOP, JSONObject().put("reason", "sender stop"), 208)
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.SESSION_END, message.type)
                    assertFalse(message.json().getBoolean("cleanupSucceeded"))
                    assertEquals(-1, owner.inputStream.read())
                    assertTrue(server.busyForUpdate)
                    assertEquals(1L, leaseClosed.count)
                    control(server).use { peer ->
                        assertEquals("BUSY", negotiate(peer, 209, expected = Type.REJECT).json().getString("code"))
                    }
                }
            }
        }
        assertEquals(1L, leaseClosed.count)
        assertNativeQuarantined(1)
    }

    @Test(timeout = 10_000) fun nonTelemetryReceiverStopKeepsWireBehaviorButFencesFailedClose() {
        val leaseClosed = CountDownLatch(1)
        val stopWritten = CountDownLatch(1)
        val player = mockVideoPlayer()
        Mockito.doAnswer {
            check(stopWritten.await(3, TimeUnit.SECONDS))
            throw IllegalStateException("close failed")
        }.`when`(player).close()
        ReceiverServer.forProtocolTests("Receiver",
            acquireSession = { AutoCloseable { leaseClosed.countDown() } },
            videoFactory = { _, _, _, _ -> player },
            v4ControlWriteForTests = { socket, message ->
                Wire.write(socket.outputStream, message)
                if (message.type == Type.STOP) stopWritten.countDown()
            }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 210, recovery = true)).use { media ->
                    configure(media.video, 210)
                    var message: Message
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.STREAM_READY, message.type)
                    server.disconnect("receiver stop")
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.STOP, message.type)
                    assertFalse(message.json().has("cleanupSucceeded"))
                    send(owner, Type.SESSION_END, JSONObject().put("reason", "receiver stop"), 210)
                    assertEquals(-1, owner.inputStream.read())
                    assertTrue(server.busyForUpdate)
                    assertEquals(1L, leaseClosed.count)
                    control(server).use { peer ->
                        assertEquals("BUSY", negotiate(peer, 211, expected = Type.REJECT).json().getString("code"))
                    }
                }
            }
        }
        assertEquals(1L, leaseClosed.count)
        assertNativeQuarantined(1)
    }

    @Test(timeout = 25_000) fun fatalBlockedAudioPauseRetainsOwnershipUntilUninterruptibleRetirementFinishes() {
        val pauseEntered = CountDownLatch(1)
        val pauseRelease = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val worker = AtomicReference<Thread>()
        val leaseClosed = CountDownLatch(1)
        val available = CountDownLatch(1)
        val admitted = AtomicBoolean()
        val output = Mockito.mock(AudioOutput::class.java)
        Mockito.`when`(output.timing()).thenReturn(
            AudioOutputTiming(48000, 6240, 0, 0, 0, 0, AudioClockSource.TIMESTAMP))
        Mockito.doAnswer {
            worker.set(Thread.currentThread())
            pauseEntered.countDown()
            while (true) {
                try {
                    pauseRelease.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
            }
            null
        }.`when`(output).pause()
        try {
            ReceiverServer.forProtocolTests("Receiver",
                acquireSession = { AutoCloseable { leaseClosed.countDown() } },
                onScreenEvent = { if (admitted.get() && it == ReceiverScreenEvent.CleanupFinished) available.countDown() },
                videoFactory = { _, _, _, _ -> mockVideoPlayer() },
                audioFactory = { format, clock, failed -> testAudioPlayer(format, clock, failed, { output }) }
            ).use { server ->
                server.start()
                control(server).use { owner ->
                    owner.soTimeout = 12_000
                    MediaSockets.attach(server, negotiate(owner, 77, telemetry = true, audio = true)).use { media ->
                        admitted.set(true)
                        fun ready() {
                            var message: Message
                            do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                            assertEquals(Type.STREAM_READY, message.type)
                        }
                        configure(media.video, 77)
                        ready()
                        media.write(Message.json(Type.STREAM_CONFIG,
                            JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                .put("sampleFormat", "s16le").put("csd", JSONArray()), 77, 2, 1))
                        ready()
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        Wire.write(media.video.outputStream, videoConfig(77).copy(generation = 2,
                            payload = videoConfig(77).json().put("codec", "invalid").toString().toByteArray()))
                        assertTrue(pauseEntered.await(3, TimeUnit.SECONDS))
                        checkNotNull(worker.get()).interrupt()
                        assertTrue(interrupted.await(3, TimeUnit.SECONDS))
                        var message: Message
                        do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                        assertEquals(Type.ERROR, message.type)
                        assertEquals("UNSUPPORTED_CONFIG", message.json().getString("code"))
                        assertFalse(message.json().getBoolean("cleanupSucceeded"))
                        assertTrue(message.json().isNull("finalSeq"))
                        assertEquals("UNAVAILABLE", message.json().getString("finalSkipReason"))
                        val controlFinished = connection.javaClass.getDeclaredField("controlCleanupFinished")
                            .apply { isAccessible = true }.get(connection) as CountDownLatch
                        assertTrue(controlFinished.await(5, TimeUnit.SECONDS))
                        assertTrue(server.busyForUpdate)
                        assertEquals("busy", StrictJson.decode(server.advertisement()).string("state"))
                        assertEquals(1L, leaseClosed.count)
                        Mockito.verify(output, Mockito.never()).close()
                        control(server).use { peer ->
                            val rejected = negotiate(peer, 78, expected = Type.REJECT)
                            assertEquals("BUSY", rejected.json().getString("code"))
                        }
                        pauseRelease.countDown()
                        assertTrue("native audio attempt=${nativeAttemptSlots()[1].get()?.let {
                            "settled=${it.settled()} failure=${it.cleanupFailure()}"
                        }}", leaseClosed.await(5, TimeUnit.SECONDS))
                        assertTrue(available.await(5, TimeUnit.SECONDS))
                        assertFalse(server.busyForUpdate)
                        Mockito.verify(output, Mockito.times(1)).pause()
                        Mockito.verify(output, Mockito.times(1)).close()
                        control(server).use { successor ->
                            negotiate(successor, 79)
                            stop(successor, 79)
                        }
                    }
                }
            }
        } finally { pauseRelease.countDown() }
    }

    @Test(timeout = 15_000) fun failedFatalResourceRetirementStaysQuarantinedAfterReceiverDestroyed() {
        val leaseClosed = CountDownLatch(1)
        val player = mockVideoPlayer()
        Mockito.doThrow(IllegalStateException("retirement failed")).`when`(player).close()
        ReceiverServer.forProtocolTests("Receiver",
            acquireSession = { AutoCloseable { leaseClosed.countDown() } },
            videoFactory = { _, _, _, _ -> player }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 80, telemetry = true)).use { media ->
                    configure(media.video, 80)
                    var ready: Message
                    do { ready = Wire.read(owner.inputStream) } while (ready.type == Type.STATUS)
                    assertEquals(Type.STREAM_READY, ready.type)
                    val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                        .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                    Wire.write(media.video.outputStream, videoConfig(80).copy(generation = 2,
                        payload = videoConfig(80).json().put("codec", "invalid").toString().toByteArray()))
                    var message: Message
                    do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                    assertEquals(Type.ERROR, message.type)
                    assertEquals("UNSUPPORTED_CONFIG", message.json().getString("code"))
                    assertFalse(message.json().getBoolean("cleanupSucceeded"))
                    val controlFinished = connection.javaClass.getDeclaredField("controlCleanupFinished")
                        .apply { isAccessible = true }.get(connection) as CountDownLatch
                    assertTrue(controlFinished.await(5, TimeUnit.SECONDS))
                    assertTrue(server.busyForUpdate)
                    assertEquals(1L, leaseClosed.count)
                    control(server).use { peer ->
                        assertEquals("BUSY", negotiate(peer, 81, expected = Type.REJECT).json().getString("code"))
                    }
                }
            }
        }
        assertEquals(1L, leaseClosed.count)
        assertNativeQuarantined(1)
        Mockito.verify(player, Mockito.times(1)).close()
    }

    @Test(timeout = 15_000) fun fatalDeadlineAdmissionWinsBeforeCleanupClosesWriter() {
        val cleanupEntered = CountDownLatch(1)
        val cleanupRelease = CountDownLatch(1)
        val cleanupReturned = CountDownLatch(1)
        val player = mockVideoPlayer()
        Mockito.doAnswer {
            cleanupEntered.countDown()
            check(cleanupRelease.await(5, TimeUnit.SECONDS))
            cleanupReturned.countDown()
            null
        }.`when`(player).close()
        try {
            ReceiverServer.forProtocolTests("Receiver", videoFactory = { _, _, _, _ -> player }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 77, telemetry = true)).use { media ->
                        configure(media.video, 77)
                        assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        fun field(name: String) = connection.javaClass.getDeclaredField(name).apply { isAccessible = true }
                        val writer = checkNotNull(field("writer").get(connection))
                        Wire.write(media.video.outputStream, videoConfig(77).copy(generation = 2,
                            payload = videoConfig(77).json().put("codec", "invalid").toString().toByteArray()))
                        assertTrue(cleanupEntered.await(3, TimeUnit.SECONDS))
                        val recovery = field("recoveryExecutor").get(connection) as ExecutorService
                        val cleanupFinished = CountDownLatch(1)
                        recovery.execute { cleanupFinished.countDown() }
                        val complete = connection.javaClass.getDeclaredMethod("completeFatalRetirement",
                            Boolean::class.javaPrimitiveType,
                            dev.redrain.cast.diagnostics.ReceiverTelemetrySession.FinalSkipReason::class.java)
                            .apply { isAccessible = true }
                        val claimed = field("fatalTerminalClaimed").get(connection) as AtomicBoolean
                        val accepting = writer.javaClass.getDeclaredField("accepting").apply { isAccessible = true }
                            .get(writer) as AtomicBoolean
                        val winner: java.util.concurrent.CompletableFuture<Void>
                        synchronized(writer) {
                            winner = java.util.concurrent.CompletableFuture.runAsync {
                                complete.invoke(connection, false,
                                    dev.redrain.cast.diagnostics.ReceiverTelemetrySession.FinalSkipReason.UNAVAILABLE)
                            }
                            await { claimed.get() }
                            cleanupRelease.countDown()
                            assertTrue(cleanupReturned.await(2, TimeUnit.SECONDS))
                            assertFalse("Cleanup must not finish before terminal admission",
                                cleanupFinished.await(150, TimeUnit.MILLISECONDS))
                            assertTrue("Writer must remain accepting until admission", accepting.get())
                        }
                        winner.get(3, TimeUnit.SECONDS)
                        var message = Wire.read(owner.inputStream)
                        while (message.type == Type.STATUS) message = Wire.read(owner.inputStream)
                        assertEquals(Type.ERROR, message.type)
                        assertEquals("UNSUPPORTED_CONFIG", message.json().getString("code"))
                        assertFalse(message.json().getBoolean("cleanupSucceeded"))
                        assertTrue(message.json().isNull("finalSeq"))
                        assertEquals("UNAVAILABLE", message.json().getString("finalSkipReason"))
                        assertClosed(owner)
                    }
                }
            }
        } finally { cleanupRelease.countDown() }
    }

    @Test(timeout = 15_000) fun receiverRecoveryDeadlineSendsFinalBeforeTimeoutError() {
        val time = java.util.concurrent.atomic.AtomicLong(1_000)
        val stalled = AtomicBoolean()
        ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = time::get,
            videoFactoryWithQueueLimit = { format, clock, failed, generation, span ->
                val rendering = RenderingDecoder(AtomicInteger())
                val decoder = object : VideoDecoder by rendering {
                    override fun dequeueInput() = if (stalled.get()) -1 else rendering.dequeueInput()
                }
                VideoPlayer(format, clock, failed, decoder, generation, videoQueueSpanUs = span)
            }).use { server ->
            server.start()
            control(server).use { owner ->
                MediaSockets.attach(server, negotiate(owner, 78, telemetry = true, recovery = true,
                    videoQueueLimitMs = 250)).use { media ->
                    fun next(): Message {
                        var message: Message
                        do { message = V4Fixtures.readControl(owner) }
                        while (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry")
                        return message
                    }
                    configure(media.video, 78)
                    assertEquals(Type.STREAM_READY, next().type)
                    val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                        .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                    Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 78, 1, 1, 1_000_000, 1,
                        byteArrayOf(0, 0, 0, 1, 0x65)))
                    assertEquals(StreamRecoveryProtocol.KEY, next().json().getString("state"))
                    assertEquals(StreamRecoveryProtocol.COMPLETE, next().json().getString("state"))
                    val published = connection.javaClass.getDeclaredField("v4VideoProof")
                        .apply { isAccessible = true }.get(connection) as AtomicReference<*>
                    await { published.get() != null }
                    stalled.set(true)
                    repeat(12) { index ->
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 78, 1, 1,
                            1_033_333L + index * 33_333L, 0, byteArrayOf(0, 0, 0, 1, 0x41)))
                    }
                    val request = next()
                    assertEquals("stream-recovery-request", request.json().getString("state"))
                    val tick = connection.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }
                    time.set(10_999)
                    tick.invoke(connection)
                    assertFalse((connection.javaClass.getDeclaredField("stopping").apply { isAccessible = true }
                        .get(connection) as AtomicBoolean).get())
                    time.set(11_200)
                    tick.invoke(connection)
                    var final: dev.redrain.cast.diagnostics.SessionTelemetryProtocol.Batch? = null
                    var message: Message
                    do {
                        message = Wire.read(owner.inputStream)
                        if (message.type == Type.STATUS && message.json().optString("state") == "session-telemetry") {
                            val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(message.payload, "receiver")
                            if (batch.final) final = batch
                        }
                    } while (message.type != Type.ERROR)
                    assertEquals("TIMEOUT", message.json().getString("code"))
                    assertEquals("Video recovery exceeded its original ten-second deadline",
                        message.json().getString("message"))
                    assertTrue(message.json().getBoolean("cleanupSucceeded"))
                    assertEquals(checkNotNull(final).sequence.toString(), message.json().getString("finalSeq"))
                    assertClosed(owner)
                }
            }
        }
    }

    @Test(timeout = 15_000) fun failedAdmissionNotificationIsRetriedWithCorrectStage() {
        val notifications = AtomicInteger()
        val retried = CountDownLatch(1)
        val failureReported = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", onScreenEvent = {
            if (it == org.screencopy.receiver.ui.ReceiverScreenEvent.AdmissionBlocked) {
                if (notifications.incrementAndGet() == 1) throw IllegalStateException("fixture callback failure")
                retried.countDown()
            }
        }, onDiscoveryDiagnostic = {
            if (it.contains("event=DISCOVERY_MAINTENANCE_FAILED stage=ADMISSION")) failureReported.countDown()
        }).use { server ->
            server.start()
            val attempt = checkNotNull(ReceiverV4NativeAttempts.process.tryAcquire(1, AutoCloseable {}))
            try {
                assertTrue(retried.await(7, TimeUnit.SECONDS))
                assertTrue(failureReported.await(3, TimeUnit.SECONDS))
            } finally { attempt.finish {} }
        }
    }

    @Test(timeout = 40_000) fun blockedRecoveryRetirementAndConstructionPublishAndClearBegins() {
        for (track in 1..2) for (blockedPoint in listOf(DiagnosticPoint.RECOVERY_RETIRE, DiagnosticPoint.RECOVERY_CONSTRUCT)) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val enteredAt = java.util.concurrent.atomic.AtomicLong()
            val session = 70L + track * 2 + blockedPoint.ordinal
            val audioCreations = AtomicInteger()
            val screenEvents = java.util.concurrent.CopyOnWriteArrayList<org.screencopy.receiver.ui.ReceiverScreenEvent>()
            val maintenanceArmed = java.util.concurrent.atomic.AtomicBoolean()
            val maintenanceCompleted = CountDownLatch(1)
            try {
                ReceiverServer.forProtocolTests("Receiver", onScreenEvent = { screenEvents.add(it) },
                    discoveryMaintenanceForTests = {
                        if (maintenanceArmed.get()) maintenanceCompleted.countDown()
                    },
                    videoFactory = { _, _, _, generation ->
                    if (track == 1 && generation == 2L && blockedPoint == DiagnosticPoint.RECOVERY_CONSTRUCT) {
                        enteredAt.set(System.nanoTime())
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    mockVideoPlayer().also { player ->
                        if (track == 1 && generation == 1L && blockedPoint == DiagnosticPoint.RECOVERY_RETIRE)
                            Mockito.doAnswer {
                                enteredAt.set(System.nanoTime())
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                                null
                            }.`when`(player).close()
                    }
                }, audioFactory = { _, _, _ ->
                    val generation = audioCreations.incrementAndGet()
                    if (track == 2 && generation == 2 && blockedPoint == DiagnosticPoint.RECOVERY_CONSTRUCT) {
                        enteredAt.set(System.nanoTime())
                        entered.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    mockAudioPlayer().also { player ->
                        Mockito.`when`(player.decoderDescription).thenReturn("fixture")
                        if (track == 2 && generation == 1 && blockedPoint == DiagnosticPoint.RECOVERY_RETIRE)
                            Mockito.doAnswer {
                                enteredAt.set(System.nanoTime())
                                entered.countDown()
                                check(release.await(10, TimeUnit.SECONDS))
                                null
                            }.`when`(player).close()
                    }
                }).use { server ->
                    server.start()
                    control(server).use { owner ->
                        MediaSockets.attach(server, negotiate(owner, session, telemetry = true, recovery = true,
                            audio = track == 2)).use { media ->
                            configure(media.video, session)
                            fun ready(): Message {
                                var message: Message
                                do { message = Wire.read(owner.inputStream) } while (message.type == Type.STATUS)
                                assertEquals("track=$track point=$blockedPoint response=${message.json()}",
                                    Type.STREAM_READY, message.type)
                                return message
                            }
                            fun observeBlockedOperation(): dev.redrain.cast.diagnostics.TelemetryRow {
                                assertTrue(entered.await(3, TimeUnit.SECONDS))
                                if (blockedPoint == DiagnosticPoint.RECOVERY_RETIRE) {
                                    assertFalse("Active track recovery must not block screen admission state",
                                        server.nativeAdmissionBlocked)
                                    maintenanceArmed.set(true)
                                    assertTrue(maintenanceCompleted.await(4, TimeUnit.SECONDS))
                                    assertFalse(screenEvents.contains(
                                        org.screencopy.receiver.ui.ReceiverScreenEvent.AdmissionBlocked))
                                }
                                var batch: SessionTelemetryProtocol.Batch
                                do {
                                    val status = Wire.read(owner.inputStream)
                                    assertEquals(Type.STATUS, status.type)
                                    assertTrue(status.payload.size <= 8192)
                                    batch = SessionTelemetryProtocol.parse(status.payload, "receiver")
                                } while (batch.atNs < enteredAt.get())
                                assertTrue(batch.state.size <= 64)
                                assertTrue(batch.state.count { it.stage == DiagnosticStage.BEGIN.ordinal &&
                                    it.kind in 1 until dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND } <= 16)
                                return batch.state.single {
                                    it.kind == DiagnosticKind.RECOVERY.ordinal + 1 &&
                                        it.stage == DiagnosticStage.BEGIN.ordinal && it.track == track &&
                                        it.detail.getOrNull(3) == blockedPoint.ordinal.toLong()
                                }.also {
                                    assertEquals(if (blockedPoint == DiagnosticPoint.RECOVERY_RETIRE) 1 else 2,
                                        it.generation)
                                    assertTrue(it.atNs > 0)
                                    assertTrue(it.detail[4] > 0)
                                }
                            }
                            ready()
                            var observed: dev.redrain.cast.diagnostics.TelemetryRow? = null
                            if (track == 2) {
                                val audioConfig = Message.json(Type.STREAM_CONFIG,
                                    JSONObject().put("codec", "raw").put("sampleRate", 48000).put("channels", 2)
                                        .put("sampleFormat", "s16le").put("csd", JSONArray()), session, 2, 1)
                                media.write(audioConfig)
                                ready()
                                val replacement = audioConfig.copy(generation = 2,
                                    payload = audioConfig.json().put("recoveryPtsUs", "0").toString().toByteArray())
                                if (blockedPoint == DiagnosticPoint.RECOVERY_RETIRE) {
                                    val attempt = checkNotNull(nativeAttemptSlots()[1].get())
                                    media.configure(replacement) {
                                        observed = observeBlockedOperation()
                                        release.countDown()
                                        assertTrue("Old audio native owner must retire before new CONFIG",
                                            attempt.await(TimeUnit.SECONDS.toNanos(2)))
                                    }
                                } else media.write(replacement)
                            } else Wire.write(media.video.outputStream, videoConfig(session).copy(generation = 2))
                            val begin = observed ?: observeBlockedOperation()
                            release.countDown()
                            assertEquals(2L, ready().generation)
                            val completedAt = System.nanoTime()
                            var after: dev.redrain.cast.diagnostics.SessionTelemetryProtocol.Batch
                            do {
                                val message = Wire.read(owner.inputStream)
                                assertEquals(Type.STATUS, message.type)
                                after = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(message.payload, "receiver")
                            } while (after.atNs <= completedAt)
                            assertFalse(after.state.any {
                                it.kind == DiagnosticKind.RECOVERY.ordinal + 1 &&
                                    it.stage == DiagnosticStage.BEGIN.ordinal && it.detail.getOrNull(4) == begin.detail[4]
                            })
                        }
                    }
                }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 10_000) fun completedV4MediaReadClearsDeadlineBeforeConfigurationBlocks() {
        val configuring = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nowMs = AtomicLong(1000)
        try {
            ReceiverServer.forProtocolTests("Receiver", timeMilliseconds = nowMs::get,
                videoFactory = { format, clock, failed, generation ->
                configuring.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                VideoPlayer(format, clock, failed, IdleDecoder(), generation)
            }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 78, telemetry = true)).use { media ->
                        try {
                            val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                                .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                            val lane = checkNotNull((connection.javaClass.getDeclaredField("mediaChannels")
                                .apply { isAccessible = true }.get(connection) as Array<*>)[0])
                            nowMs.set(1001)
                            configure(media.video, 78)
                            assertTrue(configuring.await(3, TimeUnit.SECONDS))
                            assertEquals(1001L, lane.javaClass.getDeclaredField("lastRead")
                                .apply { isAccessible = true }.getLong(lane))
                            assertNull(lane.javaClass.getDeclaredField("readStartedAt")
                                .apply { isAccessible = true }.get(lane))
                            val status = Wire.read(owner.inputStream)
                            assertEquals(Type.STATUS, status.type)
                            val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(status.payload, "receiver")
                            val reads = batch.state.filter {
                                it.kind == DiagnosticKind.TRANSPORT_HEALTH.ordinal + 1 && it.track == 1 &&
                                    it.detail.size == 5 && it.detail[3] == DiagnosticPoint.READ.ordinal.toLong()
                            }
                            assertFalse(reads.any { it.stage == DiagnosticStage.BEGIN.ordinal })
                            assertTrue(batch.state.any {
                                it.kind == DiagnosticKind.RECOVERY.ordinal + 1 &&
                                    it.stage == DiagnosticStage.BEGIN.ordinal && it.track == 1 && it.generation == 1 &&
                                    it.detail.getOrNull(3) == DiagnosticPoint.RECOVERY_CONSTRUCT.ordinal.toLong()
                            })
                        } finally {
                            release.countDown()
                        }
                    }
                }
            }
        } finally {
            release.countDown()
        }
    }

    @Test(timeout = 15_000) fun admissionEvidenceDistinguishesAcceptedPressureAndExceptions() {
        for ((index, scenario) in listOf("accepted", "rotation", "packet-pressure", "byte-pressure", "retired").withIndex()) {
            val session = 26L + index
            val admitted = CountDownLatch(1)
            val player = mockVideoPlayer()
            val limit = when (scenario) {
                "packet-pressure" -> QueueLimit.PACKETS
                "byte-pressure" -> QueueLimit.BYTES
                else -> null
            }
            if (limit != null) Mockito.doReturn(QueuePressure(1, limit, 1, 4,
                2, 9, 0, 1, 4, 250_000)).`when`(player).tryOffer(
                Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
            ReceiverServer.forProtocolTests("Receiver", videoFactory = { _, _, _, _ -> player },
                afterMediaAdmission = { admitted.countDown() }).use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, session, telemetry = true)).use { media ->
                        configure(media.video, session)
                        var final: dev.redrain.cast.diagnostics.SessionTelemetryProtocol.Batch? = null
                        fun expect(type: Type): Message {
                            while (true) {
                                val message = Wire.read(owner.inputStream)
                                if (message.type == Type.STATUS) {
                                    if (message.json().optString("state") == "session-telemetry") {
                                        val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(message.payload)
                                        if (batch.final) final = batch
                                    }
                                } else {
                                    assertEquals(type, message.type)
                                    return message
                                }
                            }
                        }
                        expect(Type.STREAM_READY)
                        assertTrue(dev.redrain.cast.diagnostics.TelemetryRegistry.has("receiver", session))
                        val bytes = byteArrayOf(0, 0, 0, 1, 0x65)
                        val message = Message(Type.VIDEO_FRAME, session, 1, 1, 0,
                            if (scenario == "rotation") 4 else 1, bytes)
                        if (scenario == "retired") {
                            Mockito.`when`(player.workerRetirementStarted).thenReturn(true)
                        }
                        Wire.write(media.video.outputStream, message)
                        assertTrue(admitted.await(2, TimeUnit.SECONDS))
                        if (limit != null) {
                            var request: Message
                            do { request = readTrackControl(owner) } while (request.type == Type.STATUS &&
                                request.json().optString("state") == "session-telemetry")
                            assertEquals(Type.STATUS, request.type)
                            assertEquals(StreamRecoveryProtocol.REQUEST, request.json().getString("state"))
                            assertEquals(1, request.json().getInt("track"))
                            assertEquals(1, request.json().getInt("generation"))
                            assertEquals(1, request.json().getInt("incarnation"))
                            val expectedCause = if (limit == QueueLimit.PACKETS)
                                StreamRecoveryProtocol.RecoveryCause.Q1_PACKET_COUNT
                            else StreamRecoveryProtocol.RecoveryCause.Q1_BYTE_LIMIT
                            assertEquals(expectedCause.code, request.json().getInt("recoveryCause"))
                            assertEquals(9L, request.json().getJSONObject("recoveryDetail")
                                .getLong("attemptedBytes"))
                        }
                        if (scenario != "rotation")
                            send(owner, Type.STOP, JSONObject().put("reason", "test"), session)
                        val terminal = expect(if (scenario == "rotation") Type.ERROR else Type.SESSION_END)
                        if (scenario == "rotation") {
                            assertEquals("PROTOCOL", terminal.json().getString("code"))
                        }
                        if (scenario in setOf("rotation", "retired")) {
                            Mockito.verify(player, Mockito.never()).tryOffer(
                                Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                        } else Mockito.verify(player).tryOffer(
                            Mockito.any(AccessUnit::class.java) ?: AccessUnit(0, byteArrayOf()), Mockito.anyLong())
                        val batch = checkNotNull(final)
                        assertEquals(batch.sequence.toString(), terminal.json().getString("finalSeq"))
                        val evidence = batch.state.filter {
                            it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND && it.track == 1
                        }
                        val begin = evidence.single { it.stage == IncidentEvidence.Stage.ADMISSION_BEGIN.ordinal }
                        assertEquals(listOf(0L, bytes.size.toLong()), begin.detail)
                        val end = evidence.single { it.stage == IncidentEvidence.Stage.ADMISSION_END.ordinal }
                        assertEquals(if (scenario == "accepted") emptyList<Long>() else listOf(0L), end.detail)
                        if (limit != null) {
                            val pressure = checkNotNull(batch.firstPressure)
                            assertEquals(1, pressure.track)
                            assertEquals(1, pressure.generation)
                            assertEquals(limit.ordinal.toLong(), pressure.detail[0])
                        } else assertNull(batch.firstPressure)
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun senderStopCancelsQueuedReadyAfterMediaClosure() =
        senderStopRetainsWriterEvidence(queued = true, failWrite = false)

    @Test(timeout = 15_000) fun senderStopDrainsInflightReadyAfterMediaClosure() =
        senderStopRetainsWriterEvidence(queued = false, failWrite = false)

    @Test(timeout = 15_000) fun senderStopClosesAfterInflightReadyFailure() =
        senderStopRetainsWriterEvidence(queued = false, failWrite = true)

    private fun senderStopRetainsWriterEvidence(queued: Boolean, failWrite: Boolean) {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val armed = AtomicBoolean()
        val session = 25L
        ReceiverServer.forProtocolTests("Receiver", onScreenEvent = {
            if (armed.get() && it == ReceiverScreenEvent.CleanupFinished)
                cleaned.countDown()
        }, v4ControlWriteForTests = { socket, message ->
            if (message.type == (if (queued) Type.PONG else Type.STREAM_READY)) {
                writing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                if (failWrite) throw java.io.IOException("ready write failed after sender Stop")
            }
            Wire.write(socket.outputStream, message)
        }).use { server ->
            server.start()
            try {
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, session, audio = true)).use { media ->
                        armed.set(true)
                        val connection = checkNotNull((server.javaClass.getDeclaredField("active")
                            .apply { isAccessible = true }.get(server) as AtomicReference<*>).get())
                        fun field(name: String): Any = connection.javaClass.getDeclaredField(name)
                            .apply { isAccessible = true }.get(connection)
                        val writer = field("writer") as ControlWriter
                        val recovery = field("recoveryExecutor") as ExecutorService
                        if (queued) {
                            send(owner, Type.PING, JSONObject().put("nonce", 1), session)
                            assertTrue(writing.await(5, TimeUnit.SECONDS))
                        }
                        writer.offer(Message.json(Type.STREAM_READY, JSONObject().put("ok", true), session, 1, 1))
                        if (!queued) assertTrue(writing.await(5, TimeUnit.SECONDS))
                        send(owner, Type.STOP, JSONObject().put("reason", "sender"), session)
                        assertClosed(media.video)
                        assertClosed(media.audio)
                        assertTrue(recovery.awaitTermination(1, TimeUnit.SECONDS))
                        assertFalse(connection.javaClass.getDeclaredField("accepted")
                            .apply { isAccessible = true }.getBoolean(connection))
                        release.countDown()
                        if (failWrite) assertClosed(owner) else {
                            assertEquals(if (queued) Type.PONG else Type.STREAM_READY, Wire.read(owner.inputStream).type)
                            assertEquals(Type.SESSION_END, Wire.read(owner.inputStream).type)
                        }
                        assertTrue(cleaned.await(5, TimeUnit.SECONDS))
                    }
                }
            } finally { release.countDown() }
        }
    }

    @Test(timeout = 15_000) fun telemetryCaptureIsRegisteredBeforeControlAcceptanceOrMediaAdmission() {
        val captureAtAcceptance = AtomicBoolean()
        val receiver = ReceiverServer.forProtocolTests("Receiver", videoFactory = { format, clock, failed, generation ->
            VideoPlayer(format, clock, failed, IdleDecoder(), generation)
        }, v4ControlWriteForTests = { socket, message ->
            if (message.type == Type.SESSION_ACCEPT)
                captureAtAcceptance.set(dev.redrain.cast.diagnostics.TelemetryRegistry.has("receiver", message.session))
            Wire.write(socket.outputStream, message)
        })
        receiver.use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 24, telemetry = true)
                assertTrue(captureAtAcceptance.get())
                MediaSockets.attach(server, accepted).use { media ->
                    val rows = mutableListOf<dev.redrain.cast.diagnostics.TelemetryRow>()
                    var finalSeen = false
                    fun next(type: Type): Message {
                        while (true) {
                            val message = Wire.read(owner.inputStream)
                            if (message.type == Type.STATUS) {
                                val batch = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.parse(message.payload)
                                rows.addAll(batch.events)
                                finalSeen = finalSeen || batch.final
                            } else {
                                assertEquals(type, message.type)
                                return message
                            }
                        }
                    }
                    configure(media.video, 24)
                    next(Type.STREAM_READY)
                    send(owner, Type.STOP, JSONObject().put("reason", "test"), 24)
                    val terminal = next(Type.SESSION_END)
                    if (finalSeen) {
                        val stages = rows.filter { it.kind == dev.redrain.cast.diagnostics.TelemetryRow.EVIDENCE_KIND }.map { it.stage }
                        assertTrue("$stages", dev.redrain.cast.diagnostics.IncidentEvidence.Stage.CONFIG_RECEIVED.ordinal in stages)
                        assertTrue("$stages", dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_ENQUEUED.ordinal in stages)
                        assertTrue("$stages", dev.redrain.cast.diagnostics.IncidentEvidence.Stage.READY_WRITING.ordinal in stages)
                    } else assertTrue(terminal.json().isNull("finalSeq"))
                }
            }
        }
    }

    @Test(timeout = 15_000) fun videoQueuePressureRequestsV4RecoveryWithoutLegacyReceiverReport() {
        val saved = AtomicBoolean()
        val admitted = java.util.concurrent.LinkedBlockingQueue<Int>()
        val requested = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", videoFactory = { format, clock, failed, generation ->
            VideoPlayer(format, clock, failed, IdleDecoder(), generation)
        }, afterMediaAdmission = { admitted.add(it) }, controlQueuedForTests = {
            if (it.type == Type.STATUS && it.json().optString("state") == StreamRecoveryProtocol.REQUEST)
                requested.countDown()
        }, incidentSave = { { _, _ -> saved.set(true) } }).use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 23)
                MediaSockets.attach(server, accepted).use { media ->
                    configure(media.video, 23)
                    assertEquals(Type.STREAM_READY, Wire.read(owner.inputStream).type)
                    for (index in 0 until 20) {
                        Wire.write(media.video.outputStream, Message(Type.VIDEO_FRAME, 23, 1, 1,
                            index * 20_000L, if (index == 0) 1 else 0, byteArrayOf(0, 0, 0, 1, 0x65)))
                        assertEquals(1, admitted.poll(2, TimeUnit.SECONDS))
                        if (requested.count == 0L) break
                    }
                    assertEquals(0L, requested.count)
                    val request = readTrackControl(owner)
                    assertEquals(Type.STATUS, request.type)
                    assertEquals(StreamRecoveryProtocol.REQUEST, request.json().getString("state"))
                    assertEquals(1, request.json().getInt("track"))
                    assertEquals(1, request.json().getInt("generation"))
                    assertEquals(1, request.json().getInt("incarnation"))
                    assertEquals(StreamRecoveryProtocol.RecoveryCause.Q1_PTS_SPAN.code,
                        request.json().getInt("recoveryCause"))
                    assertTrue(request.json().getJSONObject("recoveryDetail")
                        .getLong("ptsSpanUs") > 250_000)
                    assertFalse(saved.get())
                    Wire.write(media.video.outputStream, videoConfig(23).copy(generation = 2))
                    val ready = readTrackControl(owner)
                    assertEquals(Type.STREAM_READY, ready.type)
                    assertEquals(2L, ready.generation)
                    ping(owner, 23)
                    stop(owner, 23)
                    assertFalse(saved.get())
                }
            }
        }
    }

    @Test fun acceptanceUsesUnpredictableTokensAndRejectsWrongSessionTokenChannelAndDuplicateWithoutStealingOwner() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 81)
                val token = accepted.json().getString("mediaToken")
                assertTrue(token.matches(Regex("[0-9a-f]{64}")))
                assertEquals(listOf(1), accepted.json().getJSONArray("tracks").let {
                    (0 until it.length()).map(it::getInt)
                })
                for ((session, candidate, channel) in listOf(
                    Triple(82L, token, "video"), Triple(81L, "0".repeat(64), "video"),
                    Triple(81L, token.uppercase(), "video"), Triple(81L, token, "control")
                )) {
                    rejectMedia(server, session, candidate, channel)
                    ping(owner, 81)
                }
                MediaSockets.attach(server, accepted).use { media ->
                    rejectMedia(server, 81, token, "video")
                    rejectMedia(server, 81, token, "audio")
                    ping(owner, 81)
                    stop(owner, 81)
                    assertClosed(media.video)
                }
                await { !server.busyForUpdate }
                control(server).use { next ->
                    val nextAccepted = negotiate(next, 81)
                    assertNotEquals(token, nextAccepted.json().getString("mediaToken"))
                    rejectMedia(server, 81, token, "video")
                    ping(next, 81)
                    stop(next, 81)
                }
            }
        }
    }

    @Test fun disabledAudioIsRejectedAndVideoReadinessReturnsOnlyOnControlWithoutSiblingAttachment() {
        val decoders = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", videoFactory = { format, clock, failed, generation ->
            decoders.incrementAndGet()
            VideoPlayer(format, clock, failed, IdleDecoder(), generation)
        }).use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 22)
                val token = accepted.json().getString("mediaToken")
                rejectMedia(server, 22, token, "audio")
                MediaSockets.connect(server, 22, token, "video").use { video ->
                    configure(video, 22)
                    val ready = V4Fixtures.expect(owner, Type.STREAM_READY)
                    assertEquals(22L, ready.session)
                    assertEquals(1, ready.track)
                    assertEquals(1L, ready.generation)
                    assertEquals(1, decoders.get())
                    ping(owner, 22)
                    video.soTimeout = 150
                    assertThrows(SocketTimeoutException::class.java) { Wire.read(video.inputStream) }
                    stop(owner, 22)
                    assertClosed(video)
                }
            }
        }
    }

    @Test fun mediaAndConfigsOnControlAreNeverAcceptedAsSingleSocketCompatibility() {
        for (type in listOf(Type.STREAM_CONFIG, Type.VIDEO_FRAME, Type.AUDIO_PACKET)) {
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 52, audio = true)).use { media ->
                        val packet = when (type) {
                            Type.STREAM_CONFIG -> videoConfig(52)
                            Type.VIDEO_FRAME -> Message(type, 52, 1, 1, 0, payload = byteArrayOf(0, 0, 0, 1, 1))
                            else -> Message(type, 52, 2, 1, 0, payload = byteArrayOf(1))
                        }
                        Wire.write(owner.outputStream, packet)
                        assertProtocolError(owner)
                        assertClosed(media.video)
                        assertClosed(media.audio)
                        await { !server.busyForUpdate }
                    }
                }
            }
        }
    }

    @Test fun wrongLanePayloadFailsSessionAndDisabledAudioIsRejectedBeforePayload() {
        for (kind in listOf("wrong-track", "control", "disabled-audio", "wrong-session")) {
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                control(server).use { owner ->
                    val accepted = negotiate(owner, 62, audio = kind != "disabled-audio")
                    MediaSockets.attach(server, accepted).use { media ->
                        if (kind == "disabled-audio") {
                            rejectMedia(server, 62, accepted.json().getString("mediaToken"), "audio")
                            ping(owner, 62)
                            stop(owner, 62)
                            assertClosed(media.video)
                        } else {
                            when (kind) {
                            "wrong-track" -> Wire.write(media.audio.outputStream, videoConfig(62))
                            "control" -> send(media.video, Type.PING, JSONObject().put("nonce", 9), 62)
                            else -> Wire.write(media.video.outputStream, videoConfig(63))
                            }
                            assertProtocolError(owner)
                            assertClosed(media.video)
                            assertClosed(media.audio)
                        }
                        await { !server.busyForUpdate }
                    }
                }
            }
        }
    }

    @Test fun mediaDisconnectIsLaneLocalAndControlStopReleasesSiblingsBeforeFreshNegotiation() {
        for (channel in 0..2) {
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                control(server).use { owner ->
                    val accepted = negotiate(owner, 72, audio = true)
                    MediaSockets.attach(server, accepted).use { media ->
                        listOf(owner, media.video, media.audio)[channel].close()
                        if (channel != 0) {
                            ping(owner, 72)
                            val sibling = if (channel == 1) media.audio else media.video
                            sibling.soTimeout = 150
                            assertThrows(SocketTimeoutException::class.java) { Wire.read(sibling.inputStream) }
                            assertTrue(server.busyForUpdate)
                            MediaSockets.connect(server, 72, accepted.json().getString("mediaToken"),
                                if (channel == 1) "video" else "audio", incarnation = 2).use { replacement ->
                                ping(owner, 72)
                                stop(owner, 72)
                                assertClosed(replacement)
                            }
                        }
                        if (channel != 1) assertClosed(media.video)
                        if (channel != 2) assertClosed(media.audio)
                        await { !server.busyForUpdate }
                        control(server).use { next ->
                            negotiate(next, 73)
                            stop(next, 73)
                        }
                    }
                }
            }
        }
    }

    @Test fun receiverStopAndListenerShutdownCloseBothMediaConnectionsEvenWhenAudioIsIdle() {
        for (shutdown in listOf(false, true)) {
            ReceiverServer.forProtocolTests("Receiver").use { server ->
                server.start()
                control(server).use { owner ->
                    MediaSockets.attach(server, negotiate(owner, 92, audio = true)).use { media ->
                        if (shutdown) server.close()
                        else {
                            server.disconnect("receiver user")
                            assertEquals(Type.STOP, Wire.read(owner.inputStream).type)
                            send(owner, Type.SESSION_END, JSONObject().put("reason", "receiver user"), 92)
                        }
                        assertClosed(media.video)
                        assertClosed(media.audio)
                        assertClosed(owner)
                        await { !server.busyForUpdate }
                    }
                }
            }
        }
    }

    private fun readTrackControl(owner: Socket): Message {
        while (true) {
            val message = Wire.read(owner.inputStream)
            if (message.type != Type.PING) return message
            send(owner, Type.PONG, JSONObject().put("nonce", message.json().getInt("nonce")), message.session)
        }
    }

    private fun videoProof(owner: Socket, generation: Long) {
        var proved = false
        repeat(30) {
            val message = readTrackControl(owner)
            val json = message.json()
            if (!proved) {
                assertEquals(Type.STATUS, message.type)
                if (json.optString("state") == StreamRecoveryProtocol.COMPLETE &&
                    json.optInt("track") == 1 && json.optLong("generation") == generation) {
                    proved = true
                    send(owner, Type.PING, JSONObject().put("nonce", 123), message.session)
                }
            } else if (message.type == Type.STATUS) {
                assertEquals("session-telemetry", json.getString("state"))
            } else {
                assertEquals(Type.PONG, message.type)
                assertEquals(123, json.getInt("nonce"))
                return
            }
        }
        fail("Missing settled video output proof for generation $generation")
    }

    private fun control(server: ReceiverServer) =
        Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 3000 }

    @Test fun negotiatedLiveDiagnosticRequestUsesAdmittedControlSession() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 935, telemetry = true, liveDiagnostics = true)
                assertEquals(1, accepted.json().getInt("liveDiagnostics"))
                fun ask(id: String) {
                    send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                        .put("message", "metadata").put("run", "1".repeat(32)).put("requestId", id)
                        .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0), 935)
                }
                fun answer(id: String): JSONObject {
                    repeat(20) {
                        val message = Wire.read(owner.inputStream)
                        if (message.type == Type.STATUS && message.json().optString("state") ==
                            "session-live-diagnostic" && message.json().optString("requestId") == id)
                            return message.json().getJSONObject("result")
                    }
                    fail("Missing live diagnostic response")
                    throw AssertionError()
                }
                ask("q1")
                assertEquals("pending", answer("q1").getString("status"))
                dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder.observe("receiver", 935,
                    DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                ask("q2")
                val result = answer("q2")
                assertEquals("available", result.getString("status"))
                val chunk = dev.redrain.cast.diagnostics.LiveDiagnosticChunks.parse(result.getJSONObject("chunk"))
                assertEquals("SESSION", JSONObject(String(chunk.bytes)).getString("kind"))
            }
        }
    }

    @Test fun receiverHandoffDrainsFinalSummaryAfterMediaRetirement() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 939, telemetry = true, liveDiagnostics = true, liveTail = true)
                assertEquals(1, accepted.json().getInt("liveDiagnosticTail"))
                fun ask(id: String, after: Long, sequence: Long? = null, offset: Int = 0) {
                    send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                        .put("message", "metadata").put("run", "1".repeat(32)).put("requestId", id)
                        .put("after", after.toString()).put("sequence", sequence?.toString() ?: JSONObject.NULL)
                        .put("offset", offset), 939)
                }
                fun answer(id: String): JSONObject {
                    repeat(50) {
                        val message = Wire.read(owner.inputStream)
                        if (message.type == Type.STATUS && message.json().optString("state") ==
                            "session-live-diagnostic" && message.json().optString("requestId") == id)
                            return message.json().getJSONObject("result")
                    }
                    throw AssertionError("Missing live diagnostic response")
                }
                ask("initial", 0)
                answer("initial")
                dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder.observe("receiver", 939,
                    DiagnosticKind.SESSION, DiagnosticStage.FAILED)
                send(owner, Type.STOP, JSONObject().put("reason", "test"), 939)
                var terminal = false
                for (i in 0 until 50) {
                    val message = Wire.read(owner.inputStream)
                    if (message.type == Type.SESSION_END) { terminal = true; break }
                }
                assertTrue(terminal)
                var after = 0L
                var sequence: Long? = null
                var offset = 0
                var output = java.io.ByteArrayOutputStream()
                val records = mutableListOf<JSONObject>()
                var ended = false
                for (index in 0 until 64) {
                    val id = "tail$index"
                    ask(id, after, sequence, offset)
                    val page = answer(id)
                    if (page.optString("status") == "ended") { ended = true; break }
                    assertEquals(page.toString(), "available", page.getString("status"))
                    val chunk = dev.redrain.cast.diagnostics.LiveDiagnosticChunks.parse(page.getJSONObject("chunk"))
                    sequence = chunk.sequence
                    output.write(chunk.bytes)
                    offset += chunk.bytes.size
                    if (offset == chunk.total) {
                        records.add(JSONObject(output.toString("UTF-8")))
                        after = chunk.sequence
                        sequence = null
                        offset = 0
                        output = java.io.ByteArrayOutputStream()
                    }
                }
                assertTrue("Receiver terminal not drained: $records", ended)
                assertTrue(records.any { it.optString("kind") == "LIVE_SUMMARY" &&
                    it.getJSONObject("data").optBoolean("final") })
                assertTrue(records.any { it.optString("kind") == "diagnostic_stopped" })
            }
        }
    }

    @Test fun prearmedReceiverCapturesStartupAndFencesCancellationByArmIdentity() {
        val prepared = CountDownLatch(1)
        val id = "a".repeat(32)
        ReceiverServer.forProtocolTests("Receiver", livePrearmPreparedForTests = { prepared.countDown() }).use { server ->
            server.start()
            control(server).use { owner ->
                val accepted = negotiate(owner, 937, telemetry = true, liveDiagnostics = true,
                    livePrearm = id, afterHello = { assertTrue(prepared.await(3, TimeUnit.SECONDS)) })
                assertEquals("armed", accepted.json().getJSONObject("liveDiagnosticArm").getString("state"))
                fun ask(requestId: String) {
                    send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-request")
                        .put("message", "metadata").put("run", "1".repeat(32)).put("requestId", requestId)
                        .put("after", "0").put("sequence", JSONObject.NULL).put("offset", 0), 937)
                }
                fun result(requestId: String): JSONObject {
                    repeat(20) {
                        val message = Wire.read(owner.inputStream)
                        if (message.type == Type.STATUS && message.json().optString("state") ==
                            "session-live-diagnostic" && message.json().optString("requestId") == requestId)
                            return message.json().getJSONObject("result")
                    }
                    throw AssertionError("Missing live diagnostic response")
                }
                send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-cancel-arm")
                    .put("message", "metadata").put("id", "b".repeat(32)), 937)
                ask("q1")
                val started = result("q1")
                assertEquals("available", started.getString("status"))
                val chunk = dev.redrain.cast.diagnostics.LiveDiagnosticChunks.parse(started.getJSONObject("chunk"))
                val record = JSONObject(String(chunk.bytes))
                assertEquals("SESSION", record.getString("kind"))
                assertEquals("started", record.getJSONObject("data").getString("stage"))
                send(owner, Type.STATUS, JSONObject().put("state", "live-diagnostic-cancel-arm")
                    .put("message", "metadata").put("id", id), 937)
                send(owner, Type.PING, JSONObject().put("nonce", 1), 937)
                repeat(20) {
                    val message = Wire.read(owner.inputStream)
                    if (message.type == Type.PONG) {
                        assertFalse(dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder.collecting)
                        return@use
                    }
                }
                fail("No PONG after diagnostic cancellation")
            }
        }
    }

    @Test fun slowPrearmPreparationDoesNotDelayReceiverAdmission() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            ReceiverServer.forProtocolTests("Receiver", livePrearmPreparingForTests = {
                entered.countDown()
                assertTrue(release.await(3, TimeUnit.SECONDS))
            }).use { server ->
                server.start()
                control(server).use { owner ->
                    val accepted = negotiate(owner, 938, telemetry = true, liveDiagnostics = true,
                        livePrearm = "c".repeat(32),
                        afterHello = { assertTrue(entered.await(3, TimeUnit.SECONDS)) })
                    assertEquals("unavailable", accepted.json().getJSONObject("liveDiagnosticArm").getString("state"))
                    assertFalse(dev.redrain.cast.diagnostics.RemoteDiagnostics.recorder.collecting)
                }
            }
        } finally { release.countDown() }
    }

    private fun negotiate(owner: Socket, session: Long, telemetry: Boolean = false, recovery: Boolean = false,
                          audio: Boolean = false, expected: Type = Type.SESSION_ACCEPT,
                          audioOnly: Boolean = false, videoClock: Boolean = audio && !audioOnly,
                          videoClockMode: String = "independent",
                          videoQueueLimitMs: Int = 250, audioQueueLimitMs: Int = 250,
                          liveDiagnostics: Boolean = false, livePrearm: String? = null, liveTail: Boolean = false,
                          afterHello: () -> Unit = {}): Message {
        val capability = dev.redrain.cast.diagnostics.SessionTelemetryProtocol.capability()
        send(owner, Type.HELLO, V4Fixtures.hello("sender", "Windows")
            .apply {
                if (telemetry) put("sessionTelemetry", capability)
                if (liveDiagnostics) put("liveDiagnostics", 1)
                if (liveDiagnostics) OptionalFeatureProtocol.apply(this, OptionalFeatureProtocol.DIAGNOSTIC_FEATURES)
                if (liveTail) put("liveDiagnosticTail", 1)
                if (livePrearm != null) put("liveDiagnosticArm", JSONObject().put("id", livePrearm))
                if (audioOnly) put("audioOnlyVersion", 1)
            })
        val hello = Wire.read(owner.inputStream)
        assertEquals(Type.HELLO, hello.type)
        assertFalse(hello.json().has("videoRotation"))
        if (audioOnly) {
            assertEquals(1, hello.json().getInt("audioOnlyVersion"))
            assertTrue(hello.json().getBoolean("streamRecovery"))
            assertEquals(VideoClockProtocol.VERSION, hello.json().getInt("videoClockVersion"))
        }
        if (videoClock) assertEquals(VideoClockProtocol.VERSION, hello.json().getInt("videoClockVersion"))
        if (telemetry) assertTrue(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.supported(hello.json()))
        afterHello()
        val request = StrictJson.decode(
            """{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""".toByteArray())
            .apply {
                if (audioOnly) getJSONObject("video").put("enabled", false)
                if (telemetry) put("sessionTelemetry", capability)
                if (liveDiagnostics) put("liveDiagnostics", 1)
                if (liveTail) put("liveDiagnosticTail", 1)
                if (livePrearm != null) put("liveDiagnosticArm", JSONObject().put("id", livePrearm))
                if (audio) getJSONObject("audio").put("enabled", true).put("codec", "raw")
                if (videoClock && audio)
                    put("videoClock", JSONObject().put("version", 1).put("mode", videoClockMode))
            }
        ReceiverOptionProtocol.apply(request,
            ReceiverOptions(videoQueueLimitMs = videoQueueLimitMs.takeIf { !audioOnly },
                audioQueueLimitMs = audioQueueLimitMs.takeIf { audio }),
            videoEnabled = !audioOnly, audioEnabled = audio)
        send(owner, Type.SESSION_REQUEST, request, session)
        return Wire.read(owner.inputStream).also {
            if (it.type == Type.SESSION_ACCEPT) ownedDiagnosticSessions.add(session)
            assertEquals(expected, it.type)
            if (telemetry && expected == Type.SESSION_ACCEPT)
                assertTrue(dev.redrain.cast.diagnostics.SessionTelemetryProtocol.supported(it.json()))
        }
    }

    private fun rejectMedia(server: ReceiverServer, session: Long, token: String, channel: String) {
        control(server).use { peer ->
            send(peer, Type.HELLO, JSONObject().put("role", "media").put("channel", channel).put("token", token)
                .put("incarnation", 1), session)
            assertProtocolError(peer)
            assertClosed(peer)
        }
    }

    private fun ping(owner: Socket, session: Long) {
        send(owner, Type.PING, JSONObject().put("nonce", 123), session)
        V4Fixtures.expect(owner, Type.PONG)
    }

    private fun stop(owner: Socket, session: Long) {
        send(owner, Type.STOP, JSONObject().put("reason", "test"), session)
        V4Fixtures.expect(owner, Type.SESSION_END)
    }

    private fun send(peer: Socket, type: Type, json: JSONObject, session: Long = 0) =
        Wire.write(peer.outputStream, Message.json(type, json, session))

    private fun videoConfig(session: Long) = Message.json(Type.STREAM_CONFIG,
        JSONObject().put("codec", "h264").put("width", 640).put("height", 360)
            .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1), session, 1, 1)

    private fun configure(video: Socket, session: Long) = Wire.write(video.outputStream, videoConfig(session))

    private fun assertProtocolError(peer: Socket) {
        val error = V4Fixtures.readControl(peer)
        assertEquals(Type.ERROR, error.type)
        assertEquals("PROTOCOL", error.json().getString("code"))
    }

    private fun assertClosed(peer: Socket) {
        peer.soTimeout = 3000
        try { assertEquals(-1, peer.inputStream.read()) } catch (_: SocketException) { }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue("Receiver did not finish cleanup", condition())
    }

    @Suppress("UNCHECKED_CAST")
    private fun nativeAttemptSlots(): Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>> =
        ReceiverV4NativeAttempts::class.java.getDeclaredField("slots")
            .apply { isAccessible = true }.get(ReceiverV4NativeAttempts.process) as
            Array<AtomicReference<ReceiverV4NativeAttempts.Attempt?>>

    private fun assertNativeQuarantined(track: Int) {
        val slot = nativeAttemptSlots()[track - 1]
        val attempt = checkNotNull(slot.get())
        attempt.await(TimeUnit.SECONDS.toNanos(2))
        assertTrue(attempt.settled())
        assertNotNull(attempt.cleanupFailure())
        assertSame(attempt, slot.get())
    }

    private fun withIsolatedNativeAttempts(block: () -> Unit) {
        val slots = nativeAttemptSlots()
        val previous = slots.copyOf()
        previous.forEach { slot ->
            slot.get()?.let { attempt ->
                attempt.await(TimeUnit.SECONDS.toNanos(2))
                assertTrue("Previous native attempt did not settle", attempt.settled())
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

    private fun mockVideoPlayer() = Mockito.mock(VideoPlayer::class.java).also { player ->
        Mockito.`when`(player.supportsRenderedProof()).thenReturn(true)
        Mockito.`when`(player.protectRecoveryPicture(Mockito.anyLong())).thenReturn(true)
        val decoded = AtomicReference<(Long) -> Unit>({})
        val rendered = AtomicReference<(Long) -> Unit>({})
        Mockito.doAnswer { decoded.set(it.getArgument(0)); null }.`when`(player).onDecoded =
            Mockito.any<(Long) -> Unit>() ?: {}
        Mockito.doAnswer { rendered.set(it.getArgument(0)); null }.`when`(player).onRendered =
            Mockito.any<(Long) -> Unit>() ?: {}
        Mockito.`when`(player.onDecoded).thenAnswer { decoded.get() }
        Mockito.`when`(player.onRendered).thenAnswer { rendered.get() }
    }

    private fun mockAudioPlayer() = Mockito.mock(AudioPlayer::class.java).also { player ->
        Mockito.`when`(player.supportsAudibleProof()).thenReturn(true)
        val submitted = AtomicReference<(Long) -> Unit>({})
        Mockito.doAnswer { submitted.set(it.getArgument(0)); null }.`when`(player).onAudibleSource =
            Mockito.any<(Long) -> Unit>() ?: {}
        Mockito.`when`(player.onAudibleSource).thenAnswer { submitted.get() }
    }

    private class IdleDecoder : VideoDecoder {
        override val description = "Deterministic idle decoder"
        override val supportsRenderedStatistics = true
        override fun dequeueInput() = -1
        override fun input(index: Int): ByteBuffer? = null
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {}
        override fun dequeueOutput(): VideoOutput? = null
        override fun releaseOutput(index: Int, renderAtNs: Long?) {}
        override fun fenceRenderedCallbacks(drained: () -> Unit) = drained()
        override fun flushForIsolation() {}
        override fun close() {}
    }

    private class RenderingDecoder(private val renders: AtomicInteger) : VideoDecoder {
        override val description = "Deterministic rendering decoder"
        override val supportsRenderedStatistics = true
        private var presented: (Long, Long) -> Unit = { _, _ -> }
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { presented = listener }
        private val outputs = java.util.concurrent.ConcurrentLinkedQueue<VideoOutput>()
        private var outputPts = 0L
        override fun dequeueInput() = 0
        override fun input(index: Int): ByteBuffer = ByteBuffer.allocate(1024)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            outputs.add(VideoOutput(0, ptsUs, 1, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { outputPts = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) {
                renders.incrementAndGet()
                presented(outputPts, renderAtNs)
            }
        }
        override fun fenceRenderedCallbacks(drained: () -> Unit) = drained()
        override fun flushForIsolation() { outputs.clear() }
        override fun close() {}
    }
}
