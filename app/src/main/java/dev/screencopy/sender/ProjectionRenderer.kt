package dev.screencopy.sender

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import dev.redrain.cast.MediaThreadDiagnostic
import dev.redrain.cast.MediaThreadRole
import dev.redrain.cast.BuildConfig
import dev.redrain.cast.capture.PrivateProjectionCapture
import dev.redrain.cast.capture.GeometryTrace
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun awaitGpuCleanup(
    post: (() -> Unit) -> Boolean,
    cleanup: () -> Unit,
    quit: () -> Unit,
    join: () -> Unit
) {
    val done = CountDownLatch(1)
    var failure: Throwable? = null
    if (!post {
        try { cleanup() } catch (e: Throwable) { failure = e }
        finally {
            try { quit() } catch (e: Throwable) {
                if (failure == null) failure = e else if (failure !== e) failure?.addSuppressed(e)
            } finally { done.countDown() }
        }
    }) throw IOException("Capture GPU cleanup could not be scheduled")
    // The capture worker owns the output until this completes. Its caller has a bounded join.
    var interrupted = false
    while (true) try { done.await(); break } catch (_: InterruptedException) { interrupted = true }
    while (true) try { join(); break } catch (_: InterruptedException) { interrupted = true }
    if (interrupted) Thread.currentThread().interrupt()
    failure?.let { throw IOException("Capture GPU cleanup failed", it) }
}

/** GPU-only normalization into an authoritative fixed-natural encoder raster. */
internal class ProjectionRenderer(
    private val context: Context, private val output: Surface, private val size: VideoSize,
    private val settings: Settings,
    initialSource: CaptureDisplay = ProjectionInventory.displays(context).displays.single(),
    private val onFrame: (Long, Int) -> Unit = { _, _ -> },
    private val frameTrace: VideoFrameTrace? = null,
    private val fail: (Exception) -> Unit
) : Closeable {
    private val thread = HandlerThread("projection-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val closed = AtomicBoolean()
    private var closeAttempted = false
    private var closeFailure: Exception? = null
    private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var texture = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var input: Surface? = null
    private var source = initialSource
    private var lastFrame = 0L
    private val matrix = FloatArray(16)
    private fun floats(values: FloatArray) = ByteBuffer.allocateDirect(values.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }
    private val vertices = floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))

    fun start(): Surface {
        val done = CountDownLatch(1)
        var failure: Exception? = null
        if (!handler.post {
            try { initialize() } catch (e: Throwable) { failure = IOException("GPU initialization failed", e) }
            finally { done.countDown() }
        }) throw IOException("CAPTURE_FAILED: GPU initialization could not be scheduled")
        if (!done.await(10, TimeUnit.SECONDS)) throw IOException("CAPTURE_FAILED: GPU capture initialization timed out")
        failure?.let { throw IOException("CAPTURE_FAILED: GPU capture initialization failed", it) }
        return checkNotNull(input)
    }

    private fun initialize() {
        MediaThreadDiagnostic.report(MediaThreadRole.VIDEO)
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) { "EGL initialization failed" }
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, EGL14.EGL_NONE), 0, configs, 0, 1, count, 0) && count[0] > 0) { "Recordable EGL config unavailable" }
        eglContext = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        window = EGL14.eglCreateWindowSurface(display, configs[0], output, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT && window != EGL14.EGL_NO_SURFACE &&
            EGL14.eglMakeCurrent(display, window, window, eglContext)) { "Encoder EGL Surface unavailable" }
        val vertex = shader(GLES20.GL_VERTEX_SHADER,
            "attribute vec4 p; attribute vec4 uv; uniform mat4 m; varying vec2 t; void main(){gl_Position=p;t=(m*uv).xy;}")
        val fragment = shader(GLES20.GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 t; uniform samplerExternalOES s; void main(){gl_FragColor=texture2D(s,t);}")
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex); GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex); GLES20.glDeleteShader(fragment)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "GPU capture program link failed" }
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0); texture = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        surfaceTexture = SurfaceTexture(texture).apply {
            if (BuildConfig.DEBUG) GeometryTrace.event(this@ProjectionRenderer, "sender.buffer.initial.begin", source.width, source.height)
            setDefaultBufferSize(source.width, source.height)
            if (BuildConfig.DEBUG) GeometryTrace.event(this@ProjectionRenderer, "sender.buffer.initial.end", source.width, source.height)
            setOnFrameAvailableListener({ if (!closed.get()) try { draw() } catch (e: Exception) {
                if (closed.compareAndSet(false, true)) fail(IOException("CAPTURE_FAILED: GPU capture failed", e))
            } }, handler)
        }
        input = Surface(checkNotNull(surfaceTexture))
        if (BuildConfig.DEBUG) PrivateProjectionCapture.attach(this)
    }

    fun postResize(action: () -> Unit): Boolean {
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.buffer.resize.post")
        return handler.post { action() }
    }

    fun resizeOnGl(updated: CaptureDisplay) {
        check(Looper.myLooper() === handler.looper) { "Capture buffer resize requires the GL thread" }
        check(!closed.get()) { "Capture GPU is closed" }
        DisplayInventory(listOf(updated)).validate(settings)
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.buffer.resize.begin", updated.width, updated.height, updated.rotation ?: -1)
        checkNotNull(surfaceTexture).setDefaultBufferSize(updated.width, updated.height)
        source = updated
        if (BuildConfig.DEBUG) GeometryTrace.event(this, "sender.buffer.resize.end", updated.width, updated.height, updated.rotation ?: -1)
    }

    private fun draw() {
        frameTrace?.record(VideoFrameStage.CAPTURE_CALLBACK)
        val image = checkNotNull(surfaceTexture)
        image.updateTexImage()
        val time = image.timestamp
        frameTrace?.record(VideoFrameStage.CAPTURE_ACQUIRED, time / 1000)
        if (!frameDue(time, lastFrame, settings.maxFps)) {
            frameTrace?.record(VideoFrameStage.CAPTURE_FILTERED, time / 1000)
            return
        }
        lastFrame = time
        image.getTransformMatrix(matrix)
        if (BuildConfig.DEBUG) GeometryTrace.senderFrame(this, source.width, source.height,
            source.rotation ?: -1, time / 1000, matrix)
        val plan = ProjectionTransform.coordinates(settings, source)
        val coordinates = floats(plan.first)
        val ratio = plan.second
        val outRatio = size.width.toFloat() / size.height
        val width = if (ratio < outRatio) (size.height * ratio).toInt() else size.width
        val height = if (ratio > outRatio) (size.width / ratio).toInt() else size.height
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glViewport((size.width - width) / 2, (size.height - height) / 2, width, height)
        GLES20.glUseProgram(program)
        val position = GLES20.glGetAttribLocation(program, "p")
        val uv = GLES20.glGetAttribLocation(program, "uv")
        GLES20.glEnableVertexAttribArray(position); GLES20.glEnableVertexAttribArray(uv)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, coordinates)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "m"), 1, false, matrix, 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "s"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { "GPU draw failed" }
        if (BuildConfig.DEBUG) PrivateProjectionCapture.claim(this)?.let { request ->
            PrivateProjectionCapture.snapshot(request, context, source, settings, size, time,
                matrix, plan.first, intArrayOf((size.width - width) / 2, (size.height - height) / 2, width, height)) {
                val full = floats(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
                GLES20.glVertexAttribPointer(uv, 2, GLES20.GL_FLOAT, false, 0, full)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
        }
        onFrame(time / 1000, VideoRotation.degrees(settings, source))
        frameTrace?.record(VideoFrameStage.SUBMIT_BEGIN, time / 1000)
        check(EGLExt.eglPresentationTimeANDROID(display, window, time) && EGL14.eglSwapBuffers(display, window)) { "GPU frame delivery failed" }
        frameTrace?.record(VideoFrameStage.SUBMIT_END, time / 1000)
    }

    companion object {
        internal fun frameDue(timeNs: Long, lastFrameNs: Long, maxFps: Int): Boolean =
            timeNs > 0 && (lastFrameNs <= 0 || timeNs > lastFrameNs &&
                (maxFps == 0 || timeNs - lastFrameNs >= 1_000_000_000L / maxFps))
    }

    private fun shader(type: Int, code: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, code); GLES20.glCompileShader(shader)
        val status = IntArray(1); GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) { GLES20.glDeleteShader(shader); throw IOException("CAPTURE_FAILED: GPU shader unavailable") }
        return shader
    }

    @Synchronized override fun close() {
        if (closeAttempted) {
            closeFailure?.let { throw IOException("Capture GPU cleanup failed", it) }
            return
        }
        closeAttempted = true
        try { closeOnce() } catch (e: Exception) { closeFailure = e; throw e }
    }

    private fun closeOnce() {
        closed.set(true)
        if (BuildConfig.DEBUG) PrivateProjectionCapture.detach(this)
        awaitGpuCleanup(
            post = { action -> handler.post { action() } },
            cleanup = {
                input?.release(); input = null
                surfaceTexture?.release(); surfaceTexture = null
                if (program != 0) GLES20.glDeleteProgram(program)
                if (texture != 0) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
                check(EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT))
                if (window != EGL14.EGL_NO_SURFACE) check(EGL14.eglDestroySurface(display, window))
                if (eglContext != EGL14.EGL_NO_CONTEXT) check(EGL14.eglDestroyContext(display, eglContext))
                check(EGL14.eglReleaseThread()); check(EGL14.eglTerminate(display))
            },
            quit = { thread.quitSafely() },
            join = { thread.join() }
        )
    }
}

internal object ProjectionTransform {
    fun coordinates(settings: Settings, display: CaptureDisplay): Pair<FloatArray, Float> {
        val rotation = checkNotNull(display.rotation)
        val naturalWidth = display.naturalWidth.toFloat()
        val naturalHeight = display.naturalHeight.toFloat()
        val cropped = !settings.fullscreen && settings.cropWidth > 0
        val x = if (cropped) settings.cropX / naturalWidth else 0f
        val y = if (cropped) settings.cropY / naturalHeight else 0f
        val w = if (cropped) settings.cropWidth / naturalWidth else 1f
        val h = if (cropped) settings.cropHeight / naturalHeight else 1f
        fun rotate(u: Float, v: Float): Pair<Float, Float> = when (rotation) {
            1 -> v to (1f - u)
            2 -> (1f - u) to (1f - v)
            3 -> (1f - v) to u
            else -> u to v
        }
        // Natural top-left, top-right, bottom-right, bottom-left mapped to the current display.
        val corners = listOf(rotate(x, y), rotate(x + w, y), rotate(x + w, y + h), rotate(x, y + h))
        val order = listOf(3, 2, 0, 1)
        val uv = order.flatMap { index -> listOf(corners[index].first, 1f - corners[index].second) }.toFloatArray()
        val baseWidth = if (cropped) settings.cropWidth else display.naturalWidth
        val baseHeight = if (cropped) settings.cropHeight else display.naturalHeight
        val ratio = baseWidth.toFloat() / baseHeight
        return uv to ratio
    }
}
