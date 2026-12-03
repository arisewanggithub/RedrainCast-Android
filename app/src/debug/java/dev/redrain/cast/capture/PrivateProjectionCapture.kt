package dev.redrain.cast.capture

import android.content.Context
import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.GLES20
import dev.screencopy.sender.CaptureDisplay
import dev.screencopy.sender.ProjectionInventory
import dev.screencopy.sender.Settings
import dev.screencopy.sender.VideoRotation
import dev.screencopy.sender.VideoSize
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One opt-in frame, never connected to network diagnostics. All storage runs off the GL thread. */
internal object PrivateProjectionCapture {
    internal class Request(val owner: Any, val token: String) {
        val claimed = AtomicBoolean()
    }
    private val owner = AtomicReference<Any?>()
    private val active = AtomicReference<Request?>()
    private val writer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "private-projection-snapshot").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private lateinit var root: File
    private var initializationError: String? = null
    private val retention = CaptureRetention(::purge, ::status, { action ->
        val expiry = writer.schedule({ action() }, 120, TimeUnit.SECONDS)
        AutoCloseable { expiry.cancel(false) }
    }, { code -> android.util.Log.e("PrivateProjectionCapture", "Private capture error: $code") })

    fun attach(renderer: Any) { owner.set(renderer) }

    fun detach(renderer: Any) {
        owner.compareAndSet(renderer, null)
        active.get()?.takeIf { it.owner === renderer }?.let { request ->
            writer.execute { finish(request, "STREAM_CHANGED") }
        }
    }

    fun claim(renderer: Any): Request? = active.get()?.takeIf {
        it.owner === renderer && owner.get() === renderer && it.claimed.compareAndSet(false, true)
    }

    fun initialize(context: Context) {
        root = File(context.noBackupFilesDir, "projection-capture")
        writer.execute {
            initializationError = try {
                if (!root.exists() && !root.mkdir()) throw CaptureFailure("CLEANUP_FAILED")
                if (root.listFiles()?.map { it.delete() }?.any { !it } != false)
                    throw CaptureFailure("CLEANUP_FAILED")
                retention.purge()
                null
            } catch (_: Exception) {
                retention.noteCleanupFailure()
                "CLEANUP_FAILED"
            }
        }
    }

    fun command(token: String, reply: (String) -> Unit) {
        if (!PrivateVideoCapture.validToken(token)) { reply("INVALID_TOKEN"); return }
        writer.execute {
            val result = try {
                initializationError?.let { throw CaptureFailure(it) }
                val ticket = File(root, "command.json")
                if (!ticket.isFile || ticket.length() > 1024) throw CaptureFailure("PRIVATE_TICKET_REQUIRED")
                val request = try { JSONObject(ticket.readText()) } finally {
                    if (!ticket.delete()) throw CaptureFailure("CLEANUP_FAILED")
                }
                if (request.optString("token") != token) throw CaptureFailure("PRIVATE_TICKET_REQUIRED")
                if (System.currentTimeMillis() - request.getLong("issuedMs") !in 0..10_000)
                    throw CaptureFailure("OPT_IN_EXPIRED")
                when (request.getString("operation")) {
                    "start" -> {
                        if (active.get() != null) throw CaptureFailure("BUSY")
                        val renderer = owner.get() ?: throw CaptureFailure("NO_ACTIVE_PROJECTION")
                        retention.purge()
                        val capture = Request(renderer, token)
                        status(token, "WAITING_FRAME")
                        active.set(capture)
                        writer.schedule({ finish(capture, "FRAME_TIMEOUT") }, 10, TimeUnit.SECONDS)
                    }
                    "delete", "cancel" -> {
                        val capture = active.get()
                        if (capture != null && capture.token != token ||
                            capture == null && retention.token != token)
                            throw CaptureFailure("TOKEN_MISMATCH")
                        active.compareAndSet(capture, null)
                        if (capture != null) retention.completed(token, "CANCELLED")
                        retention.purge()
                        status(token, "DELETED")
                    }
                    else -> throw CaptureFailure("INVALID_OPERATION")
                }
                "OK"
            } catch (error: Exception) { (error as? CaptureFailure)?.code ?: "CONTROL_FAILED" }
            reply(result)
        }
    }

    fun snapshot(request: Request, context: Context, source: CaptureDisplay, settings: Settings,
        output: VideoSize, timeNs: Long, matrix: FloatArray, coordinates: FloatArray,
        viewport: IntArray, drawInput: () -> Unit) {
        if (active.get() !== request || owner.get() !== request.owner) return
        try {
            require(source.width in 1..4096 && source.height in 1..4096 &&
                output.width in 1..4096 && output.height in 1..4096 &&
                source.width.toLong() * source.height + output.width.toLong() * output.height <= 8_000_000)
            val metadata = JSONObject().put("timestampNs", timeNs).put("ptsUs", timeNs / 1000)
                .put("geometryTraceToken", GeometryTrace.token ?: "INACTIVE")
                .put("rendererOwnerId", System.identityHashCode(request.owner))
                .put("processId", android.os.Process.myPid())
                .put("source", displayJson(source)).put("encoderWidth", output.width).put("encoderHeight", output.height)
                .put("rotationDegrees", VideoRotation.degrees(settings, source))
                .put("fullscreen", settings.fullscreen)
                .put("crop", JSONArray(listOf(settings.cropX, settings.cropY, settings.cropWidth, settings.cropHeight)))
                .put("surfaceTextureMatrix", JSONArray(matrix.toList()))
                .put("cropRotationUv", JSONArray(coordinates.toList())).put("viewport", JSONArray(viewport.toList()))
                .put("inputInterpretation", "OES image sampled full-frame with SurfaceTexture matrix; no application crop/rotation")
                .put("inputDimensions", "requested default buffer size; actual producer buffer dimensions are not observable via GLES2")
                .put("pngOrigin", "top-left")
            val actualViewport = IntArray(4)
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, actualViewport, 0)
            metadata.put("glViewport", JSONArray(actualViewport.toList()))
            val surfaceWidth = IntArray(1)
            val surfaceHeight = IntArray(1)
            val eglDisplay = EGL14.eglGetCurrentDisplay()
            val eglSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            val surfaceKnown = EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, surfaceWidth, 0) &&
                EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, surfaceHeight, 0)
            metadata.put("eglSurface", if (surfaceKnown)
                JSONArray(listOf(surfaceWidth[0], surfaceHeight[0])) else "UNAVAILABLE")
            metadata.put("glScissorEnabled", GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST))
            val scissor = IntArray(4)
            GLES20.glGetIntegerv(GLES20.GL_SCISSOR_BOX, scissor, 0)
            metadata.put("glScissorBox", JSONArray(scissor.toList()))
            try { metadata.put("observedDisplay", displayJson(ProjectionInventory.displays(context).displays.single())) }
            catch (_: Exception) { metadata.put("observedDisplay", "UNAVAILABLE") }
            val before = System.nanoTime()
            GeometryTrace.event(request.owner, "sender.snapshot.begin", ptsUs = timeNs / 1000)
            val encoded = readPixels(output.width, output.height)
            val input = readInput(source.width, source.height, drawInput)
            metadata.put("readbackDurationNs", System.nanoTime() - before)
            GeometryTrace.event(request.owner, "sender.snapshot.end", ptsUs = timeNs / 1000)
            writer.execute {
                if (active.get() !== request) return@execute
                try {
                    writeProjectionPng(source.width, source.height, input, File(root, "sample-${request.token}-input.png"))
                    writeProjectionPng(output.width, output.height, encoded, File(root, "sample-${request.token}-output.png"))
                    File(root, "sample-${request.token}-metadata.json").writeText(metadata.toString(2))
                    finish(request, if (owner.get() === request.owner) "COMPLETE" else "STREAM_CHANGED")
                } catch (_: Exception) { finish(request, "WRITE_FAILED") }
            }
        } catch (_: Exception) { writer.execute { finish(request, "READBACK_FAILED") } }
        finally {
            // Diagnostic GL errors must not poison the next normal frame's error check.
            for (attempt in 0 until 8) if (GLES20.glGetError() == GLES20.GL_NO_ERROR) break
        }
    }

    private fun displayJson(source: CaptureDisplay) = JSONObject().put("id", source.id)
        .put("width", source.width).put("height", source.height).put("rotation", source.rotation)
        .put("naturalWidth", source.naturalWidth).put("naturalHeight", source.naturalHeight)

    private fun readPixels(width: Int, height: Int): ByteBuffer =
        ByteBuffer.allocateDirect(width * height * 4).apply {
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, this)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
            rewind()
        }

    private fun readInput(width: Int, height: Int, draw: () -> Unit): ByteBuffer {
        val framebuffer = IntArray(1)
        val texture = IntArray(1)
        val previousFramebuffer = IntArray(1)
        val previousTexture = IntArray(1)
        val previousViewport = IntArray(4)
        val scissorEnabled = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, previousFramebuffer, 0)
        GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, previousTexture, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, previousViewport, 0)
        try {
            GLES20.glGenTextures(1, texture, 0)
            check(texture[0] != 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glGenFramebuffers(1, framebuffer, 0)
            check(framebuffer[0] != 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texture[0], 0)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR &&
                GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE)
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            draw()
            return readPixels(width, height)
        } finally {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, previousFramebuffer[0])
            GLES20.glViewport(previousViewport[0], previousViewport[1], previousViewport[2], previousViewport[3])
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previousTexture[0])
            if (scissorEnabled) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
            GLES20.glDeleteFramebuffers(1, framebuffer, 0)
            GLES20.glDeleteTextures(1, texture, 0)
        }
    }

    private fun finish(request: Request, result: String) {
        if (!active.compareAndSet(request, null)) return
        if (result != "COMPLETE") {
            try { retention.purge() }
            catch (_: Exception) { retention.completed(request.token, "CLEANUP_FAILED"); return }
        }
        retention.completed(request.token, result)
    }

    private fun purge() {
        val files = root.listFiles() ?: throw CaptureFailure("CLEANUP_FAILED")
        var failed = false
        for (file in files.filter { it.name.startsWith("sample-") || it.name == "status.new" }) {
            try { Files.deleteIfExists(file.toPath()) } catch (_: Exception) { failed = true }
        }
        if (failed) throw CaptureFailure("CLEANUP_FAILED")
    }

    private fun status(token: String, state: String) {
        val temp = File(root, "status.new")
        temp.writeText(JSONObject().put("token", token).put("state", state).toString())
        Files.move(temp.toPath(), File(root, "status.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun flushForTests() = writer.submit {}
}

internal fun writeProjectionPng(width: Int, height: Int, rgba: ByteBuffer, file: File) {
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        rgba.position((height - 1 - y) * width * 4)
        for (x in 0 until width) {
            val r = rgba.get().toInt() and 255
            val g = rgba.get().toInt() and 255
            val b = rgba.get().toInt() and 255
            val a = rgba.get().toInt() and 255
            pixels[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    // Explicit ARGB values avoid platform-dependent native Bitmap byte order.
    val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    try {
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally { bitmap.recycle() }
}
