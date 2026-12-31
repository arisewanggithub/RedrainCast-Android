package dev.redrain.cast.diagnostics

/** Separate fixed slots prevent high-rate pictures from occupying the staging queue. */
enum class DiagnosticVideoStage {
    ENCODED, SOURCE_DROPPED, QUEUED, QUEUE_REMOVED, QUEUE_DROPPED, WRITE_STARTED, WRITTEN, WRITE_FAILED,
    RECEIVED, ADMITTED, REJECTED, DECODER_INPUT, DECODED, SKIPPED, RELEASED, RENDERED
}
