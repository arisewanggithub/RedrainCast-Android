package dev.redrain.cast.capture

import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.display.VirtualDisplay
import android.os.Process
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import dev.redrain.cast.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFormat
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Bounded, explicitly armed metadata only. Producers never wait for the control/file worker. */
internal object GeometryTrace {
    internal const val LIMIT = 2048
    internal const val ROLLING_LIMIT = 20_480
    internal const val ROLLING_MAX_DURATION_MS = 900_000L
    internal const val RETENTION_SECONDS = 300L
    internal class Window(val token: String, val deadlineNs: Long, val rolling: Boolean = false) {
        val next = AtomicInteger()
        val buffer = GeometryTraceBuffer(if (rolling) ROLLING_LIMIT else LIMIT)
        val receiverBaseline = AtomicBoolean()
        val measurementFailures = AtomicInteger()
        val startedNs = System.nanoTime()
        val startedElapsedNs = SystemClock.elapsedRealtimeNanos()
        val startedWallMs = System.currentTimeMillis()
    }
    private data class Slot(val window: Window, val index: Int, val nowNs: Long) {
        fun serialize(owner: Any, name: String, data: JSONObject): ByteArray =
            data.put("sequence", index).put("monotonicNs", nowNs)
                .put("threadId", Thread.currentThread().id).put("ownerId", System.identityHashCode(owner))
                .put("event", name).toString().toByteArray(Charsets.UTF_8)

        fun publish(owner: Any, name: String, data: JSONObject) {
            if (window.next.get() < 0) return
            window.buffer.publish(index, nowNs, serialize(owner, name, data))
        }
    }
    internal class PreparedEvent internal constructor(
        private val window: Window, private val index: Int, private val nowNs: Long,
        private val bytes: ByteArray
    ) {
        fun publish(current: () -> Boolean) {
            try {
                if (active.get() !== window || window.next.get() < 0 || !current() ||
                    active.get() !== window || window.next.get() < 0) return
                window.buffer.publish(index, nowNs, bytes)
            } catch (_: RuntimeException) {
                window.measurementFailures.incrementAndGet()
            }
        }
    }
    private val active = AtomicReference<Window?>()
    private val traversal = ThreadLocal<Traversal>()
    val enabled: Boolean get() = active.get() != null
    val token: String? get() = active.get()?.token
    private val writer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "private-geometry-trace").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private lateinit var root: File
    private var initializationError: String? = null
    private var stopTask: ScheduledFuture<*>? = null
    private val retention = CaptureRetention(::purge, ::status, { action ->
        val expiry = writer.schedule({ action() }, RETENTION_SECONDS, TimeUnit.SECONDS)
        AutoCloseable { expiry.cancel(false) }
    }, { code -> android.util.Log.e("GeometryTrace", "Private trace error: $code") })

    private fun reserve(expected: Window? = null): Slot? {
        val window = active.get() ?: return null
        if (expected != null && window !== expected) return null
        val now = System.nanoTime()
        if (now >= window.deadlineNs) return null
        val index = window.next.getAndIncrement()
        return if (index >= 0 && (window.rolling || index < LIMIT)) Slot(window, index, now) else null
    }

    private inline fun record(owner: Any, name: String, data: () -> JSONObject) {
        val slot = reserve() ?: return
        try { slot.publish(owner, name, data()) }
        catch (_: RuntimeException) { slot.window.measurementFailures.incrementAndGet() }
    }

    internal class Traversal internal constructor(
        internal val window: Window, val id: Int, internal val previous: Traversal?,
        internal val role: String, internal val operation: String,
        internal val a: Int, internal val b: Int, internal val c: Int, internal val d: Int,
        internal val changed: Boolean, val rootMeasureId: Int
    ) {
        val windowId: Long get() = window.startedNs
    }

    fun frameLayout(context: Context, role: String): FrameLayout = GeometryTraceFrameLayout(context, role)
    fun textureView(context: Context): TextureView = GeometryTraceTextureView(context)

    internal fun beginTraversal(view: View, role: String, operation: String,
        a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0, changed: Boolean = false,
        rootWindowId: Long = 0, rootMeasureId: Int = -1): Traversal? {
        val slot = reserve() ?: return null
        val previous = traversal.get()
        val parent = previous?.takeIf { it.window === slot.window }
        val root = when {
            role == "root" && operation == "measure" -> slot.index
            role == "root" && rootWindowId == slot.window.startedNs -> rootMeasureId
            else -> parent?.rootMeasureId ?: -1
        }
        val call = Traversal(slot.window, slot.index, previous, role, operation, a, b, c, d, changed, root)
        traversal.set(call)
        publishTraversal(slot, call, view, "begin", false)
        return call
    }

    internal fun endTraversal(call: Traversal?, view: View, completed: Boolean = true) {
        if (call == null) return
        try {
            val slot = reserve(call.window) ?: return
            publishTraversal(slot, call, view, "end", completed)
        } finally {
            if (call.previous == null) traversal.remove() else traversal.set(call.previous)
        }
    }

    private fun publishTraversal(slot: Slot, call: Traversal, view: View, phase: String, completed: Boolean) {
        try {
            fun dimensions(width: Int, height: Int) = JSONArray(listOf(width, height))
            fun state(value: View): JSONObject {
                val params = value.layoutParams
                return JSONObject().put("ownerId", System.identityHashCode(value))
                    .put("requested", dimensions(params?.width ?: 0, params?.height ?: 0))
                    .put("measured", dimensions(value.measuredWidth, value.measuredHeight))
                    .put("measuredState", value.measuredState)
                    .put("size", dimensions(value.width, value.height))
                    .put("layoutRequested", value.isLayoutRequested).put("inLayout", value.isInLayout)
            }
            val parent = call.previous?.takeIf { it.window === call.window }
            val data = state(view).put("role", call.role).put("callId", call.id)
                .put("parentCallId", parent?.id ?: -1).put("rootMeasureCallId", call.rootMeasureId)
                .put("rotation", view.rotation)
            (view.parent as? View)?.let { data.put("parent", state(it)) }
            when (call.operation) {
                "measure" -> data
                    .put("widthSpec", JSONObject().put("raw", call.a)
                        .put("mode", View.MeasureSpec.getMode(call.a)).put("size", View.MeasureSpec.getSize(call.a)))
                    .put("heightSpec", JSONObject().put("raw", call.b)
                        .put("mode", View.MeasureSpec.getMode(call.b)).put("size", View.MeasureSpec.getSize(call.b)))
                "layout" -> data.put("changed", call.changed)
                    .put("layoutBounds", JSONArray(listOf(call.a, call.b, call.c, call.d)))
            }
            if (phase == "end") data.put("completed", completed)
            slot.publish(view, "receiver.traversal.${call.operation}.$phase", data)
        } catch (_: RuntimeException) {
            slot.window.measurementFailures.incrementAndGet()
        }
    }

    fun event(owner: Any, name: String, a: Int = 0, b: Int = 0, c: Int = 0, d: Int = 0,
        ptsUs: Long = -1, related: Any? = null, timeNs: Long = 0) {
        record(owner, name) { JSONObject().put("a", a).put("b", b).put("c", c).put("d", d)
            .put("ptsUs", ptsUs).put("relatedOwnerId", related?.let(System::identityHashCode) ?: 0)
            .put("relatedTimeNs", timeNs) }
    }

    fun prepareEvent(owner: Any, name: String, a: Int = 0, b: Int = 0, c: Int = 0,
                     related: Any? = null): PreparedEvent? {
        val slot = reserve() ?: return null
        return try {
            val data = JSONObject().put("a", a).put("b", b).put("c", c).put("d", 0)
                .put("ptsUs", -1).put("relatedOwnerId", related?.let(System::identityHashCode) ?: 0)
                .put("relatedTimeNs", 0)
            PreparedEvent(slot.window, slot.index, slot.nowNs, slot.serialize(owner, name, data))
        } catch (_: RuntimeException) {
            slot.window.measurementFailures.incrementAndGet()
            null
        }
    }

    fun receiverFrame(surface: SurfaceTexture, texture: TextureView, box: View, aspect: Double, rotation: Int) {
        val window = active.get() ?: return
        if (System.nanoTime() >= window.deadlineNs) return
        // A scheduled decoder release can replace the SurfaceTexture timestamp with renderAtNs.
        record(texture, "receiver.texture.updated") {
            JSONObject().put("a", texture.width).put("b", texture.height)
                .put("ptsUs", -1).put("relatedTimeNs", surface.timestamp)
        }
        if (window.receiverBaseline.compareAndSet(false, true))
            layout("receiver.first-update", texture, box, aspect, rotation)
    }

    fun senderFrame(owner: Any, width: Int, height: Int, rotation: Int, ptsUs: Long, matrix: FloatArray) {
        record(owner, "sender.frame") { JSONObject().put("width", width).put("height", height)
            .put("rotation", rotation).put("ptsUs", ptsUs).put("surfaceTextureMatrix", JSONArray(matrix.toList())) }
    }

    fun virtualDisplay(owner: Any, name: String, width: Int, height: Int, display: VirtualDisplay?) {
        record(owner, name) { JSONObject().put("requestedWidth", width).put("requestedHeight", height)
            .put("virtualDisplayId", display?.display?.displayId ?: -1)
            .put("virtualDisplayOwnerId", display?.let(System::identityHashCode) ?: 0) }
    }

    fun ingress(owner: Any, session: Long, generation: Long, format: VideoFormat, packet: AccessUnit) {
        record(owner, "receiver.ingress") { JSONObject().put("session", session).put("generation", generation)
            .put("formatOwnerId", System.identityHashCode(format)).put("ptsUs", packet.ptsUs)
            .put("width", format.width).put("height", format.height).put("rotation", packet.rotation)
            .put("keyframe", packet.keyFrame) }
    }

    fun layout(name: String, texture: TextureView, box: View, aspect: Double, rotation: Int) {
        val slot = reserve() ?: return
        try {
            fun rect(value: Rect) = JSONArray(listOf(value.left, value.top, value.right, value.bottom))
            fun transform(value: Matrix) = FloatArray(9).also(value::getValues).let { JSONArray(it.toList()) }
            val visible = Rect()
            val hasVisible = texture.getGlobalVisibleRect(visible)
            val ancestors = JSONArray()
            var parent = texture.parent
            repeat(8) {
                val view = parent as? View ?: return@repeat
                ancestors.put(JSONObject().put("ownerId", System.identityHashCode(view))
                    .put("size", JSONArray(listOf(view.width, view.height)))
                    .put("rotation", view.rotation).put("scaleX", view.scaleX).put("scaleY", view.scaleY)
                    .put("layoutRequested", view.isLayoutRequested))
                parent = view.parent
            }
            val params = texture.layoutParams
            val shownAspect = if (rotation % 180 != 0) 1.0 / aspect else aspect
            val fit = if (box.width > 0 && box.height > 0)
                JSONArray(listOf(minOf(box.width, (box.height * shownAspect).toInt()).coerceAtLeast(1),
                    minOf(box.height, (box.width / shownAspect).toInt()).coerceAtLeast(1))) else JSONObject.NULL
            val data = JSONObject().put("bounds", rect(Rect(texture.left, texture.top, texture.right, texture.bottom)))
                .put("measured", JSONArray(listOf(texture.measuredWidth, texture.measuredHeight)))
                .put("requested", JSONArray(listOf(params?.width ?: 0, params?.height ?: 0)))
                .put("box", JSONArray(listOf(box.width, box.height)))
                .put("aspect", aspect).put("rotationRequested", rotation).put("rotation", texture.rotation)
                .put("scale", JSONArray(listOf(texture.scaleX, texture.scaleY)))
                .put("pivot", JSONArray(listOf(texture.pivotX, texture.pivotY)))
                .put("translation", JSONArray(listOf(texture.translationX, texture.translationY)))
                .put("viewMatrix", transform(texture.matrix))
                .put("contentMatrix", transform(texture.getTransform(Matrix())))
                .put("hasGlobalVisibleRect", hasVisible).put("globalVisibleRect", rect(visible))
                .put("windowVisibleFrame", rect(Rect().also(texture::getWindowVisibleDisplayFrame)))
                .put("layoutRequested", texture.isLayoutRequested).put("inLayout", texture.isInLayout)
                .put("attached", texture.isAttachedToWindow).put("available", texture.isAvailable)
                .put("visibility", texture.visibility).put("alpha", texture.alpha)
                .put("ancestors", ancestors)
                .put("expectedRotatedFitSize", fit)
            slot.publish(texture, name, data)
        } catch (_: RuntimeException) {
            slot.window.measurementFailures.incrementAndGet()
            slot.publish(texture, "receiver.measurement-unavailable", JSONObject())
        }
    }

    fun initialize(context: Context) {
        root = File(context.noBackupFilesDir, "geometry-trace")
        writer.execute {
            active.set(null)
            stopTask?.cancel(false)
            stopTask = null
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
                    "capabilities" -> Unit
                    "start", "start-rolling" -> {
                        if (active.get() != null) throw CaptureFailure("BUSY")
                        val durationMs = request.getLong("durationMs")
                        val rolling = request.getString("operation") == "start-rolling"
                        val maximum = if (rolling) ROLLING_MAX_DURATION_MS else 60_000L
                        if (durationMs !in 1000..maximum) throw CaptureFailure("INVALID_DURATION")
                        retention.purge()
                        val window = Window(token, System.nanoTime() + durationMs * 1_000_000, rolling)
                        status(token, "ARMED")
                        active.set(window)
                        stopTask = writer.schedule({
                            expire(window)
                        }, durationMs, TimeUnit.MILLISECONDS)
                    }
                    "finish" -> {
                        val window = active.get()
                        if (window?.token != token && retention.token != token)
                            throw CaptureFailure("TOKEN_MISMATCH")
                        if (window != null && window.token == token && active.compareAndSet(window, null))
                            complete(window, "explicit-finish")
                        if (!File(root, "sample-$token.json").isFile) throw CaptureFailure("TRACE_UNAVAILABLE")
                    }
                    "delete", "cancel" -> {
                        val window = active.get()
                        if (window?.token != token && retention.token != token)
                            throw CaptureFailure("TOKEN_MISMATCH")
                        if (window != null && window.token == token) {
                            active.compareAndSet(window, null)
                            stopTask?.cancel(false)
                            stopTask = null
                            retention.completed(token, "CANCELLED")
                        }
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

    private fun expire(window: Window) {
        if (active.compareAndSet(window, null)) complete(window, "safety-expired")
    }

    private fun complete(window: Window, reason: String) {
        stopTask?.cancel(false)
        stopTask = null
        try {
            // Seal admission without waiting for producers that already reserved a slot.
            val reserved = window.next.getAndSet(Int.MIN_VALUE)
            val stoppedNs = System.nanoTime()
            val capacity = window.buffer.capacity
            val first = if (window.rolling) (reserved - capacity).coerceAtLeast(0) else 0
            val until = if (window.rolling) reserved else minOf(reserved, capacity)
            val events = window.buffer.snapshot(first, until)
            val report = JSONObject().put("token", window.token).put("processId", Process.myPid())
                .put("buildVersion", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                .put("startedMonotonicNs", window.startedNs).put("startedElapsedRealtimeNs", window.startedElapsedNs)
                .put("deadlineMonotonicNs", window.deadlineNs)
                .put("startedWallMs", window.startedWallMs).put("finishedMonotonicNs", stoppedNs)
                .put("mode", if (window.rolling) "rolling" else "bounded").put("stopReason", reason)
                .put("reserved", reserved).put("capacity", capacity)
                .put("dropped", if (window.rolling) 0 else (reserved - capacity).coerceAtLeast(0))
                .put("overwrittenReservations", if (window.rolling) first else 0)
                .put("overwrittenEntries", window.buffer.overwrittenEntries.get())
                .put("supersededPublications", window.buffer.supersededPublications.get())
                .put("contentionDrops", window.buffer.contentionDrops.get())
                .put("oversizedEvents", window.buffer.oversizedEvents.get())
                .put("firstRetainedSequence", events.firstOrNull()?.sequence ?: -1)
                .put("lastRetainedSequence", events.lastOrNull()?.sequence ?: -1)
                .put("oldestRetainedMonotonicNs", events.minOfOrNull { it.monotonicNs } ?: -1)
                .put("newestRetainedMonotonicNs", events.maxOfOrNull { it.monotonicNs } ?: -1)
                .put("maxEventBytes", GeometryTraceBuffer.MAX_EVENT_BYTES)
                .put("maxRetainedPayloadBytes", capacity.toLong() * GeometryTraceBuffer.MAX_EVENT_BYTES)
                .put("retentionSeconds", RETENTION_SECONDS)
                .put("unpublishedAtFinish", until - first - events.size)
                .put("measurementFailures", window.measurementFailures.get())
            val file = File(root, "sample-${window.token}.json")
            val partial = File(root, "sample-${window.token}.partial")
            val maximumBytes = (if (window.rolling) 84L else 4L) * 1024 * 1024
            partial.outputStream().buffered().use { output ->
                var written = 0L
                fun write(bytes: ByteArray) {
                    written += bytes.size
                    check(written <= maximumBytes)
                    output.write(bytes)
                }
                write((report.toString().dropLast(1) + ",\"events\":[").toByteArray(Charsets.UTF_8))
                for ((index, event) in events.withIndex()) {
                    if (index != 0) write(byteArrayOf(','.code.toByte()))
                    write(event.bytes)
                }
                write("]}".toByteArray(Charsets.UTF_8))
            }
            Files.move(partial.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
            retention.completed(window.token, "COMPLETE")
        } catch (_: Exception) {
            try { retention.purge() } catch (_: Exception) {
                retention.completed(window.token, "CLEANUP_FAILED")
                return
            }
            retention.completed(window.token, "WRITE_FAILED")
        }
    }

    private fun purge() {
        val files = root.listFiles() ?: throw CaptureFailure("CLEANUP_FAILED")
        if (files.filter { it.name.startsWith("sample-") || it.name == "status.new" }
                .map { it.delete() }.any { !it }) throw CaptureFailure("CLEANUP_FAILED")
    }

    private fun status(token: String, state: String) {
        val temp = File(root, "status.new")
        temp.writeText(JSONObject().put("token", token).put("state", state).toString())
        Files.move(temp.toPath(), File(root, "status.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    internal fun flushForTests() = writer.submit {}
}
