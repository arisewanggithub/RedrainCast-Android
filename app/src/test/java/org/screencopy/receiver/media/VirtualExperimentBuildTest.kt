package org.screencopy.receiver.media

import dev.redrain.cast.BuildConfig
import android.media.AudioFormat as PlatformAudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import dev.redrain.cast.diagnostics.DiagnosticError
import dev.redrain.cast.diagnostics.DiagnosticRecorder
import dev.redrain.cast.diagnostics.SessionTelemetryProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.AudioRecoveryCommit
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ReceiverOptions
import org.screencopy.receiver.protocol.StreamRecoveryProtocol
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.V4Fixtures
import org.screencopy.receiver.protocol.VideoClockProtocol
import org.screencopy.receiver.protocol.WireV4
import org.screencopy.receiver.protocol.ReceiverOptionCapabilities
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class VirtualExperimentBuildTest {
    @Test fun ordinaryDebugUsesNormalClockByDefault() {
        assumeTrue(BuildConfig.DEBUG && !BuildConfig.HYBRID_AUDIO_EXPERIMENT)
        assertNull(PlaybackClock().currentUs())
    }

    @Test fun ordinaryDebugUsesPlatformOutputByDefault() {
        assumeTrue(BuildConfig.DEBUG && !BuildConfig.VIRTUAL_AUDIO_EXPERIMENT &&
            !BuildConfig.HYBRID_AUDIO_EXPERIMENT)
        assertPlatformOutput()
    }

    @Test fun hybridUsesPhysicalOutput() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.HYBRID_AUDIO_EXPERIMENT)
        assertPlatformOutput()
    }

    @Test fun estimatedAudioLedIsNegotiatedOnlyOnTheOrdinaryReceiverRoute() {
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { socket ->
                socket.soTimeout = 3000
                val hello = V4Fixtures.hello("sender", "test")
                VideoClockProtocol.offerEstimatedAudioLed(hello)
                WireV4.write(socket.outputStream, Message.json(Type.HELLO, hello))
                val response = V4Fixtures.expect(socket, Type.HELLO)
                assertEquals(!BuildConfig.VIRTUAL_AUDIO_EXPERIMENT && !BuildConfig.HYBRID_AUDIO_EXPERIMENT,
                    VideoClockProtocol.estimatedAudioLedSupported(response.json()))
            }
        }
    }

    private fun assertPlatformOutput() {
        val track = Mockito.mock(AudioTrack::class.java)
        Mockito.`when`(track.state).thenReturn(AudioTrack.STATE_INITIALIZED)
        Mockito.`when`(track.sampleRate).thenReturn(48000)
        Mockito.`when`(track.channelCount).thenReturn(2)
        Mockito.`when`(track.audioFormat).thenReturn(PlatformAudioFormat.ENCODING_PCM_16BIT)
        Mockito.`when`(track.bufferSizeInFrames).thenReturn(240)
        Mockito.`when`(track.bufferCapacityInFrames).thenReturn(240)
        Mockito.`when`(track.playState).thenReturn(AudioTrack.PLAYSTATE_STOPPED)
        Mockito.`when`(track.playbackParams).thenReturn(PlaybackParams().setSpeed(1f).setPitch(1f)
            .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_FAIL))
        Mockito.mockStatic(AudioTrack::class.java).use { platform ->
            platform.`when`<Int> {
                AudioTrack.getMinBufferSize(48000, PlatformAudioFormat.CHANNEL_OUT_STEREO,
                    PlatformAudioFormat.ENCODING_PCM_16BIT)
            }.thenReturn(512)
            Mockito.mockConstruction(AudioTrack.Builder::class.java,
                Mockito.withSettings().defaultAnswer(Mockito.RETURNS_SELF),
                { builder, _ -> Mockito.`when`(builder.build()).thenReturn(track) }).use {
                val player = AudioPlayer(AudioFormat("pcm", 48000, 2, byteArrayOf()), PlaybackClock(),
                    { _, _ -> }, resamplerFactory = { _, channels -> IdentityPcmResampler(channels) }, prepareThread = {})
                try {
                    val field = AudioPlayer::class.java.getDeclaredField("output").apply { isAccessible = true }
                    assertTrue(field.get(player) is PlatformAudioOutput)
                    assertFalse(player.decoderDescription.contains("virtual discard"))
                } finally {
                    player.close()
                }
                Mockito.verify(track).release()
            }
        }
    }

    @Test fun experimentUsesVirtualFactoryAndRejectsReceiverCapture() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
        val format = AudioFormat("pcm", 48000, 2, byteArrayOf())
        val player = AudioPlayer(format, PlaybackClock(), { _, _ -> },
            resamplerFactory = { _, channels -> IdentityPcmResampler(channels) }, prepareThread = {})
        try {
            val field = AudioPlayer::class.java.getDeclaredField("output").apply { isAccessible = true }
            assertTrue(field.get(player) is VirtualDiscardAudioOutput)
            assertTrue(player.decoderDescription.contains("virtual discard"))
        } finally {
            player.close()
        }
        val recorder = DiagnosticRecorder()
        val error = assertThrows(DiagnosticError::class.java) {
            recorder.start("receiver", null, setOf("session"), 10000, 1000)
        }
        assertEquals("UNSUPPORTED_FLAG", error.code)
        val admittedError = assertThrows(DiagnosticError::class.java) {
            recorder.startAdmittedReceiver(1, setOf("session"), System.nanoTime() + 1_000_000_000,
                1000, AtomicBoolean(true))
        }
        assertEquals("UNSUPPORTED_FLAG", admittedError.code)
    }

    @Test fun receiverDoesNotAdvertisePhysicalTelemetryOrProxy() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
        ReceiverServer.forProtocolTests("Receiver", supportsPlaybackStatistics = true).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { socket ->
                socket.soTimeout = 3000
                val hello = V4Fixtures.hello("sender", "test")
                    .put("sessionTelemetry", SessionTelemetryProtocol.capability())
                    .put("diagProxy", JSONObject().put("version", 2))
                    .put("receiverOptions", ReceiverOptionCapabilities(true).wireValue())
                WireV4.write(socket.outputStream, Message.json(Type.HELLO, hello))
                val response = WireV4.read(socket.inputStream).json()
                assertFalse(response.has("sessionTelemetry"))
                assertFalse(response.has("diagProxy"))
                assertFalse(response.has("receiverOptions"))
                assertTrue(response.optBoolean("streamRecovery"))
            }
        }
    }

    @Test fun armedReceiverProxyIsRejectedRatherThanSilentlyDowngraded() {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
        ReceiverServer.forProtocolTests("Receiver").use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { socket ->
                socket.soTimeout = 3000
                val offer = JSONObject().put("session", "41").put("pairId", "test")
                    .put("armGeneration", "1").put("receiverFlags", JSONArray().put("session"))
                    .put("durationMs", 10000).put("samplePeriodMs", 1000)
                val hello = V4Fixtures.hello("sender", "test")
                    .put("diagProxy", JSONObject().put("version", 2).put("offer", offer))
                WireV4.write(socket.outputStream, Message.json(Type.HELLO, hello))
                val result = WireV4.read(socket.inputStream)
                assertEquals(Type.ERROR, result.type)
                assertEquals("UNSUPPORTED_CONFIG", result.json().getString("code"))
                assertTrue(result.json().getString("message").contains("virtual audio"))
            }
        }
    }

    @Test(timeout = 30000)
    fun v4VirtualDiscardAcceptsDeferredCommitAndFencesRetiredOwner() {
        exerciseVirtualV4Audio(compressed = true)
    }

    @Test(timeout = 30000)
    fun v4VirtualDiscardAcceptsRawPcmAndFencesRetiredOwner() {
        exerciseVirtualV4Audio(compressed = false)
    }

    private fun exerciseVirtualV4Audio(compressed: Boolean) {
            assumeTrue(BuildConfig.DEBUG && BuildConfig.VIRTUAL_AUDIO_EXPERIMENT)
            val session = 492L
            val players = LinkedBlockingQueue<AudioPlayer>()
            val outputs = LinkedBlockingQueue<VirtualDiscardAudioOutput>()
            val retired = LinkedBlockingQueue<Pair<Int, Int>>()
            val failures = ConcurrentLinkedQueue<String>()
            val rendered = LinkedBlockingQueue<Long>()
            val decodes = AtomicInteger()
            var finalOutput: VirtualDiscardAudioOutput? = null
            val server = ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4,
                bindAddress = InetAddress.getLoopbackAddress(), discoveryEnabled = false,
                onFailure = { failures.add(it.code) },
                v4RetiredForTests = { track, incarnation -> retired.add(track to incarnation) },
                videoFactory = { format, clock, failed, generation ->
                    VideoPlayer(format, clock, failed, VirtualTestVideoDecoder(rendered), generation)
                },
                audioFactory = { format, clock, failed ->
                    AudioPlayer(format, clock, failed,
                        opusFactory = {
                            object : OpusPacketDecoder {
                                override fun decode(packet: ByteArray): ShortArray {
                                    decodes.incrementAndGet()
                                    return ShortArray(1920)
                                }
                                override fun close() {}
                            }
                        },
                        resamplerFactory = { _, channels -> IdentityPcmResampler(channels) },
                        prepareThread = {}
                    ).also { player ->
                        players.add(player)
                        outputs.add(virtualOutput(player))
                    }
                })
            server.use {
                    server.start()
                    Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                        control.soTimeout = 5000
                        fun send(message: Message) = WireV4.write(control.outputStream, message)
                        send(Message.json(Type.HELLO, V4Fixtures.hello("sender", "virtual-test")))
                        V4Fixtures.expect(control, Type.HELLO)
                        val request = JSONObject("""{"video":{"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""},"videoClock":{"version":1,"mode":"independent"}}""")
                        if (!compressed) request.getJSONObject("audio").put("codec", "raw")
                        ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250,
                            audioQueueLimitMs = 250), videoEnabled = true, audioEnabled = true)
                        send(Message.json(Type.SESSION_REQUEST, request, session))
                        val token = V4Fixtures.expect(control, Type.SESSION_ACCEPT).json().getString("mediaToken")
                        val peers = mutableListOf<Socket>()
                        try {
                            fun attach(track: Int, incarnation: Int): Socket =
                                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).also { lane ->
                                    peers.add(lane)
                                    lane.soTimeout = 5000
                                    WireV4.write(lane.outputStream, Message.json(Type.HELLO, JSONObject()
                                        .put("role", "media").put("channel", if (track == 1) "video" else "audio")
                                        .put("token", token)
                                        .put("incarnation", incarnation), session))
                                    V4Fixtures.expect(lane, Type.HELLO)
                                }
                            fun configure(audio: Socket, incarnation: Int) {
                                val config = if (compressed) {
                                    val head = "OpusHead".toByteArray() +
                                        byteArrayOf(1, 2, 0x38, 1, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
                                    dev.screencopy.sender.CodecConfig.audio("opus", head)
                                        .put("audioRecovery", AudioRecoveryCommit.MODE)
                                } else JSONObject().put("codec", "raw").put("sampleRate", 48000)
                                    .put("channels", 2).put("sampleFormat", "s16le").put("csd", JSONArray())
                                config.put("incarnation", incarnation)
                                WireV4.write(audio.outputStream, Message.json(Type.STREAM_CONFIG, config, session, 2, 1))
                            }
                            fun stageCommit(audio: Socket, ready: Message, incarnation: Int, marker: Long) {
                                if (!compressed) {
                                    WireV4.write(audio.outputStream, Message(Type.AUDIO_PACKET, session, 2, 1,
                                        marker, 0, ByteArray(3840)))
                                    return
                                }
                                val beforeCommit = decodes.get()
                                WireV4.write(audio.outputStream, Message(Type.AUDIO_PACKET, session, 2, 1, marker, 0,
                                    byteArrayOf(0xf8.toByte(), 1, 2)))
                                assertEquals(beforeCommit, decodes.get())
                                send(Message.json(Type.AUDIO_RECOVERY_COMMIT, JSONObject()
                                    .put("incarnation", incarnation)
                                    .put("readyNonce", ready.json().getString("readyNonce"))
                                    .put("recoveryPtsUs", marker.toString())
                                    .put("bootstrap", if (incarnation == 1) "initial" else "midstream"),
                                    session, 2, 1))
                                for (index in 1..9) WireV4.write(audio.outputStream,
                                    Message(Type.AUDIO_PACKET, session, 2, 1, marker + index * 20_000L, 0,
                                        byteArrayOf(0xf8.toByte(), 1, 2)))
                            }

                            val video = attach(1, 1)
                            WireV4.write(video.outputStream, Message.json(Type.STREAM_CONFIG, JSONObject()
                                .put("codec", "h264").put("width", 640).put("height", 360)
                                .put("csd", JSONArray().put("AAAAAWdkACg=")).put("incarnation", 1),
                                session, 1, 1))
                            V4Fixtures.expect(control, Type.STREAM_READY)
                            val videoPts = System.nanoTime() / 1000
                            WireV4.write(video.outputStream, Message(Type.VIDEO_FRAME, session, 1, 1, videoPts, 1,
                                byteArrayOf(0, 0, 0, 1, 0x65)))
                            assertEquals(StreamRecoveryProtocol.KEY, V4Fixtures.readControl(control).json().getString("state"))
                            assertEquals(StreamRecoveryProtocol.COMPLETE, V4Fixtures.readControl(control).json().getString("state"))
                            assertEquals(videoPts, rendered.poll(3, TimeUnit.SECONDS))

                            val first = attach(2, 1)
                            configure(first, 1)
                            V4Fixtures.expect(control, Type.STREAM_READY)
                            val firstMarker = System.nanoTime() / 1000
                            val firstPlayer = checkNotNull(players.poll(1, TimeUnit.SECONDS))
                            val firstOutput = checkNotNull(outputs.poll(1, TimeUnit.SECONDS))
                            assertTrue(firstPlayer.decoderDescription.contains("virtual discard"))
                            assertFalse(firstPlayer.supportsAudibleProof())
                            assertTrue(firstOutput.timing().virtualDiscard)
                            assertEquals(0L, firstOutput.timing().submittedFrames)

                            val second = attach(2, 2)
                            configure(second, 2)
                            val secondReady = V4Fixtures.expect(control, Type.STREAM_READY)
                            assertEquals(2 to 1, retired.poll(3, TimeUnit.SECONDS))
                            assertTrue(isClosed(firstOutput))

                            firstPlayer.onFirstSubmitted(firstMarker)
                            stageCommit(second, secondReady, 2, firstMarker + 200_000L)
                            val secondComplete = V4Fixtures.expect(control, Type.STATUS).json()
                            assertEquals(StreamRecoveryProtocol.COMPLETE, secondComplete.getString("state"))
                            assertEquals(2, secondComplete.getInt("incarnation"))
                            if (compressed)
                                assertEquals((firstMarker + 200_000L).toString(), secondComplete.getString("audioPtsUs"))
                            else assertTrue(secondComplete.getString("audioPtsUs").toLong() >= firstMarker + 200_000L)
                            if (compressed) assertEquals(secondReady.json().getString("readyNonce"),
                                secondComplete.getString("readyNonce"))
                            else assertFalse(secondComplete.has("readyNonce"))

                            val secondPlayer = checkNotNull(players.poll(1, TimeUnit.SECONDS))
                            val secondOutput = checkNotNull(outputs.poll(1, TimeUnit.SECONDS))
                            finalOutput = secondOutput
                            assertTrue(secondPlayer.decoderDescription.contains("virtual discard"))
                            assertVirtualPcmWasAccepted(secondPlayer, secondOutput)
                            if (compressed) assertTrue(decodes.get() > 0)
                            assertFalse(isClosed(secondOutput))
                            assertTrue(failures.toString(), failures.isEmpty())
                            send(Message.json(Type.STOP, JSONObject().put("reason", "test"), session))
                            assertEquals(Type.SESSION_END, V4Fixtures.expect(control, Type.SESSION_END).type)
                        } finally {
                            peers.forEach(Socket::close)
                        }
                    }
                }
            assertTrue(isClosed(checkNotNull(finalOutput)))
    }

    private fun assertVirtualPcmWasAccepted(player: AudioPlayer, output: VirtualDiscardAudioOutput) {
        assertTrue(output.timing().virtualDiscard)
        assertTrue(output.timing().submittedFrames > 0)
        assertNull(output.timing().qualifiedTimestampFrames)
        assertNull(player.audioStatistics)
    }

    private fun virtualOutput(player: AudioPlayer): VirtualDiscardAudioOutput =
        AudioPlayer::class.java.getDeclaredField("output").apply { isAccessible = true }
            .get(player) as VirtualDiscardAudioOutput

    private fun isClosed(output: VirtualDiscardAudioOutput): Boolean =
        VirtualDiscardAudioOutput::class.java.getDeclaredField("closed").apply { isAccessible = true }
            .getBoolean(output)

    private class VirtualTestVideoDecoder(private val rendered: LinkedBlockingQueue<Long>) : VideoDecoder {
        override val description = "virtual experiment test decoder"
        override val supportsRenderedStatistics = true
        private val outputs = LinkedBlockingQueue<VideoOutput>()
        private var listener: (Long, Long) -> Unit = { _, _ -> }
        private var pts = 0L
        override fun renderedStatistics(listener: (Long, Long) -> Unit) { this.listener = listener }
        override fun dequeueInput() = 0
        override fun input(index: Int) = ByteBuffer.allocate(1024)
        override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {
            outputs.add(VideoOutput(0, ptsUs, size, 0))
        }
        override fun dequeueOutput(): VideoOutput? = outputs.poll()?.also { pts = it.ptsUs }
        override fun releaseOutput(index: Int, renderAtNs: Long?) {
            if (renderAtNs != null) {
                rendered.add(pts)
                listener(pts, System.nanoTime())
            }
        }
        override fun close() {}
    }
}
