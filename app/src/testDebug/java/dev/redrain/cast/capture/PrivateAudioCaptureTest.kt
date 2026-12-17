package dev.redrain.cast.capture

import android.content.ComponentName
import android.content.Context
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.AudioFormat
import org.screencopy.receiver.media.AudioOutput
import org.screencopy.receiver.media.AudioOutputTiming
import org.screencopy.receiver.media.AudioClockSource
import org.screencopy.receiver.media.testAudioPlayer
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.net.MediaSockets
import org.screencopy.receiver.protocol.*
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrivateAudioCaptureTest {
    private lateinit var context: Context
    private lateinit var root: File
    private val owner = Any()
    private val token = "a".repeat(32)
    private val format = AudioFormat("pcm", 48000, 2, ByteArray(0))

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        PrivateAudioCapture.initialize(context)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        root = File(context.noBackupFilesDir, "audio-capture")
    }

    @After fun cleanup() {
        PrivateAudioCapture.invalidate(owner)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        command("delete")
    }

    private fun command(operation: String, ticket: Boolean = true, issued: Long = System.currentTimeMillis(),
        commandToken: String = token): String {
        if (ticket) File(root, "command.json").writeText(JSONObject().put("token", commandToken)
            .put("operation", operation).put("issuedMs", issued).put("durationMs", 1000).toString())
        val response = CompletableFuture<String>()
        PrivateAudioCapture.command(commandToken) { response.complete(it) }
        return response.get(3, TimeUnit.SECONDS)
    }

    private fun state() = JSONObject(File(root, "status.json").readText())
    private fun pcm(frames: Int, value: Byte = 7) = ByteArray(frames * 4) { value }
    private fun offer(pts: Long, bytes: ByteArray = pcm(480), owner: Any = this.owner,
        session: Long = 5, generation: Long = 1, format: AudioFormat = this.format) =
        PrivateAudioCapture.offer(owner, session, generation, format, AccessUnit(pts, bytes))

    @Test fun optInIsPrivateAndUnsupportedCodecsAreExplicit() {
        assertEquals("PRIVATE_TICKET_REQUIRED", command("start", ticket = false))
        assertEquals("OPT_IN_EXPIRED", command("start", issued = System.currentTimeMillis() - 11_000))
        assertEquals("NO_ACTIVE_AUDIO", command("start"))
        assertEquals("INVALID_TOKEN", command("start", commandToken = "../sample"))
        for (codec in listOf("opus", "aac")) {
            PrivateAudioCapture.configure(owner, 5, 1, format.copy(codec = codec)) { true }
            assertEquals("UNSUPPORTED_CODEC", command("start"))
        }
        val receiver = context.packageManager.getReceiverInfo(
            ComponentName(context, AudioCaptureControlReceiver::class.java), 0)
        assertTrue(receiver.exported)
        assertEquals("android.permission.DUMP", receiver.permission)
        assertFalse(root.listFiles().orEmpty().any { it.extension == "wav" })
    }

    @Test fun disabledIngressIsInertAndOwnerSessionGenerationAndFormatFenceCapture() {
        PrivateAudioCapture.configure(owner, 5, 1, format) { true }
        offer(0)
        assertTrue(root.listFiles().orEmpty().none { it.extension == "wav" })
        assertEquals("OK", command("start"))
        offer(0, owner = Any()); offer(0, session = 6); offer(0, generation = 2)
        offer(0, format = format.copy())
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("WAITING_PACKET", state().getString("state"))
        PrivateAudioCapture.configure(owner, 5, 2, format) { true }
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("STREAM_CHANGED", state().getString("state"))
        assertTrue(root.listFiles().orEmpty().none { it.extension == "wav" })
    }

    @Test fun recoveryContinuesCaptureAcrossGenerationAndFormatReconfiguration() {
        PrivateAudioCapture.configure(owner, 5, 1, format) { true }
        assertEquals("OK", command("start"))
        offer(1_000_000)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("RECORDING", state().getString("state"))
        val replacementFormat = format.copy()
        PrivateAudioCapture.recover(owner, 5, 3, replacementFormat) { true }
        offer(1_010_000)
        offer(1_020_000, format = replacementFormat, generation = 3)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("RECORDING", state().getString("state"))
        PrivateAudioCapture.recover(owner, 5, 3, replacementFormat) { true }
        offer(1_990_000, format = replacementFormat, generation = 3)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("COMPLETE", state().getString("state"))
        assertEquals(3, state().getInt("packets"))
        assertEquals(46_560, state().getInt("silenceFrames"))
    }

    @Test fun failedStartStatusDoesNotLeaveCaptureArmedOrBlockRetry() {
        PrivateAudioCapture.configure(owner, 5, 1, format) { true }
        val status = File(root, "status.json").apply { mkdir() }
        try {
            assertEquals("CONTROL_FAILED", command("start"))
            assertTrue(root.listFiles().orEmpty().none { it.extension == "wav" })
            assertFalse(File(root, "status.new").exists())
        } finally {
            status.delete()
        }
        assertEquals("OK", command("start"))
        assertEquals("WAITING_PACKET", state().getString("state"))
        assertEquals(0, state().getInt("packets"))
        offer(1_000_000)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("RECORDING", state().getString("state"))
        assertEquals(1, state().getInt("packets"))
        assertEquals("OK", command("cancel"))
    }

    @Test fun rawPacketsBecomeAPlayableWavWithExactSamplesAndSilenceForPtsGaps() {
        PrivateAudioCapture.configure(owner, 5, 1, format) { true }
        assertEquals("OK", command("start"))
        for (index in 0 until 50) offer(100_000L + index * 10_000L, pcm(480, index.toByte()))
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        for (index in 51 until 100) offer(100_000L + index * 10_000L, pcm(480, index.toByte()))
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("COMPLETE", state().getString("state"))
        assertEquals(480, state().getInt("silenceFrames"))
        assertEquals(99, state().getInt("packets"))
        val file = File(root, "sample-$token.wav")
        val bytes = file.readBytes()
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("WAVE", String(bytes, 8, 4))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(2, header.getShort(22).toInt())
        assertEquals(48000, header.getInt(24))
        assertEquals(192000, header.getInt(28))
        assertEquals(4, header.getShort(32).toInt())
        assertEquals(16, header.getShort(34).toInt())
        assertEquals(192000, header.getInt(40))
        assertEquals(bytes.size - 8, header.getInt(4))
        assertEquals(7, bytes[44 + 7 * 1920].toInt())
        assertTrue(bytes.copyOfRange(44 + 50 * 1920, 44 + 51 * 1920).all { it == 0.toByte() })
        assertEquals(51, bytes[44 + 51 * 1920].toInt())
        assertEquals("OK", command("delete"))
        assertFalse(file.exists())
    }

    @Test fun cancellationAndProcessStartupRemovePartialAndCompletedAudio() {
        PrivateAudioCapture.configure(owner, 5, 1, format) { true }
        assertEquals("OK", command("start"))
        File(root, "sample-$token.partial.wav").writeBytes(byteArrayOf(1))
        assertEquals("TOKEN_MISMATCH", command("delete", commandToken = "b".repeat(32)))
        assertEquals("OK", command("cancel"))
        assertEquals("DELETED", state().getString("state"))
        assertTrue(root.listFiles().orEmpty().none { it.extension == "wav" })
        File(root, "sample-$token.wav").writeBytes(byteArrayOf(2))
        PrivateAudioCapture.initialize(context)
        PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test fun boundedIngressAndBadPacketsFailWithoutBlockingOrWritingFinalFiles() {
        val sink = object : AudioSampleSink {
            override fun start(format: AudioFormat) {}
            override fun write(bytes: ByteArray, offset: Int, length: Int) {}
            override fun silence(frames: Int) {}
            override fun finish() {}
            override fun discard() {}
        }
        val sample = PcmAudioSample(1_000_000, 0, format, sink, queuePackets = 1)
        sample.offer(AccessUnit(0, pcm(1)), 1)
        sample.offer(AccessUnit(1, pcm(1)), 2)
        sample.pump(3)
        assertEquals("QUEUE_OVERFLOW", sample.result)
        val invalid = PcmAudioSample(1_000_000, 0, format, sink)
        invalid.offer(AccessUnit(0, byteArrayOf(1)), 1)
        invalid.pump(2)
        assertEquals("UNALIGNED_PCM", invalid.result)
    }

    @Test(timeout = 15_000) fun socketIngressFeedsPrivateAudioBeforePlaybackAdmission() {
        val received = CountDownLatch(1)
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            bindAddress = InetAddress.getLoopbackAddress(),
            audioFactory = { format, clock, failed ->
                testAudioPlayer(format, clock, failed, { object : AudioOutput {
                    override val underrunCount = 0
                    override fun play() {}
                    override fun pause() {}
                    override fun write(samples: ShortArray, offset: Int, count: Int) = count
                    override fun timing() = AudioOutputTiming(48000, 5760, 0, 0, 0, null,
                        AudioClockSource.HEAD_UNAVAILABLE)
                    override fun setSpeed(speed: Float) {}
                    override fun close() {}
                } })
            }, afterMediaAdmission = { if (it == 2) received.countDown() }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 3000
                Wire.write(control.outputStream, Message.json(Type.HELLO,
                    V4Fixtures.hello("sender", "test").put("audioOnlyVersion", 1)))
                assertEquals(Type.HELLO, Wire.read(control.inputStream).type)
                val request = JSONObject("""{"video":{"enabled":false,"codec":"h264","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":0,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":true,"codec":"raw","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(audioQueueLimitMs = 250), false, true)
                Wire.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 77))
                val accepted = Wire.read(control.inputStream)
                assertEquals(accepted.json().toString(), Type.SESSION_ACCEPT, accepted.type)
                MediaSockets.attach(server, accepted).use { media ->
                    media.write(Message.json(Type.STREAM_CONFIG, JSONObject().put("codec", "raw")
                        .put("sampleRate", 48000).put("channels", 2).put("sampleFormat", "s16le")
                        .put("csd", org.json.JSONArray()), 77, 2, 1))
                    assertEquals(Type.STREAM_READY, Wire.read(control.inputStream).type)
                    assertEquals("OK", command("start"))
                    Wire.write(media.audio.outputStream, Message(Type.AUDIO_PACKET, session = 77,
                        track = 2, generation = 1, ptsUs = 1_000_000, payload = pcm(480)))
                    assertTrue(received.await(3, TimeUnit.SECONDS))
                    PrivateAudioCapture.flushForTests().get(3, TimeUnit.SECONDS)
                    assertEquals(1, state().getInt("packets"))
                    Wire.write(control.outputStream, Message.json(Type.STOP, JSONObject().put("reason", "test"), 77))
                    assertEquals(Type.SESSION_END, V4Fixtures.expect(control, Type.SESSION_END).type)
                }
            }
        }
    }
}
