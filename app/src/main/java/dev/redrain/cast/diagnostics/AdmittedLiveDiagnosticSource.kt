package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.screencopy.receiver.protocol.StrictJson
import java.util.concurrent.atomic.AtomicBoolean

/** Synchronous recorder operations belong on diagnostic workers; fence/retireAsync never take its monitor. */
internal class AdmittedLiveDiagnosticSource private constructor(
    private val recorder: DiagnosticRecorder,
    private val owner: AtomicBoolean,
    private val ownerCurrent: () -> Boolean,
    val session: Long,
    val captureId: String,
    val clockId: String
) {
    fun current(): Boolean = owner.get() && ownerCurrent() && recorder.liveCaptureCurrent(captureId, owner)

    fun snapshot(after: Long, limit: Int, preferLatestSummary: Boolean = false,
                 catchupThreshold: Int = 64): DiagnosticRecorder.LiveLaneSnapshot {
        if (!current()) throw DiagnosticError("SESSION_ENDED")
        val result = recorder.liveLaneSnapshot(captureId, after, limit, preferLatestSummary, catchupThreshold)
        if (!current()) throw DiagnosticError("SESSION_ENDED")
        return result
    }

    fun page(after: Long, expectedSequence: Long?, offset: Int): JSONObject {
        if (expectedSequence != null) return chunk(after, expectedSequence, offset)
        require(after >= 0 && offset == 0)
        val snapshot = snapshot(after, LiveDiagnosticBatches.RECORDS, true, 1024)
        val batch = LiveDiagnosticBatches.encode(snapshot.records)
        if (!current()) throw DiagnosticError("SESSION_ENDED")
        if (batch == null) return chunk(after, null, 0, 1024)
        return JSONObject().put("status", "available").put("session", session.toString())
            .put("captureId", captureId).put("clockId", clockId).put("watermarks", snapshot.watermarks)
            .put("batch", batch).also {
                if (snapshot.selectionSkipped > 0) it.put("selectionSkipped", snapshot.selectionSkipped.toString())
            }
    }

    fun chunk(after: Long, expectedSequence: Long?, offset: Int, catchupThreshold: Int = 64): JSONObject {
        require(after >= 0 && offset >= 0 && (expectedSequence != null || offset == 0))
        val snapshot = snapshot(expectedSequence?.minus(1) ?: after, 1, expectedSequence == null, catchupThreshold)
        val record = snapshot.records.singleOrNull()
        fun result(status: String) = JSONObject().put("status", status).put("session", session.toString())
            .put("captureId", captureId).put("clockId", clockId).put("watermarks", snapshot.watermarks)
        if (record == null) {
            if (expectedSequence != null) throw DiagnosticError("RECORD_LOST")
            return result(if (snapshot.terminalPinned) "ended" else "pending")
        }
        val json = StrictJson.decode(record, maxDepth = DiagnosticProxyWire.FETCH_DEPTH, trackSizes = false)
        val sequence = LiveSummaryWire.positive(json.opt("seq"))
        if (expectedSequence != null && expectedSequence != sequence) throw DiagnosticError("RECORD_LOST")
        val frame = LiveDiagnosticChunks.chunk(session, captureId, sequence, record, offset)
        if (!current()) throw DiagnosticError("SESSION_ENDED")
        return result("available").put("chunk", frame).also {
            if (snapshot.selectionSkipped > 0) it.put("selectionSkipped", snapshot.selectionSkipped.toString())
        }
    }

    fun renew() {
        if (!current()) throw DiagnosticError("SESSION_ENDED")
        if (!recorder.liveCaptureEnded(captureId, owner)) try {
            recorder.renewLiveSummary(captureId, 60_000)
        } catch (error: DiagnosticError) {
            if (!recorder.liveCaptureEnded(captureId, owner)) throw error
        }
        if (!current()) throw DiagnosticError("SESSION_ENDED")
    }

    fun finishReceiverTail() {
        if (!current()) throw DiagnosticError("SESSION_ENDED")
        recorder.finishLiveReceiverTail(captureId, owner, session)
        if (!current()) throw DiagnosticError("SESSION_ENDED")
    }

    /** The owner can fence delivery immediately, then schedule cleanup on a diagnostic worker. */
    fun fence() { owner.set(false) }

    fun cleanup() {
        fence()
        recorder.retireLiveCapture(captureId, owner)
    }

    internal fun retireAsync() {
        fence()
        recorder.deferLiveCaptureRetirement(captureId, owner)
    }

    companion object {
        fun adoptReceiver(recorder: DiagnosticRecorder, session: Long,
                          prepared: DiagnosticRecorder.PreparedReceiver, ownerCurrent: () -> Boolean):
            AdmittedLiveDiagnosticSource {
            if (!ownerCurrent()) throw DiagnosticError("SESSION_ENDED")
            recorder.adoptPreparedReceiver(prepared, session)
            val source = AdmittedLiveDiagnosticSource(recorder, prepared.owner, ownerCurrent, session,
                prepared.capture.id, recorder.clockId)
            if (!source.current()) throw DiagnosticError("SESSION_ENDED")
            return source
        }

        fun adoptSender(recorder: DiagnosticRecorder, session: Long, owner: AtomicBoolean,
                        captureId: String, ownerCurrent: () -> Boolean,
                        tracks: LiveTrackApplicability, queues: ((Int) -> LiveQueueSource?)?):
            AdmittedLiveDiagnosticSource {
            if (!ownerCurrent()) throw DiagnosticError("SESSION_ENDED")
            recorder.adoptArmedLiveSender(captureId, owner, session, tracks, queues)
            val source = AdmittedLiveDiagnosticSource(recorder, owner, ownerCurrent,
                session, captureId, recorder.clockId)
            if (!source.current()) throw DiagnosticError("SESSION_ENDED")
            return source
        }

        fun attach(
            recorder: DiagnosticRecorder, session: Long, ownerCurrent: () -> Boolean,
            flags: Set<String>, applicability: LiveTrackApplicability,
            audioProvider: (() -> LiveAudioSource?)?, queueSources: ((Int) -> LiveQueueSource?)?,
            role: String = "receiver"
        ): AdmittedLiveDiagnosticSource {
            if (!ownerCurrent()) throw DiagnosticError("SESSION_ENDED")
            val owner = AtomicBoolean(true)
            val reservation = recorder.reserveLiveSummary(role, session, owner,
                liveConsent = role == "sender", diagnosticFlags = flags)
            try {
                if (!ownerCurrent()) throw DiagnosticError("SESSION_ENDED")
                val info = recorder.commitLiveReservation(reservation, audioProvider = audioProvider,
                    applicability = applicability, queueSources = queueSources)
                val source = AdmittedLiveDiagnosticSource(recorder, owner, ownerCurrent, session,
                    info.getString("captureId"), info.getString("clockId"))
                if (!source.current()) throw DiagnosticError("SESSION_ENDED")
                return source
            } catch (error: Exception) {
                owner.set(false)
                recorder.releaseLiveReservation(reservation)
                recorder.retireLiveCapture(reservation.captureId, owner)
                throw error
            }
        }
    }
}
