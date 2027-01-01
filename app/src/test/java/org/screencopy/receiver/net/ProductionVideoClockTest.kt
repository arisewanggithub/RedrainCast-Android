package org.screencopy.receiver.net

import android.view.Surface
import dev.redrain.cast.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.AudioOutput
import org.screencopy.receiver.media.testAudioPlayer
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.V4Fixtures
import org.screencopy.receiver.protocol.VideoClockProtocol
import org.screencopy.receiver.protocol.OptionalFeatureProtocol
import org.screencopy.receiver.protocol.HdrVideoColor
import org.screencopy.receiver.protocol.ReceiveCapabilities
import org.screencopy.receiver.protocol.Wire
import org.screencopy.receiver.protocol.WireV4
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ProductionVideoClockTest {
    private val experimentalAudio = (BuildConfig.DEBUG && BuildConfig.VIRTUAL_AUDIO_EXPERIMENT) ||
        BuildConfig.HYBRID_AUDIO_EXPERIMENT

    @Test(timeout = 30_000) fun windowsCodecFeaturesNegotiateWithoutDiagnosticsAndRecheckOutputAtRequest() {
        assumeFalse("Windows v2 is not offered by experimental audio routes", experimentalAudio)
        val av1 = VideoClockProtocol.WINDOWS_AV1_SDR
        val hdr = VideoClockProtocol.WINDOWS_HEVC_HDR10
        data class Case(val codec: String, val color: Boolean = false, val av1Decoder: Boolean = true,
            val nativeHdr: Boolean = true, val surface: Boolean = true, val hdrOffer: Boolean = true,
            val windowsOffer: Boolean = true, val offered: Set<String> = setOf(av1, hdr),
            val loseOutput: Boolean = false, val accept: Boolean = true,
            val timingOffer: Int = 2, val timingSelection: Int = 2)
        for (case in listOf(
            Case("av1"), Case("h265", color = true), Case("h264"), Case("h265"),
            Case("av1", offered = emptySet(), accept = false),
            Case("av1", av1Decoder = false, accept = false),
            Case("h265", color = true, nativeHdr = false, accept = false),
            Case("h265", color = true, surface = false, accept = false),
            Case("h265", color = true, hdrOffer = false, accept = false),
            Case("h265", color = true, loseOutput = true, accept = false),
            Case("av1", windowsOffer = false, accept = false),
            Case("h264", timingOffer = 1, accept = false),
            Case("h264", timingSelection = 1, accept = false)
        )) {
            val live = java.util.concurrent.atomic.AtomicBoolean(true)
            ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
                receiveCapabilities = { ReceiveCapabilities(true, case.nativeHdr && live.get(), hdrToSdr = true) },
                nativeHdrSurfaceAvailable = { case.surface && live.get() },
                windowsAv1DecoderAvailable = { case.av1Decoder }).use { server ->
                server.start()
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                    control.soTimeout = 3000
                    val offer = JSONObject("""{"role":"sender","name":"Windows fixture","versions":[4],
                        "streamRecovery":true,"streamRecoveryVersion":2,"videoClockVersion":1,
                        "audioRecoveryCommitRevision":2,
                        "receiverOptions":{"version":1,"supported":["videoQueueLimitMs","audioQueueLimitMs"]}}""")
                    if (case.windowsOffer) offer.put("windowsEstimatedAudioLedPresentationVersion", case.timingOffer)
                    if (case.hdrOffer) offer.put("hdrVideoVersion", 1)
                    OptionalFeatureProtocol.apply(offer, case.offered)
                    WireV4.write(control.outputStream, Message.json(Type.HELLO, offer))
                    val hello = WireV4.read(control.inputStream)
                    assertEquals(Type.HELLO, hello.type)
                    val expected = buildSet {
                        if (case.windowsOffer && case.timingOffer == 2 && case.av1Decoder && av1 in case.offered) add(av1)
                        if (case.windowsOffer && case.timingOffer == 2 && case.hdrOffer &&
                            case.nativeHdr && case.surface && hdr in case.offered) add(hdr)
                    }
                    assertEquals(case.toString(), expected, OptionalFeatureProtocol.supported(hello.json()))
                    assertFalse(hello.json().has("liveDiagnostics"))
                    if (case.loseOutput) live.set(false)
                    val request = JSONObject("""{
                        "video":{"codec":"${case.codec}","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,
                            "displayId":0,"orientation":"0","crop":null,"codecOptions":""},
                        "audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""},
                        "receiverOptions":{"version":1,"videoQueueLimitMs":250,"audioQueueLimitMs":250},
                        "videoClock":{"version":1,"mode":"audio-led","sourceTiming":"windows-wgc-process-loopback-estimated-pcm-v${case.timingSelection}"}
                    }""")
                    if (case.color) request.put("videoColor", HdrVideoColor().json())
                    WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 19))
                    val reply = WireV4.read(control.inputStream)
                    if (case.accept) {
                        assertEquals(case.toString(), Type.SESSION_ACCEPT, reply.type)
                        assertEquals(setOfNotNull(when {
                            case.codec == "av1" -> av1
                            case.color -> hdr
                            else -> null
                        }), OptionalFeatureProtocol.supported(reply.json()))
                        assertEquals(case.color, reply.json().has("videoColor"))
                        if (case.color) assertEquals(HdrVideoColor(), HdrVideoColor.parse(reply.json().getJSONObject("videoColor")))
                        assertFalse(reply.json().has("sessionTelemetry"))
                    } else {
                        assertTrue("$case: ${reply.type}", reply.type in setOf(Type.ERROR, Type.REJECT))
                        assertEquals("UNSUPPORTED_CONFIG", reply.json().getString("code"))
                        assertFalse(reply.json().has("optionalFeatures"))
                    }
                }
            }
        }
    }

    @Test(timeout = 15_000) fun productionReceiverAcknowledgesImplementedVideoClock() {
        ReceiverServer("Receiver", Mockito.mock(Surface::class.java), { _, _ -> },
            { _, _ -> }, {}, port = 0).apply {
            // Keep the production constructor under test without broadcasting on the host LAN.
            ReceiverServer::class.java.getDeclaredField("discoveryEnabled").apply { isAccessible = true }
                .setBoolean(this, false)
        }.use { server ->
            server.start()
            val capability = "windowsEstimatedAudioLedPresentationVersion"
            fun exchange(customize: (JSONObject) -> Unit): Message =
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { owner ->
                    owner.soTimeout = 3000
                    val hello = JSONObject().put("role", "sender")
                        .put("versions", JSONArray().put(4)).put("name", "test")
                        .put("streamRecovery", true).put("streamRecoveryVersion", StreamRecoveryProtocol.VERSION)
                        .put("videoClockVersion", VideoClockProtocol.VERSION)
                        .put("audioRecoveryCommitRevision", org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION)
                    customize(hello)
                    Wire.write(owner.outputStream, Message.json(Type.HELLO, hello))
                    Wire.read(owner.inputStream)
                }
            val reply = exchange {}
            assertEquals(Type.HELLO, reply.type)
            assertEquals(VideoClockProtocol.VERSION, reply.json().getInt("videoClockVersion"))
            assertFalse(reply.json().has(capability))
            val windows = exchange { it.put(capability, 2) }.json()
            if (experimentalAudio) assertFalse(windows.has(capability))
            else assertEquals(2, windows.getInt(capability))
            assertFalse(exchange { it.put(capability, 1) }.json().has(capability))
            for (missing in listOf("versions", "audioRecoveryCommitRevision", "streamRecovery",
                "streamRecoveryVersion", "videoClockVersion")) {
                val rejected = exchange { it.put(capability, 2).remove(missing) }
                assertEquals(Type.ERROR, rejected.type)
                assertFalse(rejected.json().has(capability))
            }
            val malformed = exchange { it.put(capability, "2") }
            assertEquals(if (experimentalAudio) Type.HELLO else Type.ERROR, malformed.type)
            assertFalse(malformed.json().has(capability))
        }
    }

    @Test(timeout = 15_000) fun missingWindowsCodedOriginIsRejectedBeforeReadyOrDecoderCreation() {
        exerciseWindowsCodedAudio(missingOrigin = true)
    }

    @Test(timeout = 15_000) fun invalidWindowsBootstrapDisablesOnlyAudio() {
        exerciseWindowsCodedAudio(missingOrigin = false)
    }

    @Test(timeout = 15_000) fun windowsCommitAttemptTimeoutPermitsRetryUntilAggregateExpires() {
        exerciseWindowsCodedAudio(missingOrigin = false, attemptTimeout = true)
    }

    @Test(timeout = 15_000) fun queuedWindowsReadyIsCancelledBeforeExpiredWriteClaim() {
        exerciseWindowsCodedAudio(missingOrigin = false, readyExpiry = true)
    }

    private fun exerciseWindowsCodedAudio(missingOrigin: Boolean, attemptTimeout: Boolean = false,
                                          readyExpiry: Boolean = false) {
        assumeFalse("Windows v2 is not offered by experimental audio routes", experimentalAudio)
        val constructions = AtomicInteger()
        val reader = AtomicReference<Thread>()
        val writer = AtomicReference<Thread>()
        val baseTime = AtomicLong(1_000)
        val readerTime = AtomicLong()
        val retired = CountDownLatch(1)
        val readyCancelled = CountDownLatch(1)
        val readyWrites = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            validateRequest = { if (attemptTimeout) reader.set(Thread.currentThread()) },
            timeMilliseconds = {
                if (!attemptTimeout && !readyExpiry) System.nanoTime() / 1_000_000
                else if (readyExpiry && Thread.currentThread() === writer.get()) 11_000
                else if (Thread.currentThread() === reader.get() && readerTime.get() != 0L) readerTime.get()
                else baseTime.get()
            },
            configurationBoundaryForTests = { stage, _, _ ->
                if (attemptTimeout && stage == "v4-config-prepared") baseTime.compareAndSet(1_000, 3_000)
            },
            beforeTrackPollForTests = { if (readyExpiry) writer.set(Thread.currentThread()) },
            controlObservedForTests = { message, boundary ->
                if (message.type == Type.STREAM_READY && boundary == "CANCELLED") readyCancelled.countDown()
            },
            v4ControlWriteForTests = { target, message ->
                if (message.type == Type.STREAM_READY) readyWrites.incrementAndGet()
                WireV4.write(target.outputStream, message)
            },
            v4RetiredForTests = { track, incarnation -> if (track == 2 && incarnation == 1) retired.countDown() },
            audioFactory = { format, clock, failed ->
            constructions.incrementAndGet()
            check(!missingOrigin) { "Malformed Windows CONFIG reached audio construction" }
            testAudioPlayer(format, clock, failed, { Mockito.mock(AudioOutput::class.java) },
                opusFactory = { Mockito.mock(org.screencopy.receiver.media.OpusPacketDecoder::class.java) })
        }).use { server ->
            server.start()
            fun socket() = Socket(InetAddress.getLoopbackAddress(), server.listeningPort).apply { soTimeout = 5000 }
            socket().use { control ->
                val offer = JSONObject("""{"role":"sender","name":"Windows fixture","versions":[4],
                    "streamRecovery":true,"streamRecoveryVersion":2,"videoClockVersion":1,
                    "audioRecoveryCommitRevision":2,"windowsEstimatedAudioLedPresentationVersion":2,
                    "receiverOptions":{"version":1,"supported":["videoQueueLimitMs","audioQueueLimitMs"]}}""")
                WireV4.write(control.outputStream, Message.json(Type.HELLO, offer))
                val hello = WireV4.read(control.inputStream)
                assertEquals(2, hello.json().getInt("windowsEstimatedAudioLedPresentationVersion"))
                val request = JSONObject("""{
                    "video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,
                        "displayId":0,"orientation":"0","crop":null,"codecOptions":""},
                    "audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""},
                    "receiverOptions":{"version":1,"videoQueueLimitMs":250,"audioQueueLimitMs":250},
                    "videoClock":{"version":1,"mode":"audio-led","sourceTiming":"windows-wgc-process-loopback-estimated-pcm-v2"}
                }""")
                WireV4.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 19))
                val accept = WireV4.read(control.inputStream)
                assertEquals(Type.SESSION_ACCEPT, accept.type)
                fun configAudio(lane: Socket, incarnation: Int) {
                    val attach = JSONObject().put("role", "media").put("channel", "audio")
                        .put("token", accept.json().getString("mediaToken")).put("incarnation", incarnation)
                    WireV4.write(lane.outputStream, Message.json(Type.HELLO, attach, 19))
                    assertEquals(Type.HELLO, WireV4.read(lane.inputStream).type)
                    val config = dev.screencopy.sender.CodecConfig.audio("opus", java.util.Base64.getDecoder().decode("T3B1c0hlYWQBAjgBgLsAAAAAAA=="))
                        .put("audioRecovery", "deferred-v1").put("incarnation", incarnation)
                    if (!missingOrigin) config.put("estimatedSourcePcmOriginUs", "5000007")
                    WireV4.write(lane.outputStream, Message.json(Type.STREAM_CONFIG, config, 19, 2, 1))
                }
                fun commitAudio(incarnation: Int, bootstrap: String) {
                    val ready = V4Fixtures.expect(control, Type.STREAM_READY)
                    val commit = JSONObject().put("incarnation", incarnation)
                        .put("readyNonce", ready.json().getString("readyNonce"))
                        .put("recoveryPtsUs", "4956007").put("bootstrap", bootstrap)
                    WireV4.write(control.outputStream, Message.json(Type.AUDIO_RECOVERY_COMMIT, commit, 19, 2, 1))
                }
                fun assertAudioError(code: String, incarnation: Int) {
                    val error = V4Fixtures.expect(control, Type.ERROR).json()
                    assertEquals(code, error.getString("code"))
                    assertFalse(error.getBoolean("fatal"))
                    assertEquals(2, error.getInt("track"))
                    assertEquals(incarnation, error.getInt("incarnation"))
                    assertEquals(incarnation, constructions.get())
                    WireV4.write(control.outputStream,
                        Message.json(Type.PING, JSONObject().put("nonce", 9), 19))
                    assertEquals(9, V4Fixtures.expect(control, Type.PONG).json().getInt("nonce"))
                }
                socket().use { lane ->
                    configAudio(lane, 1)
                    if (missingOrigin) {
                        val error = V4Fixtures.expect(control, Type.ERROR)
                        assertEquals("UNSUPPORTED_CONFIG", error.json().getString("code"))
                        assertEquals(0, constructions.get())
                    } else if (readyExpiry) {
                        check(readyCancelled.await(2, TimeUnit.SECONDS))
                        assertEquals(0, readyWrites.get())
                    } else if (attemptTimeout) {
                        // Only the control reader sees the deadline, so maintenance cannot retire first.
                        readerTime.set(11_000)
                        commitAudio(1, "initial")
                        assertEquals(-1, lane.inputStream.read())
                        check(retired.await(2, TimeUnit.SECONDS))
                        baseTime.set(4_000)
                        socket().use { replacement ->
                            configAudio(replacement, 2)
                            readerTime.set(13_000)
                            commitAudio(2, "initial")
                            assertAudioError("TIMEOUT", 2)
                        }
                    } else {
                        commitAudio(1, "midstream")
                        assertAudioError("AUDIO_FAILED", 1)
                    }
                }
            }
        }
    }
}
