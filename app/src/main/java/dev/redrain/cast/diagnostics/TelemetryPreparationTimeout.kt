package dev.redrain.cast.diagnostics

import org.json.JSONObject

internal data class TelemetryPreparationTimeout(
    val phase: ReceiverTelemetrySession.PreparationPhase, val elapsedNs: Long, val activeProducers: Int
) {
    fun json() = JSONObject().put("phase", phase.name).put("elapsedNs", "$elapsedNs")
        .put("activeProducers", activeProducers)
}
