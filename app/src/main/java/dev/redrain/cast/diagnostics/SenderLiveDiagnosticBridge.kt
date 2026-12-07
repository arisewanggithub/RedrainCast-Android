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
    private val prearm: LiveSenderPrearm? = null,
    private val passive: Boolean = false,
    private val acceptedFeatures: () -> Set<String> = { emptySet() }
) {
    private data class Request(val after: Long, val sequence: Long?, val offset: Int, val id: String,
                               var sentAt: Long = Long.MIN_VALUE, var response: JSONObject? = null,
                               @Volatile var admissionRejected: Boolean = false)
    private data class ModeRequest(val sequence: Long, val track: Int, val cut: String, val id: String,
                                   var sentAt: Long = Long.MIN_VALUE, var response: JSONObject? = null,
                                   @Volatile var admissionRejected: Boolean = false)
    private data class InspectionRequest(val id: String, val startedAt: Long,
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
    private var inspectionRequest: InspectionRequest? = null
    private var captureId: String? = null
    private var clockId: String? = null
    @Volatile private var transportError: String? = null

    fun current(): Boolean = open.get() && current.invoke()
    fun ownedBy(arm: LiveSenderPrearm): Boolean = prearm === arm
    fun transportFailed(code: String) { transportError = code }

    @Synchronized fun inspect(): JSONObject {
        if (!passive || !open.get() || !current()) throw DiagnosticError("SESSION_ENDED")
        if (org.screencopy.receiver.protocol.OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT !in acceptedFeatures())
            throw DiagnosticError("UNSUPPORTED")
        transportError?.let { throw DiagnosticError(it) }
        val now = clock()
        var request = inspectionRequest
        if (request == null) {
            if (serial == Long.MAX_VALUE) throw DiagnosticError("STATE_UNAVAILABLE")
            request = InspectionRequest("p${++serial}", now)
            inspectionRequest = request
        }
        if (now - request.startedAt >= 3_000_000_000L) {
            inspectionRequest = null
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        request.response?.let {
            inspectionRequest = null
            if (!current()) throw DiagnosticError("SESSION_ENDED")
            return JSONObject(it.toString())
        }
        if (request.admissionRejected) {
            inspectionRequest = null
            throw DiagnosticError("BUSY")
        }
        if (request.sentAt == Long.MIN_VALUE || now - request.sentAt >= 1_000_000_000L) {
            val selected = request
            try {
                worker.execute {
                    if (open.get() && current()) try {
                        send(JSONObject().put("state", "live-diagnostic-request").put("message", "metadata")
                            .put("run", run).put("requestId", selected.id).put("after", "0")
                            .put("sequence", JSONObject.NULL).put("offset", 0)
                            .put("inspect", JSONObject().put("session", session.toString())))
                    } catch (_: SenderCongestionException) {
                        selected.admissionRejected = true
                    } catch (error: java.io.IOException) {
                        transportError = "TAIL_TRANSPORT_FAILED"
                        android.util.Log.w("LiveDiagnosticBridge", "Inspection transport failed", error)
                    } catch (error: IllegalStateException) {
                        transportError = "TAIL_TRANSPORT_FAILED"
                        android.util.Log.w("LiveDiagnosticBridge", "Inspection transport unavailable", error)
                    }
                }
                request.sentAt = now
            } catch (_: RejectedExecutionException) { throw DiagnosticError("BUSY") }
        }
        return JSONObject().put("status", "pending")
    }

    @Synchronized fun setMode(sequence: Long, track: Int, cut: String): JSONObject {
        if (!open.get() || !current()) throw DiagnosticError("SESSION_ENDED")
        transportError?.let { throw DiagnosticError(it) }
        require(sequence > 0 && track in 1..2 &&
            cut in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "OUTPUT_DROP"))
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

    private fun validInspection(result: JSONObject): Boolean {
        try {
            if (org.screencopy.receiver.protocol.StrictJson.encodedSize(result) > 8192) return false
            if (result.opt("status") == "pending")
                return org.screencopy.receiver.protocol.OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT_PENDING in
                    acceptedFeatures() && result.keys().asSequence().toSet() == setOf("status")
            if (result.opt("status") == "error")
                return result.keys().asSequence().toSet() == setOf("status", "code") &&
                    result.opt("code") in setOf("STATE_UNAVAILABLE", "SESSION_ENDED", "UNSUPPORTED", "INVALID_ARGUMENT")
            if (result.keys().asSequence().toSet() !=
                setOf("status", "version", "revision", "session", "acceptedFeatures", "sequence", "experiment", "tracks") ||
                result.opt("status") != "available" || result.opt("version") != 1 ||
                LiveSummaryWire.positive(result.opt("session")) != session ||
                LiveSummaryWire.count(result.opt("sequence")) == null) return false
            LiveSummaryWire.positive(result.opt("revision"))
            val names = result.opt("acceptedFeatures") as? org.json.JSONArray ?: return false
            val parsed = org.screencopy.receiver.protocol.OptionalFeatureProtocol.supported(
                JSONObject().put("optionalFeatures", JSONObject().put("version", 1).put("supported", names)))
            if (parsed != acceptedFeatures()) return false
            val tracks = result.opt("tracks") as? org.json.JSONArray ?: return false
            if (tracks.length() != 2) return false
            for (index in 0..1) {
                val track = tracks.opt(index) as? JSONObject ?: return false
                val common = setOf("revision", "mode", "targetMode", "transition", "experimentSequence", "experimentCut",
                    "leaseDeadlineNs", "leaseRemainingMs", "coverage", "coverageEpoch", "coverageRevision",
                    "track", "owner", "normalProof",
                    "normalProofIdentity", "currentProof", "currentProofIdentity", "normalRecoveryConfirmed", "eligibility")
                val counts = setOf("rawPcmPreparedUnits", "rawPcmOutputDiscardedFrames",
                    "codecDecodedUnits", "codecOutputDiscardedFrames")
                val extra = if (index == 1) setOf("codec") else emptySet()
                val expected = common + extra + if (index == 1 && track.has("rawPcmPreparedUnits"))
                    counts else emptySet()
                val modes = setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP") +
                    if (index == 0) "DECODE_DROP" else "OUTPUT_DROP"
                val coverage = if (index == 0) setOf("unknown") else setOf("unknown",
                    "audio_timing_validated_receive", "audio_timing_validated_receive_queue",
                    "audio_raw_pcm_prepared_output", "audio_codec_decoded_output")
                val proofs = if (index == 0) setOf("none", "video-complete-written")
                    else setOf("none", "complete-written")
                if (track.keys().asSequence().toSet() != expected || track.opt("track") != index + 1 ||
                    LiveSummaryWire.positive(track.opt("revision")) != LiveSummaryWire.positive(result.opt("revision")) ||
                    track.opt("mode") !in modes + "UNKNOWN" || track.opt("targetMode") !in modes + "UNKNOWN" ||
                    track.opt("transition") !in setOf("idle", "pending", "blocked", "unavailable") ||
                    track.opt("coverage") !in coverage || track.opt("normalProof") !in proofs ||
                    track.opt("currentProof") !in proofs || track.opt("normalRecoveryConfirmed") !is Boolean) return false
                if (!track.isNull("experimentSequence")) LiveSummaryWire.positive(track.opt("experimentSequence"))
                if (LiveSummaryWire.positive(track.opt("coverageRevision")) !=
                    LiveSummaryWire.positive(result.opt("revision"))) return false
                if (!track.isNull("coverageEpoch")) LiveSummaryWire.positive(track.opt("coverageEpoch"))
                if (track.opt("coverage") != "unknown" &&
                    (track.isNull("coverageEpoch") || track.isNull("experimentSequence"))) return false
                if (track.isNull("experimentSequence") != track.isNull("experimentCut") ||
                    !track.isNull("experimentCut") && track.opt("experimentCut") !in modes - "NORMAL") return false
                LiveSummaryWire.timestamp(track.opt("leaseDeadlineNs"))
                if (LiveSummaryWire.count(track.opt("leaseRemainingMs"))?.let { it > 30_000 } == true) return false
                val owner = track.opt("owner")
                if (owner !== JSONObject.NULL) {
                    if (owner !is JSONObject || owner.keys().asSequence().toSet() !=
                        setOf("generation", "incarnation", "epoch") ||
                        (owner.opt("generation") as? Int)?.let { it > 0 } != true ||
                        (owner.opt("incarnation") as? Int)?.let { it > 0 } != true) return false
                    if (!owner.isNull("epoch")) LiveSummaryWire.positive(owner.opt("epoch"))
                }
                if (track.opt("currentProof") != "none" &&
                    (owner === JSONObject.NULL || track.opt("mode") != "NORMAL")) return false
                val identity = track.opt("currentProofIdentity")
                if (track.opt("currentProof") == "none") {
                    if (identity !== JSONObject.NULL) return false
                } else {
                    if (identity !is JSONObject || owner !is JSONObject ||
                        LiveSummaryWire.positive(identity.opt("session")) != session ||
                        identity.opt("generation") != owner.opt("generation") ||
                        identity.opt("incarnation") != owner.opt("incarnation")) return false
                    if (index == 0) {
                        if (identity.keys().asSequence().toSet() != setOf("session", "generation", "incarnation", "keyPtsUs"))
                            return false
                        LiveSummaryWire.count(identity.opt("keyPtsUs")) ?: return false
                    } else {
                        if (identity.keys().asSequence().toSet() != setOf("session", "generation", "incarnation",
                                "epoch", "audioPtsUs", "readyNonce", "audioOrigin", "audioOriginEpoch") ||
                            identity.opt("epoch") != owner.opt("epoch")) return false
                        LiveSummaryWire.positive(identity.opt("epoch"))
                        LiveSummaryWire.count(identity.opt("audioPtsUs")) ?: return false
                        if (!identity.isNull("audioOrigin") || !identity.isNull("audioOriginEpoch")) return false
                        if (track.opt("codec") in setOf("aac", "opus")) {
                            if ((identity.opt("readyNonce") as? String)?.matches(Regex("[0-9a-f]{32}")) != true)
                                return false
                        } else if (!identity.isNull("readyNonce")) return false
                    }
                }
                val restoration = track.opt("normalProofIdentity")
                if (track.optBoolean("normalRecoveryConfirmed")) {
                    if (track.opt("normalProof") == "none" ||
                        track.opt("normalProof") != track.opt("currentProof") ||
                        restoration !is JSONObject || identity !is JSONObject ||
                        restoration.keys().asSequence().toSet() != identity.keys().asSequence().toSet() ||
                        identity.keys().asSequence().any { restoration.opt(it) != identity.opt(it) }) return false
                } else if (track.opt("normalProof") != "none" || restoration !== JSONObject.NULL) return false
                val eligible = track.opt("eligibility") as? JSONObject ?: return false
                val eligibilityKeys = setOf("receiveDrop", "queueDrop") +
                    if (index == 0) "decodeDrop" else "outputDrop"
                if (eligible.keys().asSequence().toSet() != eligibilityKeys ||
                    eligible.keys().asSequence().any { eligible.opt(it) !in setOf("eligible", "unsupported", "unavailable") })
                    return false
                val prefix = if (index == 0) "diagnostic.video." else "diagnostic.audio."
                if (eligibilityKeys.any { key ->
                        eligible.opt(key) == "eligible" &&
                            ("$prefix$key.v1" !in parsed || owner === JSONObject.NULL ||
                                track.opt("mode") != "NORMAL" || track.opt("transition") != "idle" ||
                                track.opt("currentProof") == "none" ||
                                index == 1 && track.opt("codec") != "pcm")
                    }) return false
                if (index == 1) {
                    if (track.opt("codec") !in setOf("pcm", "aac", "opus", JSONObject.NULL)) return false
                    if (track.optBoolean("normalRecoveryConfirmed") &&
                        (owner === JSONObject.NULL || track.opt("mode") != "NORMAL" ||
                            track.opt("normalProof") == "none")) return false
                    if (counts.any(track::has)) counts.forEach { LiveSummaryWire.count(track.opt(it)) }
                }
            }
            val experiment = result.opt("experiment")
            if (experiment !== JSONObject.NULL) {
                if (experiment !is JSONObject || experiment.keys().asSequence().toSet() !=
                    setOf("sequence", "track", "cut", "transition", "leaseDeadlineNs", "leaseRemainingMs") ||
                    experiment.opt("track") !in setOf(1, 2) ||
                    experiment.opt("cut") !in setOf("RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "OUTPUT_DROP") ||
                    experiment.opt("transition") !in setOf("idle", "pending", "blocked")) return false
                if (LiveSummaryWire.positive(experiment.opt("sequence")) >
                    LiveSummaryWire.nonnegative(result.opt("sequence"))) return false
                LiveSummaryWire.timestamp(experiment.opt("leaseDeadlineNs"))
                if (LiveSummaryWire.count(experiment.opt("leaseRemainingMs"))?.let { it > 30_000 } == true) return false
                val selected = tracks.getJSONObject(experiment.getInt("track") - 1)
                if (experiment.opt("sequence") != selected.opt("experimentSequence") ||
                    experiment.opt("cut") != selected.opt("experimentCut") ||
                    selected.opt("targetMode") !in setOf("NORMAL", experiment.opt("cut")) ||
                    selected.opt("mode") !in setOf("NORMAL", "UNKNOWN", experiment.opt("cut")) ||
                    experiment.opt("transition") != selected.opt("transition") ||
                    experiment.opt("leaseDeadlineNs") != selected.opt("leaseDeadlineNs") ||
                    experiment.opt("leaseRemainingMs") != selected.opt("leaseRemainingMs") ||
                    experiment.opt("track") == 1 && experiment.opt("cut") == "OUTPUT_DROP" ||
                    experiment.opt("track") == 2 && experiment.opt("cut") == "DECODE_DROP" ||
                    !tracks.getJSONObject(2 - experiment.getInt("track")).isNull("experimentSequence")) return false
            } else if ((0..1).any { !tracks.getJSONObject(it).isNull("experimentSequence") }) {
                return false
            }
            return true
        } catch (_: IllegalArgumentException) {
            return false
        } catch (_: org.json.JSONException) {
            return false
        }
    }

    @Synchronized fun accept(frame: JSONObject, frameSize: Int = org.screencopy.receiver.protocol.StrictJson.encodedSize(frame)): Boolean {
        if (!open.get() || !current() || !open.get() || frame.opt("run") != run) return false
        val inspection = inspectionRequest
        if (inspection != null && frame.opt("requestId") == inspection.id) {
            if (!current()) return false
            if (clock() - inspection.startedAt >= 3_000_000_000L) return true
            val result = frame.opt("result") as? JSONObject
            inspection.response = if (frameSize <= 8192 && frame.opt("state") == "session-live-diagnostic" &&
                frame.opt("message") == "metadata" &&
                frame.keys().asSequence().toSet() == setOf("state", "message", "run", "requestId", "result") &&
                result != null && validInspection(result))
                JSONObject(result.toString())
            else JSONObject().put("status", "error").put("code", "INVALID_ARGUMENT")
            return true
        }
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
                        result.opt("effectiveMode") !in setOf("NORMAL", "RECEIVE_DROP", "QUEUE_DROP", "DECODE_DROP", "OUTPUT_DROP", "UNKNOWN") &&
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
                                "audio_decoder_output", "audio_raw_pcm_prepared_output",
                                "audio_codec_decoded_output")) return false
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
        if (passive) {
            worker.shutdown()
            return
        }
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
