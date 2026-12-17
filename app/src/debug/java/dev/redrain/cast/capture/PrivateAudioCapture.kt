package dev.redrain.cast.capture

import android.content.Context
import org.json.JSONObject
import org.screencopy.receiver.media.AccessUnit
import org.screencopy.receiver.media.AudioFormat
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Private, debug-only receiver ingress; never connected to remote diagnostics. */
object PrivateAudioCapture {
    internal class Binding(val owner: Any, val session: Long, val generation: Long,
        val format: AudioFormat, val current: () -> Boolean)
    private class Running(val token: String, val binding: Binding, val sample: PcmAudioSample) {
        var announced = false
    }
    private val binding = AtomicReference<Binding?>()
    private val active = AtomicReference<Running?>()
    private val writer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "private-audio-sample").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var directory: File? = null
    private var ticker: ScheduledFuture<*>? = null
    private var initializationError: String? = null
    private var metadataToken: String? = null
    private var metadata: JSONObject? = null
    private val retention = CaptureRetention(::purgeFiles, ::status, { task ->
        val scheduled = writer.schedule({ task() }, 120, TimeUnit.SECONDS)
        AutoCloseable { scheduled.cancel(false) }
    }, { code -> android.util.Log.e("PrivateAudioCapture", "Private capture error: $code") })

    fun configure(owner: Any, session: Long, generation: Long, format: AudioFormat, current: () -> Boolean) {
        invalidate(owner)
        binding.set(Binding(owner, session, generation, format, current))
    }

    fun recover(owner: Any, session: Long, generation: Long, format: AudioFormat, current: () -> Boolean) {
        val next = Binding(owner, session, generation, format, current)
        while (true) {
            val old = binding.get()
            if (old == null || old.owner !== owner || old.session != session || generation < old.generation ||
                !sameFormat(old.format, format)) {
                configure(owner, session, generation, format, current)
                return
            }
            if (binding.compareAndSet(old, next)) return
        }
    }

    private fun continues(stream: Binding?, capture: Running) = stream != null &&
        stream.owner === capture.binding.owner && stream.session == capture.binding.session &&
        sameFormat(stream.format, capture.binding.format)

    private fun sameFormat(first: AudioFormat, second: AudioFormat) =
        first.codec == second.codec && first.sampleRate == second.sampleRate && first.channels == second.channels &&
            first.preSkip == second.preSkip && first.outputGainQ8 == second.outputGainQ8 &&
            first.configuration.contentEquals(second.configuration)

    fun invalidate(owner: Any) {
        val old = binding.get()
        if (old?.owner === owner && binding.compareAndSet(old, null))
            active.get()?.takeIf { it.binding.owner === owner }?.sample?.fail("STREAM_CHANGED")
    }

    fun offer(owner: Any, session: Long, generation: Long, format: AudioFormat, packet: AccessUnit) {
        val capture = active.get() ?: return
        val stream = binding.get() ?: return
        if (stream.owner !== owner || stream.session != session || stream.generation != generation ||
            stream.format !== format || capture.binding.owner !== owner || capture.binding.session != session ||
            !sameFormat(capture.binding.format, stream.format)) return
        capture.sample.offer(packet, System.nanoTime())
    }

    internal fun initialize(context: Context) {
        val root = File(context.noBackupFilesDir, "audio-capture")
        directory = root
        writer.execute {
            initializationError = try {
                if (!root.exists() && !root.mkdir()) throw CaptureFailure("CLEANUP_FAILED")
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
        if (!PrivateVideoCapture.validToken(token)) { reply("INVALID_TOKEN"); return }
        writer.execute {
            val answer = try {
                val root = checkNotNull(directory)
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
                        if (retention.cleanupFailed) retention.purge()
                        val duration = request.getLong("durationMs")
                        if (duration !in 1000..30_000) throw CaptureFailure("INVALID_DURATION")
                        val stream = binding.get() ?: throw CaptureFailure("NO_ACTIVE_AUDIO")
                        if (!stream.current()) throw CaptureFailure("NO_ACTIVE_AUDIO")
                        if (stream.format.codec != "pcm" && stream.format.codec != "raw")
                            throw CaptureFailure("UNSUPPORTED_CODEC")
                        if (stream.format.sampleRate != 48000 || stream.format.channels !in 1..2)
                            throw CaptureFailure("UNSUPPORTED_FORMAT")
                        retention.purge()
                        val sink = WavAudioSink(File(root, "sample-$token.partial.wav"),
                            File(root, "sample-$token.wav"))
                        val sample = PcmAudioSample(duration * 1000, System.nanoTime(), stream.format, sink)
                        val capture = Running(token, stream, sample)
                        try { status(token, "WAITING_PACKET", sample.metadata()) }
                        catch (error: Exception) {
                            try { retention.purge() } catch (_: CaptureFailure) {}
                            throw error
                        }
                        metadataToken = null
                        metadata = null
                        active.set(capture)
                        if (!continues(binding.get(), capture)) sample.fail("STREAM_CHANGED")
                        try {
                            ticker = writer.scheduleWithFixedDelay({ pump(capture) }, 0, 10, TimeUnit.MILLISECONDS)
                        } catch (error: Exception) {
                            active.compareAndSet(capture, null)
                            sample.fail("CONTROL_FAILED")
                            throw error
                        }
                    }
                    "cancel", "delete" -> {
                        val capture = active.get()
                        if (capture != null && capture.token != token ||
                            capture == null && retention.token != token) throw CaptureFailure("TOKEN_MISMATCH")
                        if (capture != null) {
                            capture.sample.fail("CANCELLED")
                            pump(capture)
                        }
                        retention.purge()
                        status(token, "DELETED")
                    }
                    else -> throw CaptureFailure("INVALID_OPERATION")
                }
                "OK"
            } catch (error: Exception) {
                (error as? CaptureFailure)?.code ?: "CONTROL_FAILED"
            }
            reply(answer)
        }
    }

    private fun pump(capture: Running) {
        if (active.get() !== capture) return
        val stream = binding.get()
        if (!continues(stream, capture) || !checkNotNull(stream).current())
            capture.sample.fail("STREAM_CHANGED")
        capture.sample.pump(System.nanoTime())
        if (!capture.sample.done) {
            if (!capture.announced && capture.sample.hasPackets()) {
                capture.announced = true
                try { status(capture.token, "RECORDING") } catch (_: Exception) {
                    capture.sample.fail("STATUS_FAILED")
                }
            }
            return
        }
        metadataToken = capture.token
        metadata = capture.sample.metadata()
        active.compareAndSet(capture, null)
        ticker?.cancel(false)
        ticker = null
        val result = checkNotNull(capture.sample.result)
        if (result != "COMPLETE") {
            try { retention.purge() } catch (_: CaptureFailure) {
                retention.completed(capture.token, "CLEANUP_FAILED")
                return
            }
        }
        retention.completed(capture.token, result)
    }

    private fun status(token: String, state: String, supplied: JSONObject? = null) {
        val root = checkNotNull(directory)
        val temp = File(root, "status.new")
        val json = JSONObject().put("token", token).put("state", state)
        val data = supplied ?: active.get()?.takeIf { it.token == token }?.sample?.metadata()
            ?: metadata?.takeIf { metadataToken == token }
        data?.let { value -> value.keys().forEach { key -> json.put(key, value.get(key)) } }
        temp.writeText(json.toString())
        Files.move(temp.toPath(), File(root, "status.json").toPath(),
            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun purgeFiles() {
        val root = checkNotNull(directory)
        val files = root.listFiles() ?: throw CaptureFailure("CLEANUP_FAILED")
        var failed = false
        for (file in files.filter {
            it.name.matches(Regex("sample-[0-9a-f]{32}(\\.partial)?\\.wav")) || it.name == "status.new"
        }) {
            try { Files.deleteIfExists(file.toPath()) } catch (_: Exception) { failed = true }
        }
        if (failed) throw CaptureFailure("CLEANUP_FAILED")
    }

    internal fun flushForTests() = writer.submit { active.get()?.let(::pump) }
}
