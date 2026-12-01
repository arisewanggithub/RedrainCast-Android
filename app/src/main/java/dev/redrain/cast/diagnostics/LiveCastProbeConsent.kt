package dev.redrain.cast.diagnostics

import dev.screencopy.sender.ReceiverTarget

internal class LiveCastProbeConsent(
    private val featureAvailable: () -> Boolean = { LiveSummaryFeature.available }
) {
    internal class Selection internal constructor(
        internal val identity: Any,
        internal val host: String,
        internal val port: Int
    )

    private var selected: Selection? = null
    private var captured: Selection? = null

    @Synchronized fun select(target: ReceiverTarget, acknowledgedLegacyRisk: Boolean) {
        if (!acknowledgedLegacyRisk) throw DiagnosticError("PERMISSION_REQUIRED")
        if (!featureAvailable()) {
            selected = null
            captured = null
            throw DiagnosticError("STATE_UNAVAILABLE")
        }
        selected = Selection(Any(), target.host, target.port)
        captured = null
    }

    @Synchronized fun capture(target: ReceiverTarget): Selection? {
        if (!featureAvailable()) {
            selected = null
            captured = null
            return null
        }
        val choice = selected ?: return null
        selected = null
        captured = choice.takeIf { it.host == target.host && it.port == target.port }
        return captured
    }

    @Synchronized fun allowed(selection: Selection, target: ReceiverTarget): Boolean {
        if (!featureAvailable()) {
            selected = null
            captured = null
            return false
        }
        return captured?.identity === selection.identity &&
            selection.host == target.host && selection.port == target.port
    }

    @Synchronized fun revoke() {
        selected = null
        captured = null
    }
}
