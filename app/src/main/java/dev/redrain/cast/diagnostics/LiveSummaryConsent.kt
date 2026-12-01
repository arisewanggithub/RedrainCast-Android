package dev.redrain.cast.diagnostics

/** Process-only collection consent is independent of saved legacy LAN access and per-cast probe opt-in. */
internal class LiveSummaryConsent(
    private val featureAvailable: () -> Boolean,
    private val revokeCapture: (Long) -> Unit
) {
    constructor(revokeCapture: (Long) -> Unit) : this({ LiveSummaryFeature.available }, revokeCapture)

    data class Display(val destination: String, val retention: String, val collecting: Boolean)
    data class Snapshot(val epoch: Long, val display: Display)
    private var generation = 0L
    private var display: Display? = null

    @Synchronized fun grant(
        destination: String, retention: String, acknowledgedDelegation: Boolean, acknowledgedRisk: Boolean
    ): Long {
        if (destination.isBlank() || retention.isBlank() || !acknowledgedDelegation || !acknowledgedRisk)
            throw DiagnosticError("PERMISSION_REQUIRED")
        if (!featureAvailable()) throw DiagnosticError("STATE_UNAVAILABLE")
        display?.let { current ->
            if (current.destination != destination || current.retention != retention)
                throw DiagnosticError("BUSY")
            return generation
        }

        if (generation == Long.MAX_VALUE) throw DiagnosticError("STATE_UNAVAILABLE")
        generation++
        display = Display(destination, retention, collecting = false)
        return generation
    }

    @Synchronized fun allowed(epoch: Long): Boolean = display != null && epoch == generation
    @Synchronized fun status(): Display? = display
    @Synchronized fun snapshot(): Snapshot? = display?.let { Snapshot(generation, it) }
    @Synchronized fun collecting(epoch: Long, value: Boolean): Boolean {
        if (!allowed(epoch)) return false
        display = checkNotNull(display).copy(collecting = value)
        return true
    }

    fun revoke() {
        val revokedEpoch = synchronized(this) {
            val previous = generation.takeIf { display != null }
            display = null
            if (generation != Long.MAX_VALUE) generation++
            previous
        }
        revokedEpoch?.let(revokeCapture)
    }
}

internal class LiveCaptureDisplayFence(
    private val consent: LiveSummaryConsent,
    private val consentEpoch: Long,
    private val currentOwner: () -> Any?
) {
    private var owner: Any? = null
    private var captureEpoch = 0L
    private var captureId: String? = null
    private var revision = 0

    @Synchronized fun update(event: LiveSenderCaptureState): Boolean {
        if (!consent.allowed(consentEpoch) || event.owner !== currentOwner()) return false
        if (event.captureEpoch <= 0) throw DiagnosticError("STATE_UNAVAILABLE")
        if (owner === event.owner) {
            if (event.captureEpoch < captureEpoch) return false
            if (event.captureEpoch == captureEpoch &&
                (event.captureId != captureId || event.revision <= revision)) return false
        }
        owner = event.owner
        captureEpoch = event.captureEpoch
        captureId = event.captureId
        revision = event.revision
        return consent.collecting(consentEpoch, event.collecting)
    }
}
