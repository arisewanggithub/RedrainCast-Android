package dev.screencopy.sender

import dev.redrain.cast.diagnostics.RemoteDiagnostics
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.AudioClockSource
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.media.AudioPlayer
import org.screencopy.receiver.media.AudioOutput
import org.screencopy.receiver.media.AudioOutputTiming
import org.screencopy.receiver.media.AudioPosition
import org.screencopy.receiver.media.OpusPacketDecoder
import org.screencopy.receiver.media.QueueLimit
import org.screencopy.receiver.media.QueuePressure
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.media.testAudioPlayer
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.ui.FailureDiagnostic
import org.screencopy.receiver.ui.FailureOrigin
import org.screencopy.receiver.ui.FailureReason
import java.io.IOException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], manifest = Config.NONE, application = android.app.Application::class)
class ReceiverSenderV4IntegrationTest {
    @Test(timeout = 20000) fun estimatedRawWaitsAndResumesWithFreshCapture() = estimatedPresentation("raw", 960)
    @Test(timeout = 20000) fun estimatedOpusWaitsAndResumes() = estimatedPresentation("opus", 960)
    @Test(timeout = 25000) fun estimatedOpusReplacementProvesWrittenPcmAndResumesAudioLedVideo() =
        estimatedPresentation("opus", 960, Scenario.REPLACE_AUDIO)
    @Test(timeout = 25000) fun persistentManualHoldEndsAtExistingAdmissionDeadlineWithoutLaneRestart() =
        estimatedPresentation("raw", 960, Scenario.PRESSURE)
    @Test(timeout = 20000) fun manualHoldBackpressureClearsWithoutDroppingTheAuOrRestartingVideo() =
        estimatedPresentation("raw", 960, Scenario.TRANSIENT_PRESSURE)

    @Test fun checkedSyncFailsExplicitlyWithoutMutualSupportButSingleTrackIsIndependent() {
        ReceiverLink(ReceiverTarget("127.0.0.1", 1)).use { link ->
            link.videoClock = true
            val settings = Settings().apply { syncVideoToAudio = true }
            val error = assertThrows(IOException::class.java) { link.selectVideoClock(settings.request(), settings) }
            assertTrue(checkNotNull(error.message).contains("Sync video to audio is unavailable"))
            settings.audio = false
            val request = settings.request()
            assertFalse(link.selectVideoClock(request, settings))
            assertFalse(request.has("videoClock"))
        }
    }

    @Test(timeout = 20000) fun estimatedOpusWithdrawsTimingWhenAnOnCadencePacketExceedsSubmittedPcm() =
        estimatedPresentation("opus", 960, Scenario.WITHDRAW)

    private enum class Scenario { RESUME, REPLACE_AUDIO, WITHDRAW, PRESSURE, TRANSIENT_PRESSURE }
    private data class AudioAttempt(val session: Long, val generation: Long, val incarnation: Int)
    private data class AudioOwnerOutput(val format: AudioFormat, val writes: AtomicLong)
    private data class WrittenAudioProof(val ready: Message?, val complete: Message, val writes: Long?)

    private fun audioAttempt(ready: Message) =
        AudioAttempt(ready.session, ready.generation, ready.json().getInt("incarnation"))

    private fun estimatedPresentation(codec: String, packetFrames: Int, scenario: Scenario = Scenario.RESUME) {
        val statuses = ConcurrentLinkedQueue<String>()
        val events = LinkedBlockingQueue<String>()
        val configurations = ConcurrentLinkedQueue<AudioFormat>()
        val producer = Executors.newSingleThreadScheduledExecutor()
        val timestampAvailable = AtomicBoolean(true)
        val restartCapture = AtomicBoolean()
        val exceedSubmittedPcm = AtomicBoolean()
        val firstFollow = CountDownLatch(1)
        val waitingAfterLoss = CountDownLatch(1)
        val resumedFollow = CountDownLatch(1)
        val measuringResume = AtomicBoolean()
        val audioWrites = AtomicLong()
        val outputByOwner = ConcurrentHashMap<AudioPlayer, AudioOwnerOutput>()
        val readyOwners = ConcurrentHashMap<AudioAttempt, AudioPlayer>()
        val writtenAudioReady = ConcurrentHashMap<AudioAttempt, Message>()
        val writtenAudioProof = LinkedBlockingQueue<WrittenAudioProof>()
        val replacingAudio = AtomicReference<AudioAttempt>()
        val replacementProofWritten = AtomicBoolean()
        val control = ConcurrentLinkedQueue<Message>()
        val audioAfterWithdrawal = CountDownLatch(1)
        val holdFailure = CountDownLatch(1)
        val failureDiagnostic = AtomicReference<FailureDiagnostic>()
        val recorder = RemoteDiagnostics.recorder
        var captureId: String? = null
        val terminalError = CountDownLatch(1)
        val admissionWaiting = CountDownLatch(1)
        val pressuredPts = AtomicLong(-1)
        val pressuredFrameDecoded = CountDownLatch(1)
        val laterFrameDecoded = CountDownLatch(1)
        val decoderInputs = ConcurrentHashMap<Long, Int>()
        val boundedDecoder = scenario == Scenario.PRESSURE || scenario == Scenario.TRANSIENT_PRESSURE
        val backend = Mockito.mock(ProjectionCapture::class.java)
        val unusedSink = Mockito.mock(ScrcpyAdapter.Sink::class.java)
        Mockito.doAnswer { it.getArgument<Settings>(0) }.`when`(backend)
            .validate(Mockito.any(Settings::class.java) ?: Settings())
        Mockito.doAnswer { call ->
            val id = call.getArgument<Long>(1)
            val sink = call.getArgument<ScrcpyAdapter.Sink>(2)
            assertTrue(call.getArgument(3))
            var originUs = System.nanoTime() / 1000
            fun elapsedUs(frames: Long) = frames * 1_000_000L / 48000
            var audioOrdinal = 0L
            val audio = EncodedOutput(2, codec, id, sink, estimatedAudioLed = true)
            audio.captureOriginUs = originUs
            audio.configure(when (codec) {
                "opus" -> WireTest.unhex("4f707573486561640102380180bb0000000000")
                else -> byteArrayOf()
            })
            val payload = when (codec) {
                "opus" -> byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte())
                else -> ByteArray(packetFrames * 4)
            }
            sink.config(1, 1, CodecConfig.video("h264", BackendTest().sps(640, 480)))
            var videoPacketNumber = 0
            producer.scheduleAtFixedRate({
                try {
                    if (restartCapture.getAndSet(false)) {
                        audio.restart()
                        originUs = System.nanoTime() / 1000
                        audioOrdinal = 0
                        audio.captureOriginUs = originUs
                        audio.configure(byteArrayOf())
                    }
                    val next = audioOrdinal + packetFrames
                    audio.submittedAudioFrames = if (exceedSubmittedPcm.getAndSet(false)) audioOrdinal else next
                    audio.packet(payload, originUs + elapsedUs(if (codec == "opus") next else audioOrdinal), false)
                    if (videoPacketNumber++ % 2 == 0)
                        sink.packet(Wire.Message(Wire.VIDEO_FRAME, 1, id, 1, 1, System.nanoTime() / 1000 - 80_000,
                            WireTest.unhex("000000016588")))
                    audioOrdinal = next
                } catch (e: Exception) {
                    statuses.add("producer: $e")
                    throw e
                }
            }, 0, packetFrames * 1_000_000_000L / 48000, TimeUnit.NANOSECONDS)
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink, Mockito.anyBoolean())
        ReceiverServer.forProtocolTests("Receiver", bindAddress = InetAddress.getLoopbackAddress(),
            discoveryEnabled = false,
            onStatus = { state, detail ->
                statuses.add("$state: $detail")
                if (state == "Session error: CONGESTION" && "held video past its queue deadline" in detail)
                    holdFailure.countDown()
            },
            onFailure = failureDiagnostic::set,
            onDiscoveryDiagnostic = { events.offer(it) },
            v4AudioReadyOwnerForTests = { ready, owner ->
                if (scenario == Scenario.REPLACE_AUDIO) readyOwners[audioAttempt(ready)] = owner
            },
            controlObservedForTests = { message, stage ->
                if (stage == "WRITTEN") {
                    control.add(message)
                    if (scenario == Scenario.REPLACE_AUDIO) {
                        if (message.type == Type.STREAM_READY && message.track == 2)
                            writtenAudioReady[audioAttempt(message)] = message
                        if (message.type == Type.STATUS) {
                            val proof = message.json()
                            if (proof.optInt("track") == 2 && proof.optString("state") == StreamRecoveryProtocol.COMPLETE) {
                                val attempt = AudioAttempt(message.session, proof.getLong("generation"), proof.getInt("incarnation"))
                                val ready = writtenAudioReady[attempt]
                                val writes = readyOwners[attempt]?.let { outputByOwner[it]?.writes?.get() }
                                val previous = replacingAudio.get()
                                if (previous != null && previous.session == attempt.session &&
                                    previous.generation == attempt.generation && previous.incarnation < attempt.incarnation &&
                                    writes != null && writes > 0 &&
                                    ready?.json()?.getString("readyNonce") == proof.getString("readyNonce"))
                                    replacementProofWritten.set(true)
                                writtenAudioProof.add(WrittenAudioProof(ready, message, writes))
                            }
                        }
                    }
                }
            },
            audioFactory = { format, clock, failed ->
                configurations.add(format)
                val writes = AtomicLong()
                testAudioPlayer(format, clock, failed, {
                    PresentedAudio(if (format.estimatedSourceClock) CountDownLatch(0) else audioAfterWithdrawal,
                        paced = true, hasTimestamp = timestampAvailable::get,
                        onWrite = { audioWrites.incrementAndGet(); writes.incrementAndGet() })
                },
                    opusFactory = { object : OpusPacketDecoder {
                        override fun decode(packet: ByteArray) = ShortArray(packetFrames * format.channels)
                        override fun close() {}
                    } }).also { if (scenario == Scenario.REPLACE_AUDIO) outputByOwner[it] = AudioOwnerOutput(format, writes) }
            }, videoFactory = { format, clock, failed, generation ->
                lateinit var player: VideoPlayer
                player = VideoPlayer(format, clock, failed, Decoder(
                    capacity = if (boundedDecoder) 4 else Int.MAX_VALUE,
                    onInput = { pts ->
                        if (scenario == Scenario.TRANSIENT_PRESSURE) {
                            decoderInputs.merge(pts, 1, Int::plus)
                            val targetPts = pressuredPts.get()
                            if (pts == targetPts) pressuredFrameDecoded.countDown()
                            if (targetPts >= 0 && pts > targetPts) laterFrameDecoded.countDown()
                        }
                    }
                ) {
                    if (player.followingAudio() && timestampAvailable.get()) {
                        if (!measuringResume.get()) firstFollow.countDown()
                        else if (scenario != Scenario.REPLACE_AUDIO || replacementProofWritten.get())
                            resumedFollow.countDown()
                    }
                }, generation)
                player.onPlaybackStep = {
                    if (player.manualAudioHold == org.screencopy.receiver.media.AudioLedPresentation.Mode.WAIT_AUDIO &&
                        (!timestampAvailable.get() || scenario == Scenario.WITHDRAW &&
                            configurations.any { !it.estimatedSourceClock })) waitingAfterLoss.countDown()
                }
                if (boundedDecoder) player.afterAdmissionPressureForTest = { au ->
                    if (!timestampAvailable.get() && pressuredPts.compareAndSet(-1, au.ptsUs)) {
                        admissionWaiting.countDown()
                        if (scenario == Scenario.TRANSIENT_PRESSURE) {
                            measuringResume.set(true)
                            timestampAvailable.set(true)
                        }
                    }
                }
                player
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply {
                audio = true; audioCodec = codec; syncVideoToAudio = true
            }, ReceiverTarget("127.0.0.1", receiver.listeningPort),
                status = {
                    statuses.add(it)
                    if (it.startsWith("Error: CONGESTION") && "held video past its queue deadline" in it)
                        terminalError.countDown()
                }, finished = {}, diagnostic = { statuses.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend })
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val thread = Thread(sender, "test-estimated-$codec").apply { start() }
            val observed = mutableListOf<String>()
            fun awaitEvent(match: (String) -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                while (true) {
                    val next = events.poll((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                    assertNotNull("$codec statuses=$statuses events=$observed formats=$configurations", next)
                    observed.add(checkNotNull(next))
                    if (match(next)) return
                }
            }
            try {
                awaitEvent { "event=VIDEO_PRESENTATION_SELECTED" in it && "profile=estimated codec=$codec" in it }
                assertTrue("$codec did not render on audio: $statuses", firstFollow.await(6, TimeUnit.SECONDS))
                val format = checkNotNull(configurations.peek())
                assertTrue(format.estimatedSourceClock)
                assertFalse(format.sourceClockQualified)
                if (scenario == Scenario.REPLACE_AUDIO) {
                    assertEquals(312, format.preSkip)
                    val originUs = checkNotNull(format.sourcePcmOriginUs)
                    fun proof(): Pair<Message, Long> {
                        val (readyMessage, complete, writes) = checkNotNull(writtenAudioProof.poll(4, TimeUnit.SECONDS)) {
                            "No Opus COMPLETE: $statuses"
                        }
                        val ready = checkNotNull(readyMessage) { "No written READY for Opus COMPLETE: $statuses" }
                        assertTrue("COMPLETE preceded a PCM write for its exact owner", writes != null && writes > 0)
                        val readyBody = ready.json()
                        val completeBody = complete.json()
                        assertEquals(ready.generation, completeBody.getLong("generation"))
                        assertEquals(readyBody.getInt("incarnation"), completeBody.getInt("incarnation"))
                        assertEquals(readyBody.getString("readyNonce"), completeBody.getString("readyNonce"))
                        val markerUs = completeBody.getString("audioPtsUs").toLong()
                        val fromFirstAuUs = markerUs - (originUs - 6_500)
                        assertTrue(fromFirstAuUs >= 0)
                        assertEquals(0L, fromFirstAuUs % 20_000)
                        return ready to markerUs
                    }
                    val (first, firstMarkerUs) = proof()
                    val firstAttempt = audioAttempt(first)
                    replacingAudio.set(firstAttempt)
                    measuringResume.set(true)
                    checkNotNull(readyOwners[firstAttempt]).onRecoveryPressure(
                        QueuePressure(2, QueueLimit.PACKETS, 1, 1, 2, 2, 0, 1, 512 * 1024, 250_000))
                    val (replacement, replacementMarkerUs) = proof()
                    assertEquals(first.generation, replacement.generation)
                    val replacementAttempt = audioAttempt(replacement)
                    assertTrue(replacementAttempt.incarnation > firstAttempt.incarnation)
                    assertNotEquals(first.json().getString("readyNonce"), replacement.json().getString("readyNonce"))
                    assertTrue(replacementMarkerUs > firstMarkerUs)
                    val replacementOwner = checkNotNull(readyOwners[replacementAttempt])
                    assertEquals(originUs, checkNotNull(outputByOwner[replacementOwner]?.format?.sourcePcmOriginUs))
                    assertTrue("Replacement Opus did not resume audio-led rendering: $statuses",
                        resumedFollow.await(5, TimeUnit.SECONDS))
                    return
                }
                if (scenario == Scenario.WITHDRAW) {
                    exceedSubmittedPcm.set(true)
                    awaitEvent { "event=AUDIO_PRESENTATION_MAPPING" in it && "generation=2 mapping=missing" in it }
                    assertTrue("Ordinary audio played after timing withdrawal", audioAfterWithdrawal.await(5, TimeUnit.SECONDS))
                    assertTrue("Video must wait despite usable output timestamps", waitingAfterLoss.await(5, TimeUnit.SECONDS))
                    assertFalse(checkNotNull(configurations.last()).estimatedSourceClock)
                    return
                }
                if (scenario == Scenario.PRESSURE) {
                    val session = control.first { it.type == Type.SESSION_ACCEPT }.session
                    recorder.grantConsent()
                    captureId = recorder.start("receiver", session, setOf("video.progress"), 10_000, 100)
                        .getString("captureId")
                }
                timestampAvailable.set(false)
                assertTrue("$codec did not wait for missing output timestamps: $statuses",
                    waitingAfterLoss.await(6, TimeUnit.SECONDS))
                if (boundedDecoder) {
                    val writtenAtHold = audioWrites.get()
                    assertTrue("No bounded admission wait was observed", admissionWaiting.await(6, TimeUnit.SECONDS))
                    if (scenario == Scenario.PRESSURE) {
                        assertTrue("Backpressure did not visibly end the experiment: $statuses",
                            holdFailure.await(6, TimeUnit.SECONDS))
                        assertTrue("The sibling audio progressed while video was held", audioWrites.get() > writtenAtHold)
                        assertTrue("Congestion did not reach the sender: $statuses",
                            terminalError.await(9, TimeUnit.SECONDS))
                        val failure = checkNotNull(failureDiagnostic.get())
                        assertEquals("CONGESTION", failure.code)
                        assertEquals(FailureOrigin.VIDEO, failure.origin)
                        assertEquals(FailureReason.QUEUE_PTS, failure.reason)
                        val pressure = checkNotNull(failure.pressure)
                        assertEquals(1, pressure.track)
                        assertEquals(QueueLimit.PTS, pressure.limit)
                        assertEquals(pressuredPts.get(), pressure.incomingPtsUs)
                        // TrackWorkerSchedulingTest verifies the exact boundary with a controlled clock.
                        assertTrue("Expected a bounded wait, not immediate pressure: $pressure", pressure.waitedMs > 0)

                        val capture = checkNotNull(captureId)
                        recorder.end(capture)
                        var after = 0L
                        var rejected: org.json.JSONObject? = null
                        do {
                            val page = recorder.fetch(capture, after, 32)
                            val records = page.getJSONArray("records")
                            for (i in 0 until records.length()) {
                                val metrics = records.getJSONObject(i).optJSONObject("data")?.optJSONObject("metrics")
                                if (metrics?.optString("videoStage") == "rejected") rejected = metrics
                            }
                            after = page.getString("nextAfterSeq").toLong()
                        } while (page.getBoolean("hasMore"))
                        val rejection = checkNotNull(rejected)
                        assertEquals(pressuredPts.get().toString(), rejection.getString("lastPtsUs"))
                        assertEquals("1", rejection.getString("count"))
                        assertEquals("1", rejection.getJSONObject("reasons").getString("capacity"))
                    } else {
                        assertTrue("Audio resumed but video did not render: $statuses", resumedFollow.await(6, TimeUnit.SECONDS))
                        assertTrue("The exact AU that met pressure never reached the decoder",
                            pressuredFrameDecoded.await(3, TimeUnit.SECONDS))
                        assertTrue("No successor decoded after the pressured AU",
                            laterFrameDecoded.await(3, TimeUnit.SECONDS))
                        assertEquals(1, decoderInputs[pressuredPts.get()])
                        assertEquals(1L, holdFailure.count)
                    }
                    val ready = control.filter { it.type == Type.STREAM_READY && it.track == 1 }
                    val videoStatuses = control.filter { it.type == Type.STATUS && it.json().optInt("track") == 1 }
                    val completed = videoStatuses.single { it.json().optString("state") == StreamRecoveryProtocol.COMPLETE }
                    assertEquals(1, ready.size)
                    assertEquals(ready.single().json().getInt("incarnation"), completed.json().getInt("incarnation"))
                    assertEquals(ready.single().generation, completed.json().getLong("generation"))
                    assertFalse(videoStatuses.any { it.json().optString("state") == StreamRecoveryProtocol.REQUEST })
                    return
                }
                if (codec == "raw") {
                    restartCapture.set(true)
                    awaitEvent { "event=AUDIO_PRESENTATION_MAPPING" in it && "generation=2 " in it }
                }
                measuringResume.set(true)
                timestampAvailable.set(true)
                assertTrue("$codec did not resume on audio: $statuses", resumedFollow.await(6, TimeUnit.SECONDS))
            } finally {
                producer.shutdownNow()
                sender.stop()
                thread.join(5000)
                if (scenario == Scenario.PRESSURE) {
                    captureId?.let { recorder.end(it) }
                    recorder.revoke()
                }
            }
            assertFalse(thread.isAlive)
        }
    }

    @Test(timeout = 25000) fun senderStreamsBothTracksToReceiverWithOutputProof() {
        val statuses = ConcurrentLinkedQueue<String>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        val streaming = CountDownLatch(1)
        val audioProof = CountDownLatch(1)
        val presented = CountDownLatch(1)
        val rendered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val producer = Executors.newSingleThreadScheduledExecutor()
        val keyframe = Executors.newSingleThreadExecutor()
        val keyframeSent = AtomicBoolean()
        val qualifiedPcmSeen = AtomicBoolean(true)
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
            sink.get().config(2, 1, CodecConfig.audio("raw", byteArrayOf()))
            producer.scheduleAtFixedRate({
                sink.get().packet(Wire.Message(Wire.AUDIO_PACKET, 0, session.get(), 2, 1,
                    System.nanoTime() / 1000, ByteArray(3840)))
            }, 0, 20, TimeUnit.MILLISECONDS)
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
        Mockito.doAnswer {
            diagnostics.add("keyframe requested")
            keyframe.execute {
                try {
                    if (audioProof.await(8, TimeUnit.SECONDS) && keyframeSent.compareAndSet(false, true)) {
                        sink.get().packet(Wire.Message(Wire.VIDEO_FRAME, 1, session.get(), 1, 1,
                            System.nanoTime() / 1000, WireTest.unhex("000000016588")))
                        diagnostics.add("keyframe submitted")
                    }
                } catch (e: Exception) {
                    diagnostics.add("keyframe: $e")
                }
            }
            null
        }.`when`(backend).requestKeyFrame()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            controlObservedForTests = { message, boundary ->
                if (boundary == "WRITTEN" && message.type == Type.STATUS &&
                    message.json().optString("state").startsWith("stream-recovery"))
                    diagnostics.add("receiver status: ${message.json()}")
                if (boundary == "WRITTEN" && message.type == Type.STATUS &&
                    message.json().optString("state") == "stream-recovery-complete" &&
                    message.json().optInt("track") == 2) audioProof.countDown()
            }, audioFactory = { format, clock, failed ->
                assertFalse("Unchecked sender must remain independent even with mutual capability", format.estimatedSourceClock)
                qualifiedPcmSeen.set(format.sourceClockQualified)
                testAudioPlayer(format, clock, failed, { PresentedAudio(presented) })
            }, videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder { rendered.countDown() }, generation)
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply {
                audio = true; audioCodec = "raw"
            }, ReceiverTarget("127.0.0.1", receiver.listeningPort),
                status = { statuses.add(it); if (it == "Streaming") streaming.countDown() },
                finished = { finished.countDown() }, diagnostic = { diagnostics.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend })
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val thread = Thread(sender, "receiver-sender-v4-av-test").apply { start() }
            try {
                assertTrue("audio output: statuses=$statuses diagnostics=$diagnostics", presented.await(8, TimeUnit.SECONDS))
                assertTrue("audio proof: statuses=$statuses diagnostics=$diagnostics", audioProof.await(8, TimeUnit.SECONDS))
                assertTrue("video streaming: statuses=$statuses diagnostics=$diagnostics", streaming.await(8, TimeUnit.SECONDS))
                assertTrue(rendered.await(1, TimeUnit.SECONDS))
                assertFalse("Ordinary RAW configuration must remain unqualified", qualifiedPcmSeen.get())
                // Audio proof was written before the video key, so Streaming is a control-read barrier.
                val field = SenderSession::class.java.getDeclaredField("v4Tracks").apply { isAccessible = true }
                assertTrue((field.get(sender) as SenderV4Tracks).isActive(2))
                producer.shutdownNow()
                sender.stop()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertFalse(statuses.toString(), statuses.any { it.startsWith("Error:") })
            } finally {
                producer.shutdownNow()
                keyframe.shutdownNow()
                sender.stop()
                thread.join(5000)
            }
            assertFalse(thread.isAlive)
        }
    }

    @Test(timeout = 20000) fun senderStreamsToReceiverAndStopsAfterRealRenderProof() {
        val statuses = ConcurrentLinkedQueue<String>()
        val diagnostics = ConcurrentLinkedQueue<String>()
        val streaming = CountDownLatch(1)
        val finished = CountDownLatch(1)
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
            null
        }.`when`(backend).start(Mockito.any(Settings::class.java) ?: Settings(), Mockito.anyLong(),
            Mockito.any(ScrcpyAdapter.Sink::class.java) ?: unusedSink)
        Mockito.doAnswer {
            sink.get().packet(Wire.Message(Wire.VIDEO_FRAME, 1, session.get(), 1, 1,
                System.nanoTime() / 1000, WireTest.unhex("000000016588")))
            null
        }.`when`(backend).requestKeyFrame()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
            bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, Decoder(), generation)
            }).use { receiver ->
            receiver.start()
            val sender = SenderSession(RuntimeEnvironment.getApplication(), Settings().apply { audio = false },
                ReceiverTarget("127.0.0.1", receiver.listeningPort),
                status = { statuses.add(it); if (it == "Streaming") streaming.countDown() },
                finished = { finished.countDown() }, diagnostic = { diagnostics.add(it) },
                mandatoryV4 = true, captureFactory = { _, _, _, _ -> backend })
            sender.projectionOwner = Mockito.mock(ProjectionOwner::class.java)
            val thread = Thread(sender, "receiver-sender-v4-test").apply { start() }
            try {
                assertTrue("statuses=$statuses diagnostics=$diagnostics", streaming.await(6, TimeUnit.SECONDS))
                sender.stop()
                assertTrue(finished.await(5, TimeUnit.SECONDS))
                assertFalse(statuses.toString(), statuses.any { it.startsWith("Error:") })
            } finally {
                sender.stop()
                thread.join(5000)
            }
            assertFalse(thread.isAlive)
        }
    }

    private class PresentedAudio(private val presented: CountDownLatch, private val paced: Boolean = false,
                                 private val hasTimestamp: () -> Boolean = { true },
                                 private val onWrite: () -> Unit = {}) : AudioOutput {
        private val frames = AtomicLong()
        private val playingSince = AtomicLong(Long.MAX_VALUE)
        override val underrunCount = 0
        override val playbackActive = true
        override fun play() { playingSince.compareAndSet(Long.MAX_VALUE, System.nanoTime()) }
        override fun pause() {}
        override fun write(samples: ShortArray, offset: Int, count: Int): Int {
            frames.addAndGet(count / 2L)
            if (count > 0) onWrite()
            return count
        }
        override fun timing(): AudioOutputTiming {
            val value = frames.get()
            val now = System.nanoTime()
            val startedAt = playingSince.get()
            val played = if (paced) ((now - startedAt).coerceAtLeast(0) * 48000 / 1_000_000_000)
                .coerceAtMost(value) else value
            if (played > 0) presented.countDown()
            if (!hasTimestamp()) return AudioOutputTiming(
                48000, 5760, value, played, played, null, AudioClockSource.HEAD_STALE)
            if (!paced) return AudioOutputTiming(48000, 5760, value, played, played, 0,
                AudioClockSource.TIMESTAMP, timestampAtNs = now, qualifiedTimestampFrames = played)
            // Repeat the same native observation between 40 ms advances, not the current poll time.
            val framesPerAdvance = 1920
            val nativeFrames = played / framesPerAdvance * framesPerAdvance
            if (nativeFrames == 0L) return AudioOutputTiming(
                48000, 5760, value, played, played, null, AudioClockSource.HEAD_WARMUP)
            val stamp = startedAt + nativeFrames * 1_000_000_000 / 48000
            val age = now - stamp
            return if (age <= AudioPosition.TIMESTAMP_VALID_NS)
                AudioOutputTiming(48000, 5760, value, played, played, age / 1000,
                    AudioClockSource.TIMESTAMP, timestampAtNs = stamp, qualifiedTimestampFrames = nativeFrames)
            else AudioOutputTiming(48000, 5760, value, played, played, age / 1000, AudioClockSource.HEAD_STALE)
        }
        override fun setSpeed(speed: Float) {}
        override fun close() {}
    }

    private class Decoder(private val capacity: Int = Int.MAX_VALUE,
                          private val onInput: (Long) -> Unit = {}, private val onRendered: () -> Unit = {}) : VideoDecoder {
        override val description = "integration decoder"
        override val supportsRenderedStatistics = true
        private val outputs = ConcurrentLinkedQueue<VideoOutput>()
        private var rendered: (Long, Long) -> Unit = { _, _ -> }
        private val outstanding = mutableMapOf<Int, Long>()
        private var nextIndex = 0
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { rendered = listener }
        override fun dequeueInput() = if (outstanding.size + outputs.size < capacity) 0 else -1
        override fun input(index: Int) = ByteBuffer.allocate(2048)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            onInput(ptsUs)
            outputs.add(VideoOutput(nextIndex++, ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { outstanding[it.index] = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            val pts = checkNotNull(outstanding.remove(index))
            if (renderAtNs != null) {
                onRendered()
                rendered(pts, System.nanoTime())
            }
        }
        override fun close() {}
    }
}
