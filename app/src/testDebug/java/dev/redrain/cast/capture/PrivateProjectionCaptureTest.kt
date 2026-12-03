package dev.redrain.cast.capture

import android.content.ComponentName
import android.graphics.BitmapFactory
import android.graphics.Color
import android.opengl.EGL14
import android.opengl.GLES20
import dev.screencopy.sender.CaptureDisplay
import dev.screencopy.sender.Settings
import dev.screencopy.sender.VideoSize
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrivateProjectionCaptureTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val owner = Any()
    private val token = "c".repeat(32)
    private lateinit var root: File

    @Before fun setup() {
        PrivateProjectionCapture.initialize(context)
        flush()
        root = File(context.noBackupFilesDir, "projection-capture")
    }

    @After fun cleanup() {
        PrivateProjectionCapture.detach(owner)
        flush()
        command("delete")
    }

    private fun flush() = PrivateProjectionCapture.flushForTests().get(3, TimeUnit.SECONDS)

    private fun command(operation: String, ticket: Boolean = true,
        issuedMs: Long = System.currentTimeMillis(), value: String = token): String {
        if (ticket) File(root, "command.json").writeText(JSONObject().put("token", value)
            .put("operation", operation).put("issuedMs", issuedMs).toString())
        val result = CompletableFuture<String>()
        PrivateProjectionCapture.command(value) { result.complete(it) }
        return result.get(3, TimeUnit.SECONDS)
    }

    private fun state() = JSONObject(File(root, "status.json").readText()).getString("state")

    @Test fun privateTicketExpiryAndActiveProjectionAreAllRequired() {
        assertEquals("PRIVATE_TICKET_REQUIRED", command("start", ticket = false))
        assertEquals("OPT_IN_EXPIRED", command("start", issuedMs = System.currentTimeMillis() - 11_000))
        assertFalse(File(root, "command.json").exists())
        assertEquals("NO_ACTIVE_PROJECTION", command("start"))
        assertEquals("INVALID_TOKEN", command("start", ticket = false, value = "../invalid"))
        val info = context.packageManager.getReceiverInfo(
            ComponentName(context, ProjectionControlReceiver::class.java), 0)
        assertTrue(info.exported)
        assertEquals("android.permission.DUMP", info.permission)
    }

    @Test fun explicitRequestIsOneFrameOnlyAndFencedByRendererIdentity() {
        PrivateProjectionCapture.attach(owner)
        assertNull(PrivateProjectionCapture.claim(owner))
        assertEquals("OK", command("start"))
        assertEquals("PRIVATE_TICKET_REQUIRED", command("start", ticket = false))
        assertEquals("BUSY", command("start"))
        assertNull(PrivateProjectionCapture.claim(Any()))
        assertNotNull(PrivateProjectionCapture.claim(owner))
        assertNull(PrivateProjectionCapture.claim(owner))
        PrivateProjectionCapture.detach(Any())
        assertEquals("WAITING_FRAME", state())
        PrivateProjectionCapture.detach(owner)
        flush()
        assertEquals("STREAM_CHANGED", state())
    }

    @Test fun cancellationDeletesBothStagesAndRejectsLateFrameCompletion() {
        PrivateProjectionCapture.attach(owner)
        assertEquals("OK", command("start"))
        val request = checkNotNull(PrivateProjectionCapture.claim(owner))
        File(root, "sample-$token-input.png").writeBytes(byteArrayOf(1))
        File(root, "sample-$token-output.png").writeBytes(byteArrayOf(2))
        assertEquals("TOKEN_MISMATCH", command("delete", value = "d".repeat(32)))
        assertEquals("OK", command("delete"))
        PrivateProjectionCapture.snapshot(request, context,
            CaptureDisplay(0, "test", 16, 16, 0, 1), Settings(), VideoSize(16, 16), 1,
            FloatArray(16), FloatArray(8), IntArray(4)) { fail("Cancelled snapshot drew input") }
        flush()
        assertEquals("DELETED", state())
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("sample-") })
    }

    @Test fun oversizedReadbackFailsClosedWithoutDrawingOrKeepingPartialMedia() {
        PrivateProjectionCapture.attach(owner)
        assertEquals("OK", command("start"))
        val request = checkNotNull(PrivateProjectionCapture.claim(owner))
        File(root, "sample-$token-input.png").writeBytes(byteArrayOf(1))
        PrivateProjectionCapture.snapshot(request, context,
            CaptureDisplay(0, "test", 8192, 8192, 0, 1), Settings(), VideoSize(16, 16), 1,
            FloatArray(16), FloatArray(8), IntArray(4)) { fail("Oversized snapshot drew input") }
        flush()
        assertEquals("READBACK_FAILED", state())
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("sample-") })
    }

    @Test fun failedDeleteRetainsTokenForRetryAndBlocksNewCollection() {
        PrivateProjectionCapture.attach(owner)
        assertEquals("OK", command("start"))
        val folder = File(root, "sample-$token-input.png").apply { mkdir() }
        val child = File(folder, "private").apply { writeBytes(byteArrayOf(1)) }
        try {
            assertEquals("CLEANUP_FAILED", command("delete"))
            assertEquals("CLEANUP_FAILED", command("start"))
        } finally {
            child.delete()
            folder.delete()
        }
        assertEquals("OK", command("delete"))
        assertEquals("OK", command("start"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pngPreservesRgbaChannelsAndConvertsBottomUpReadbackToTopLeftOrigin() {
        val bytes = byteArrayOf(
            -1, 0, 0, -1, 0, -1, 0, -1,
            0, 0, -1, -1, -1, -1, -1, -1)
        val file = File(root, "sample-$token-input.png")
        writeProjectionPng(2, 2, ByteBuffer.wrap(bytes), file)
        val bitmap = checkNotNull(BitmapFactory.decodeFile(file.path))
        try {
            assertEquals(Color.BLUE, bitmap.getPixel(0, 0))
            assertEquals(Color.WHITE, bitmap.getPixel(1, 0))
            assertEquals(Color.RED, bitmap.getPixel(0, 1))
            assertEquals(Color.GREEN, bitmap.getPixel(1, 1))
        } finally { bitmap.recycle() }
    }

    @Test fun failedOffscreenAllocationCannotDrawIntoTheEncoderDefaultFramebuffer() {
        PrivateProjectionCapture.attach(owner)
        assertEquals("OK", command("start"))
        val request = checkNotNull(PrivateProjectionCapture.claim(owner))
        var drawn = false
        Mockito.mockStatic(EGL14::class.java).use {
            Mockito.mockStatic(GLES20::class.java).use { gl ->
                gl.`when`<Unit> {
                    GLES20.glGenTextures(Mockito.eq(1), Mockito.any(IntArray::class.java), Mockito.eq(0))
                }.thenAnswer { call -> call.getArgument<IntArray>(1)[0] = 1; null }
                // Framebuffer allocation returns zero, but the default framebuffer is complete.
                gl.`when`<Int> { GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) }
                    .thenReturn(GLES20.GL_FRAMEBUFFER_COMPLETE)
                PrivateProjectionCapture.snapshot(request, context,
                    CaptureDisplay(0, "test", 16, 16, 0, 1), Settings(), VideoSize(16, 16), 1,
                    FloatArray(16), FloatArray(8), IntArray(4)) { drawn = true }
                gl.verify {
                    GLES20.glGenFramebuffers(Mockito.eq(1), Mockito.any(IntArray::class.java), Mockito.eq(0))
                }
            }
        }
        flush()
        assertFalse(drawn)
        assertEquals("READBACK_FAILED", state())
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("sample-") })
    }
}
