package dev.redrain.cast.diagnostics

// These ordinals are part of the existing session telemetry wire and report vocabulary.
enum class DiagnosticKind {
    SESSION, RECOVERY, AUDIO_CAPTURE, AUDIO_TRANSPORT, AUDIO_QUEUE, AUDIO_OUTPUT,
    VIDEO_PROGRESS, TRANSPORT_HEALTH
}

enum class DiagnosticStage {
    STARTED, ENDED, CONFIG, BEGIN, COMPLETE, FAILED, ADMITTED, REJECTED, PRESSURE,
    READY, RESET, WINDOW, SAMPLE, PROOF, HOLD, EVICTED, SETTLED
}

enum class DiagnosticReason {
    NONE, CAPTURE, RECEIVER, PRESSURE, SOURCE_WINDOW_LOST, PREROLL_MISSING,
    SOURCE_PENDING, PROOF_CAPACITY, STOPPED, FAILURE, STALE, CAPACITY, WINDOW_GAP, REPLACED
}

enum class DiagnosticPoint {
    UNSPECIFIED, READ, WRITE, DECODE, RESAMPLE, COMPENSATE, REFILL, TIMING, QUEUE, RECOVERY,
    AUDIO_START_WAIT, RECOVERY_RETIRE, RECOVERY_CONSTRUCT
}

internal object PassiveObservations {
    fun operation(role: String, session: Long): Long =
        TelemetryRegistry.operationIds.next(role, session)

    fun transportOperations(role: String, session: Long, includeAudio: Boolean): TransportOperationIds =
        TelemetryRegistry.operationIds.transport(role, session, includeAudio)

    fun observe(
        role: String, session: Long, kind: DiagnosticKind, stage: DiagnosticStage,
        track: Int = 0, generation: Int = 0, operation: Long = 0, pts: Long = -1,
        bytes: Long = -1, cutoff: Long = -1,
        reason: DiagnosticReason = DiagnosticReason.NONE, point: DiagnosticPoint = DiagnosticPoint.UNSPECIFIED
    ) = TelemetryRegistry.observe(role, session, kind, stage, track, generation, operation, pts, bytes,
        cutoff, reason, point)

    fun video(
        role: String, session: Long, generation: Int, stage: DiagnosticVideoStage, pts: Long,
        bytes: Long = -1
    ) = TelemetryRegistry.video(role, session, generation, stage, pts, bytes)
}
