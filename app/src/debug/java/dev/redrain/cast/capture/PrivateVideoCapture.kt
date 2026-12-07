package dev.redrain.cast.capture

import android.content.Context
import org.json.JSONObject
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.VideoFormat
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Not connected to remote diagnostics. Only a private run-as ticket can authorize a sample. */
object PrivateVideoCapture {
    internal class Binding(val owner: Any, val session: Long, val generation: Long,
        val format: VideoFormat, val current: () -> Boolean)
    class PreparedConfiguration internal constructor(
        internal val binding: Binding, internal val trace: GeometryTrace.PreparedEvent?
    )
    private class Running(val token: String, val binding: Binding, val sample: EncodedSample)
    private val binding = AtomicReference<Binding?>()
    private val active = AtomicReference<Running?>()
    private val writer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "private-encoded-sample").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var directory: File? = null
    private var ticker: ScheduledFuture<*>? = null
    private var initializationError: String? = null
    private val retention = CaptureRetention(::purgeFiles, ::status, { task ->
        val scheduled = writer.schedule({ task() }, 120, TimeUnit.SECONDS)
        AutoCloseable { scheduled.cancel(false) }
    }, { code ->
        android.util.Log.e("PrivateVideoCapture", "Private capture error: $code")
    })

    fun configure(owner: Any, session: Long, generation: Long, format: VideoFormat, current: () -> Boolean) {
        val prepared = prepareConfiguration(owner, session, generation, format, current)
        bind(prepared)
        publishConfiguration(prepared)
    }

    fun prepareConfiguration(owner: Any, session: Long, generation: Long, format: VideoFormat,
                             current: () -> Boolean): PreparedConfiguration =
        PreparedConfiguration(Binding(owner, session, generation, format, current),
            GeometryTrace.prepareEvent(owner, "receiver.configure", format.width, format.height,
                format.rotation, related = format))

    fun bind(prepared: PreparedConfiguration) {
        invalidate(prepared.binding.owner)
        binding.set(prepared.binding)
    }

    fun publishConfiguration(prepared: PreparedConfiguration) {
        prepared.trace?.publish {
            binding.get() === prepared.binding && prepared.binding.current() && binding.get() === prepared.binding
        }
    }

    fun invalidate(owner: Any) {
        val old = binding.get()
        if (old?.owner === owner && binding.compareAndSet(old, null))
            active.get()?.takeIf { it.binding === old }?.sample?.fail("STREAM_CHANGED")
    }

    fun offer(owner: Any, session: Long, generation: Long, format: VideoFormat, packet: AccessUnit) {
        GeometryTrace.ingress(owner, session, generation, format, packet)
        val capture = active.get() ?: return
        val stream = capture.binding
        if (stream.owner !== owner || stream.session != session || stream.generation != generation ||
            stream.format !== format || binding.get() !== stream) return
        capture.sample.offer(packet, System.nanoTime())
    }

    internal fun initialize(context: Context) {
        val root = File(context.noBackupFilesDir, "encoded-capture")
        directory = root
        writer.execute {
            initializationError = try {
                if (!root.exists() && !root.mkdir()) throw CaptureFailure("CLEANUP_FAILED")
                // This process cannot resume consent or unfinished media left by a previous process.
                val files = root.listFiles() ?: throw CaptureFailure("CLEANUP_FAILED")
                if (files.map { it.delete() }.any { !it }) throw CaptureFailure("CLEANUP_FAILED")
                retention.purge()
                null
            } catch (_: Exception) {
                retention.noteCleanupFailure()
                "CLEANUP_FAILED"
            }
        }
    }

    internal fun command(token: String, reply: (String) -> Unit) {
        if (!validToken(token)) { reply("INVALID_TOKEN"); return }
        writer.execute {
            var answer = "CONTROL_FAILED"
            try {
                val root = checkNotNull(directory)
                initializationError?.let { throw CaptureFailure(it) }
                val ticket = File(root, "command.json")
                if (!ticket.isFile || ticket.length() > 1024) throw CaptureFailure("PRIVATE_TICKET_REQUIRED")
                val request = try { JSONObject(ticket.readText()) } finally {
                    if (!ticket.delete()) throw CaptureFailure("CLEANUP_FAILED")
                }
                if (request.optString("token") != token) throw CaptureFailure("PRIVATE_TICKET_REQUIRED")
                // Tickets are one-use and expire even when no cast is currently active.
                val issuedMs = request.getLong("issuedMs")
                val age = System.currentTimeMillis() - issuedMs
                if (age !in 0..10_000) throw CaptureFailure("OPT_IN_EXPIRED")
                when (request.getString("operation")) {
                    "start" -> {
                        if (active.get() != null) throw CaptureFailure("BUSY")
                        if (retention.cleanupFailed) retention.purge()
                        val durationMs = request.getLong("durationMs")
                        if (durationMs !in 1000..30_000) throw CaptureFailure("INVALID_DURATION")
                        val stream = binding.get() ?: throw CaptureFailure("NO_ACTIVE_VIDEO")
                        if (!stream.current()) throw CaptureFailure("NO_ACTIVE_VIDEO")
                        configuration(stream.format)
                        retention.purge()
                        val sink = Mp4SampleSink(File(root, "sample-$token.partial.mp4"), File(root, "sample-$token.mp4"))
                        val sample = EncodedSample(durationMs * 1000, System.nanoTime(), sink, stream.format)
                        val capture = Running(token, stream, sample)
                        active.set(capture)
                        if (binding.get() !== stream) sample.fail("STREAM_CHANGED")
                        status(token, "WAITING_KEYFRAME_NO_REQUEST_AVAILABLE")
                        ticker = writer.scheduleWithFixedDelay({ pump(capture) }, 0, 10, TimeUnit.MILLISECONDS)
                    }
                    "cancel", "delete" -> {
                        val capture = active.get()
                        if (capture != null && capture.token != token ||
                            capture == null && retention.token != token)
                            throw CaptureFailure("TOKEN_MISMATCH")
                        capture?.sample?.fail("CANCELLED")
                        capture?.let { pump(it) }
                        retention.purge()
                        status(token, "DELETED")
                    }
                    else -> throw CaptureFailure("INVALID_OPERATION")
                }
                answer = "OK"
            } catch (error: Exception) {
                answer = (error as? CaptureFailure)?.code ?: "CONTROL_FAILED"
                if (requestFailedCapture(token, answer)) {
                    active.get()?.let(::pump)
                }
            }
            reply(answer)
        }
    }

    private fun pump(capture: Running) {
        if (active.get() !== capture) return
        if (binding.get() !== capture.binding || !capture.binding.current()) capture.sample.fail("STREAM_CHANGED")
        capture.sample.pump(System.nanoTime())
        if (!capture.sample.done) return
        active.compareAndSet(capture, null)
        ticker?.cancel(false)
        ticker = null
        retention.completed(capture.token, checkNotNull(capture.sample.result))
    }

    private fun status(token: String, state: String) {
        val root = checkNotNull(directory)
        val temp = File(root, "status.new")
        temp.writeText(JSONObject().put("token", token).put("state", state).toString())
        Files.move(temp.toPath(), File(root, "status.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun purgeFiles() {
        val root = checkNotNull(directory)
        val files = root.listFiles() ?: throw CaptureFailure("CLEANUP_FAILED")
        var failed = false
        for (file in files.filter {
            it.name.matches(Regex("sample-[0-9a-f]{32}(\\.partial)?\\.mp4")) || it.name == "status.new"
        }) {
            try {
                Files.deleteIfExists(file.toPath())
            } catch (_: Exception) { failed = true }
        }
        if (failed) throw CaptureFailure("CLEANUP_FAILED")
    }

    internal fun validToken(token: String) = token.matches(Regex("[0-9a-f]{32}"))

    private fun requestFailedCapture(token: String, code: String): Boolean {
        val capture = active.get()?.takeIf { it.token == token } ?: return false
        if (code == "BUSY" || code == "PRIVATE_TICKET_REQUIRED" || code == "OPT_IN_EXPIRED") return false
        capture.sample.fail(code)
        return true
    }

    internal fun flushForTests() = writer.submit { active.get()?.let(::pump) }
}
