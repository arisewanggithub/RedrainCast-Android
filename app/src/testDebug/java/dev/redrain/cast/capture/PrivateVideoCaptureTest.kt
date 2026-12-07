package dev.redrain.cast.capture

import android.content.ComponentName
import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFormat
import org.screencopy.receiver.media.VideoDecoder
import org.screencopy.receiver.media.VideoOutput
import org.screencopy.receiver.media.VideoPlayer
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.Message
import org.screencopy.receiver.protocol.ReceiverOptionProtocol
import org.screencopy.receiver.protocol.ReceiverOptions
import org.screencopy.receiver.protocol.Type
import org.screencopy.receiver.protocol.Wire
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrivateVideoCaptureTest {
    private lateinit var context: Context
    private lateinit var root: File
    private var owner = Any()
    private val token = "a".repeat(32)
    private fun nal(type: Int) = byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1, 42)
    private val format get() = VideoFormat("video/hevc", 640, 360,
        listOf(nal(32) + nal(33) + nal(34)), 30)

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        PrivateVideoCapture.initialize(context)
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        root = File(context.noBackupFilesDir, "encoded-capture")
    }

    @After fun cleanup() {
        PrivateVideoCapture.invalidate(owner)
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        command("delete")
    }

    private fun command(operation: String, issuedMs: Long = System.currentTimeMillis(),
        ticket: Boolean = true, commandToken: String = token): String {
        if (ticket) File(root, "command.json").writeText(JSONObject().put("token", commandToken)
            .put("operation", operation).put("issuedMs", issuedMs).put("durationMs", 1000).toString())
        val response = CompletableFuture<String>()
        PrivateVideoCapture.command(commandToken) { response.complete(it) }
        return response.get(3, TimeUnit.SECONDS)
    }

    private fun state() = JSONObject(File(root, "status.json").readText()).getString("state")

    @Test fun noTicketExpiredOptInAndNoActiveVideoCannotAuthorizeMedia() {
        assertEquals("PRIVATE_TICKET_REQUIRED", command("start", ticket = false))
        assertEquals("OPT_IN_EXPIRED", command("start", issuedMs = System.currentTimeMillis() - 11_000))
        assertFalse(File(root, "command.json").exists())
        assertEquals("NO_ACTIVE_VIDEO", command("start"))
        assertEquals("INVALID_TOKEN", command("start", commandToken = "../sample"))
        assertTrue(root.listFiles().orEmpty().none { it.extension == "mp4" })
    }

    @Test fun disabledIngressIsInertAndGenerationAndOwnerChangesFenceAnArmedSample() {
        val original = format
        PrivateVideoCapture.configure(owner, 5, 1, original) { true }
        PrivateVideoCapture.offer(owner, 5, 1, original, AccessUnit(0, nal(19), true))
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertTrue(root.listFiles().orEmpty().none { it.extension == "mp4" })
        assertEquals("OK", command("start"))
        // A different owner/session/generation or a copied configuration cannot feed the sample.
        for ((otherOwner, session, generation, otherFormat) in listOf(
            listOf(Any(), 5L, 1L, original), listOf(owner, 6L, 1L, original),
            listOf(owner, 5L, 2L, original), listOf(owner, 5L, 1L, original.copy()))) {
            PrivateVideoCapture.offer(otherOwner, session as Long, generation as Long,
                otherFormat as VideoFormat, AccessUnit(0, nal(19), true))
        }
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertTrue(root.listFiles().orEmpty().none { it.extension == "mp4" })
        PrivateVideoCapture.configure(owner, 5, 2, format) { true }
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("STREAM_CHANGED", state())
        assertTrue(root.listFiles().orEmpty().none { it.extension == "mp4" })
        assertEquals("OK", command("start"))
        PrivateVideoCapture.invalidate(Any())
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("WAITING_KEYFRAME_NO_REQUEST_AVAILABLE", state())
        PrivateVideoCapture.invalidate(owner)
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertEquals("STREAM_CHANGED", state())
    }

    @Test fun cancellationDeletesArtifactsAndCannotReusePrivateTicket() {
        PrivateVideoCapture.configure(owner, 5, 1, format) { true }
        assertEquals("OK", command("start"))
        assertEquals("PRIVATE_TICKET_REQUIRED", command("start", ticket = false))
        File(root, "sample-$token.partial.mp4").writeBytes(byteArrayOf(1, 2, 3))
        assertEquals("TOKEN_MISMATCH", command("delete", commandToken = "b".repeat(32)))
        assertTrue(File(root, "sample-$token.partial.mp4").exists())
        assertEquals("OK", command("cancel"))
        assertEquals("DELETED", state())
        assertTrue(root.listFiles().orEmpty().none { it.extension == "mp4" })
    }

    @Test fun processInitializationPurgesInterruptedAndUncollectedPrivateMedia() {
        File(root, "sample-$token.partial.mp4").writeBytes(byteArrayOf(1))
        File(root, "sample-$token.mp4").writeBytes(byteArrayOf(2))
        PrivateVideoCapture.initialize(context)
        PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }

    @Test fun onlyDebugShellPermissionAndPrivateProviderExposeControlNotPayload() {
        val receiver = context.packageManager.getReceiverInfo(
            ComponentName(context, CaptureControlReceiver::class.java), 0)
        assertTrue(receiver.exported)
        assertEquals("android.permission.DUMP", receiver.permission)
        val provider = context.packageManager.getProviderInfo(
            ComponentName(context, CaptureInitializer::class.java), 0)
        assertFalse(provider.exported)
        assertNull(CaptureInitializer().query(android.net.Uri.EMPTY, null, null, null, null))
    }

    @Test fun failedDeleteLogsOnlyAnErrorCodeAndBlocksNewCaptureUntilPurgeSucceeds() {
        PrivateVideoCapture.configure(owner, 5, 1, format) { true }
        assertEquals("OK", command("start"))
        val undeletable = File(root, "sample-$token.partial.mp4").apply { mkdir() }
        val child = File(undeletable, "private-content").apply { writeBytes(byteArrayOf(1)) }
        try {
            assertEquals("CLEANUP_FAILED", command("cancel"))
            assertEquals("CLEANUP_FAILED", state())
            assertEquals("CLEANUP_FAILED", command("start"))
            val logs = ShadowLog.getLogsForTag("PrivateVideoCapture")
            assertTrue(logs.isNotEmpty())
            assertTrue(logs.all { it.msg == "Private capture error: CLEANUP_FAILED" && it.throwable == null })
        } finally {
            child.delete()
            undeletable.delete()
        }
        assertEquals("OK", command("delete"))
        assertEquals("OK", command("start"))
        assertEquals("OK", command("cancel"))
    }

    @Test(timeout = 15_000) fun receiverSocketIngressActuallyFeedsTheArmedPredecodeCapture() {
        val received = CountDownLatch(1)
        val decoder = object : VideoDecoder {
            override val description = "Idle test decoder"
            override val supportsRenderedStatistics = true
            override fun dequeueInput() = -1
            override fun input(index: Int): ByteBuffer? = null
            override fun queueInput(index: Int, size: Int, ptsUs: Long, keyFrame: Boolean) {}
            override fun dequeueOutput(): VideoOutput? = null
            override fun releaseOutput(index: Int, renderAtNs: Long?) {}
            override fun close() {}
        }
        ReceiverServer.forProtocolTests("Receiver", discoveryEnabled = false,
            bindAddress = InetAddress.getLoopbackAddress(),
            videoFactory = { format, clock, failed, generation ->
                VideoPlayer(format, clock, failed, decoder, generation)
            }, afterMediaAdmission = { if (it == 1) received.countDown() }).use { server ->
            server.start()
            Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { control ->
                control.soTimeout = 3000
                Wire.write(control.outputStream, Message.json(Type.HELLO, JSONObject()
                    .put("role", "sender").put("versions", JSONArray().put(4)).put("name", "test")
                    .put("streamRecovery", true).put("streamRecoveryVersion", 2)
                    .put("videoClockVersion", 1)
                    .put("audioRecoveryCommitRevision", org.screencopy.receiver.protocol.AudioRecoveryCommit.REVISION)
                    .put("receiverOptions", ReceiverOptionProtocol.IMPLEMENTED.wireValue())))
                assertEquals(Type.HELLO, Wire.read(control.inputStream).type)
                val request = JSONObject("""{"video":{"codec":"h265","encoder":"","bitrate":8000000,"maxSize":1920,"maxFps":60,"displayId":0,"orientation":"0","crop":null,"codecOptions":""},"audio":{"enabled":false,"codec":"opus","encoder":"","bitrate":192000,"source":"output","codecOptions":""}}""")
                ReceiverOptionProtocol.apply(request, ReceiverOptions(videoQueueLimitMs = 250))
                Wire.write(control.outputStream, Message.json(Type.SESSION_REQUEST, request, 77))
                val accepted = Wire.read(control.inputStream)
                assertEquals(accepted.json().toString(), Type.SESSION_ACCEPT, accepted.type)
                Socket(InetAddress.getLoopbackAddress(), server.listeningPort).use { media ->
                    media.soTimeout = 3000
                    Wire.write(media.outputStream, Message.json(Type.HELLO, JSONObject()
                        .put("role", "media").put("channel", "video")
                        .put("token", accepted.json().getString("mediaToken")).put("incarnation", 1), 77))
                    assertEquals(Type.HELLO, Wire.read(media.inputStream).type)
                    val configuration = JSONObject().put("codec", "h265").put("width", 640).put("height", 360)
                        .put("incarnation", 1)
                        .put("csd", JSONArray().put(Base64.getEncoder().encodeToString(nal(32) + nal(33) + nal(34))))
                    Wire.write(media.outputStream, Message.json(Type.STREAM_CONFIG, configuration, 77, 1, 1))
                    val ready = Wire.read(control.inputStream)
                    assertEquals(ready.json().toString(), Type.STREAM_READY, ready.type)
                    assertEquals("OK", command("start"))
                    // CRA is valid incoming HEVC but unsupported as this feature's initial IDR.
                    // Its explicit capture failure proves the real socket tap fed the core, without native muxing.
                    Wire.write(media.outputStream, Message(Type.VIDEO_FRAME, session = 77,
                        track = 1, generation = 1, ptsUs = 1_000_000, flags = 1, payload = nal(21)))
                    assertTrue(received.await(3, TimeUnit.SECONDS))
                    PrivateVideoCapture.flushForTests().get(3, TimeUnit.SECONDS)
                    assertEquals("UNSUPPORTED_RANDOM_ACCESS", state())
                    Wire.write(control.outputStream, Message.json(Type.STOP, JSONObject().put("reason", "test"), 77))
                    assertEquals(Type.SESSION_END, Wire.read(control.inputStream).type)
                }
            }
        }
    }
}
