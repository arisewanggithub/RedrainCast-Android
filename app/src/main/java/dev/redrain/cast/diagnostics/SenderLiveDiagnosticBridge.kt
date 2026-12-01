package dev.redrain.cast.diagnostics

import dev.screencopy.sender.SenderCongestionException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One outstanding request and response; control writes never run on the collector or media thread. */
internal class SenderLiveDiagnosticBridge(
    private val session: Long,
    private val current: () -> Boolean,
    private val send: (JSONObject) -> Unit,
    private val clock: () -> Long = System::nanoTime,
    private val prearm: LiveSenderPrearm? = null
) {
    private data class Request(val after: Long, val sequence: Long?, val offset: Int, val id: String,
                               var sentAt: Long = Long.MIN_VALUE, var response: JSONObject? = null,
                               @Volatile var admissionRejected: Boolean = false)
    private data class ModeRequest(val sequence: Long, val track: Int, val cut: String, val id: String,
                                   var sentAt: Long = Long.MIN_VALUE, var response: JSONObject? = null,
                                   @Volatile var admissionRejected: Boolean = false)
    private val run = UUID.randomUUID().toString().replace("-", "")
    private val open = AtomicBoolean(true)
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(1),
        { task -> Thread(task, "live-diagnostic-request").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())
    private var serial = 0L
    private var pending: Request? = null
    private var modeRequest: ModeRequest? = null
    private var captureId: String? = null
    private var clockId: String? = null
    @Volatile private var transportError: String? = null

    fun current(): Boolean = open.get() && current.invoke()
    fun ownedBy(arm: LiveSenderPrearm): Boolean = prearm === arm
    fun transportFailed(code: String) { transportError = code }

    @Synchronized fun setMode(sequence: Long, track: Int, cut: String): JSONObject {
        if (!open.get() || !current()) throw DiagnosticError("SESSION_ENDED")
        transportError?.let { throw DiagnosticError(it) }
        require(sequence > 0 && track in 1..2 &&
            cut in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP"))
        var request = modeRequest
        if (request == null) {
            if (serial == Long.MAX_VALUE) throw DiagnosticError("STATE_UNAVAILABLE")
            request = ModeRequest(sequence, track, cut, "i${++serial}")
            modeRequest = request
        } else if (request.sequence != sequence || request.track != track || request.cut != cut) {
            if (sequence <= request.sequence) throw DiagnosticError("STALE_SEQUENCE")
            if (request.response?.optBoolean("pending", false) != false) throw DiagnosticError("BUSY")
            if (serial == Long.MAX_VALUE) throw DiagnosticError("STATE_UNAVAILABLE")
            request = ModeRequest(sequence, track, cut, "i${++serial}")
            modeRequest = request
        }
        val completed = request.response?.let { JSONObject(it.toString()) }
        val admissionRejected = request.admissionRejected
        val now = clock()
        if (request.sentAt == Long.MIN_VALUE || now - request.sentAt >= 1_000_000_000L) {
            val selected = request
            try {
                worker.execute {
                    if (open.get() && current()) try {
                        send(JSONObject().put("state", "live-diagnostic-request").put("message", "metadata")
                            .put("run", run).put("requestId", selected.id).put("after", "0")
                            .put("sequence", JSONObject.NULL).put("offset", 0)
                            .put("setMode", JSONObject().put("session", session.toString())
                                .put("sequence", selected.sequence.toString()).put("track", selected.track)
                                .put("cut", selected.cut)))
                        selected.admissionRejected = false
                    } catch (_: SenderCongestionException) {
                        // Admission failed before enqueue; the existing cadence may retry this command.
                        selected.admissionRejected = true
                    } catch (_: Exception) { transportError = "TAIL_TRANSPORT_FAILED" }
                }
                request.sentAt = now
                request.response = null
            } catch (_: RejectedExecutionException) { }
        }
        if (completed == null && admissionRejected) throw DiagnosticError("BUSY")
        return completed
            ?: JSONObject().put("status", "pending").put("session", session.toString())
                .put("sequence", sequence.toString()).put("track", track).put("cut", cut)
                .put("effectiveMode", JSONObject.NULL).put("pending", true)
    }

    @Synchronized fun fetch(after: Long, sequence: Long?, offset: Int): JSONObject {
        if (!open.get() || !current()) throw DiagnosticError("SESSION_ENDED")
        require(after >= 0 && (sequence == null || sequence > after) &&
            offset in 0 until LiveDiagnosticChunks.RECORD_BYTES &&
            (sequence != null || offset == 0))
        var request = pending
        if (request == null) {
            if (serial == Long.MAX_VALUE) throw DiagnosticError("STATE_UNAVAILABLE")
            request = Request(after, sequence, offset, "q${++serial}")
            pending = request
        } else if (request.after != after || request.sequence != sequence || request.offset != offset) {
            throw DiagnosticError("BUSY")
        }
        request.response?.let {
            pending = null
            if (!open.get() || !current()) throw DiagnosticError("SESSION_ENDED")
            return it
        }
        transportError?.let { throw DiagnosticError(it) }
        if (request.admissionRejected) {
            pending = null
            throw DiagnosticError("BUSY")
        }
        val now = clock()
        if (request.sentAt == Long.MIN_VALUE || now - request.sentAt >= 1_000_000_000L) {
            val selected = request
            try {
                worker.execute {
                    if (open.get() && current()) try {
                        send(JSONObject().put("state", "live-diagnostic-request").put("message", "metadata")
                            .put("run", run).put("requestId", selected.id).put("after", selected.after.toString())
                            .put("sequence", selected.sequence?.toString() ?: JSONObject.NULL)
                            .put("offset", selected.offset))
                    } catch (_: SenderCongestionException) {
                        selected.admissionRejected = true
                    } catch (_: Exception) { transportError = "TAIL_TRANSPORT_FAILED" }
                }
                request.sentAt = now
            } catch (_: RejectedExecutionException) { }
        }
        return JSONObject().put("status", "pending")
    }

    @Synchronized fun accept(frame: JSONObject): Boolean {
        if (!open.get() || !current() || !open.get() || frame.opt("run") != run) return false
        val mode = modeRequest
        if (mode != null && frame.opt("requestId") == mode.id &&
            frame.opt("state") == "session-live-diagnostic" && frame.opt("message") == "metadata" &&
            frame.keys().asSequence().toSet() == setOf("state", "message", "run", "requestId", "result")) {
            val result = frame.opt("result") as? JSONObject ?: return false
            try {
                if (result.opt("status") == "error") {
                    val keys = result.keys().asSequence().toSet()
                    if (keys != setOf("status", "code") &&
                        keys != setOf("status", "code", "nextSequence") ||
                        (result.opt("code") as? String)?.matches(Regex("[A-Z_]{1,64}")) != true) return false
                    if (result.has("nextSequence") &&
                        LiveSummaryWire.positive(result.opt("nextSequence")) <= mode.sequence) return false
                } else {
                    val keys = setOf("status", "session", "sequence", "track", "cut",
                        "effectiveMode", "pending") +
                        (if (result.has("detail")) setOf("detail") else emptySet()) +
                        (if (result.has("metrics")) setOf("metrics") else emptySet())
                    if (result.keys().asSequence().toSet() != keys ||
                        LiveSummaryWire.positive(result.opt("session")) != session ||
                        LiveSummaryWire.positive(result.opt("sequence")) != mode.sequence ||
                        result.opt("track") != mode.track || result.opt("cut") != mode.cut ||
                        result.opt("effectiveMode") !in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "UNKNOWN") &&
                            result.opt("effectiveMode") !== JSONObject.NULL ||
                        result.opt("pending") !is Boolean ||
                        result.opt("status") !in setOf("accepted", "unsupported"))
                        return false
                    if (result.has("metrics")) {
                        val metrics = result.opt("metrics") as? JSONObject ?: return false
                        if (LiveSummaryWire.positive(metrics.opt("session")) != session ||
                            metrics.opt("coverage") !in setOf("unknown", "video_decode_input_output",
                                "video_validated_receive", "video_validated_receive_queue",
                                "audio_timing_validated_receive", "audio_timing_validated_receive_queue",
                                "audio_decoder_output")) return false
                    }
                }
            } catch (_: Exception) { return false }
            if (!current() || !open.get()) return false
            mode.response = JSONObject(result.toString())
            return true
        }
        val request = pending ?: return false
        if (frame.opt("requestId") != request.id || frame.opt("state") != "session-live-diagnostic" ||
            frame.opt("message") != "metadata" || frame.keys().asSequence().toSet() !=
            setOf("state", "message", "run", "requestId", "result")) return false
        val result = frame.opt("result") as? JSONObject ?: return false
        var acceptedCapture: String? = null
        var acceptedClock: String? = null
        try {
            when (result.opt("status")) {
                "error" -> {
                    if (result.keys().asSequence().toSet() != setOf("status", "code") ||
                        (result.opt("code") as? String)?.matches(Regex("[A-Z_]{1,64}")) != true) return false
                }
                "available", "pending", "ended" -> {
                    val available = result.opt("status") == "available"
                    val keys = setOf("status", "session", "captureId", "clockId", "watermarks") +
                        (if (available) setOf(if (result.has("batch")) "batch" else "chunk") else emptySet()) +
                        (if (result.has("selectionSkipped")) setOf("selectionSkipped") else emptySet())
                    if (result.keys().asSequence().toSet() != keys ||
                        LiveSummaryWire.positive(result.opt("session")) != session) return false
                    val capture = LiveSummaryWire.identifier(result.opt("captureId"))
                    val clock = LiveSummaryWire.identifier(result.opt("clockId"))
                    if (captureId != null && captureId != capture || clockId != null && clockId != clock) return false
                    LiveSummaryWire.validateLoss(result.getJSONArray("watermarks"))
                    if (available) {
                        val firstSequence = if (result.has("batch")) {
                            if (request.sequence != null || request.offset != 0) return false
                            // Never expand/parse a batch on the cast control reader.
                            LiveDiagnosticBatches.validateEnvelope(result.getJSONObject("batch"), session, capture)
                        } else {
                            val chunk = LiveDiagnosticChunks.parse(result.getJSONObject("chunk"))
                            if (chunk.session != session || chunk.captureId != capture || chunk.offset != request.offset ||
                                request.sequence != null && chunk.sequence != request.sequence) return false
                            chunk.sequence
                        }
                        if (firstSequence <= request.after) return false
                        if (result.has("selectionSkipped")) {
                            val skipped = LiveSummaryWire.positive(result.opt("selectionSkipped"))
                            if (request.sequence != null || request.offset != 0 ||
                                skipped > firstSequence - request.after - 1) return false
                        }
                    } else if (request.sequence != null || result.has("selectionSkipped")) return false
                    acceptedCapture = capture
                    acceptedClock = clock
                }
                else -> return false
            }
        } catch (_: Exception) { return false }
        if (!current() || !open.get()) return false
        acceptedCapture?.let { captureId = it }
        acceptedClock?.let { clockId = it }
        request.response = JSONObject(result.toString())
        return true
    }

    fun close() {
        if (!open.compareAndSet(true, false)) return
        worker.queue.clear()
        try {
            worker.execute {
                try {
                    send(JSONObject().put("state", "live-diagnostic-stop").put("message", "metadata")
                        .put("run", run))
                } catch (error: Exception) {
                    transportError = "TAIL_TRANSPORT_FAILED"
                    android.util.Log.w("LiveDiagnosticBridge", "Scoped cleanup transport failed", error)
                }
            }
        } catch (error: RejectedExecutionException) {
            transportError = "TAIL_TRANSPORT_FAILED"
            android.util.Log.w("LiveDiagnosticBridge", "Scoped cleanup was not queued", error)
        }
        worker.shutdown()
    }
}
