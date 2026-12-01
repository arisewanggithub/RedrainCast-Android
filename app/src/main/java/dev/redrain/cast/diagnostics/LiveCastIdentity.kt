package dev.redrain.cast.diagnostics

import org.json.JSONObject
import java.util.UUID

/** Public correlation identifiers, never media-owner/attach credentials or peer authentication. */
internal data class LivePeerIdentity(
    val senderClockId: String, val senderCastId: String,
    val receiverClockId: String, val receiverCastId: String
) {
    init {
        LiveSummaryWire.identifier(senderClockId)
        require(liveNonce(senderCastId))
        LiveSummaryWire.identifier(receiverClockId)
        LiveSummaryWire.identifier(receiverCastId)
    }

    fun json(): JSONObject = JSONObject().put("senderClockId", senderClockId).put("senderCastId", senderCastId)
        .put("receiverClockId", receiverClockId).put("receiverCastId", receiverCastId)

    companion object {
        fun issue(senderClockId: String, senderCastId: String, receiverClockId: String) =
            LivePeerIdentity(senderClockId, senderCastId, receiverClockId, UUID.randomUUID().toString())

        fun parse(value: Any?): LivePeerIdentity {
            require(value is JSONObject && value.keys().asSequence().toSet() ==
                setOf("senderClockId", "senderCastId", "receiverClockId", "receiverCastId"))
            return LivePeerIdentity(LiveSummaryWire.identifier(value.opt("senderClockId")),
                LiveSummaryWire.identifier(value.opt("senderCastId")), LiveSummaryWire.identifier(value.opt("receiverClockId")),
                LiveSummaryWire.identifier(value.opt("receiverCastId")))
        }
    }
}

internal data class LiveCastIdentity(val session: Long, val peer: LivePeerIdentity) {
    init { require(session > 0) }
    fun json(): JSONObject = JSONObject().put("session", session.toString()).put("peer", peer.json())

    companion object {
        fun parse(value: Any?): LiveCastIdentity {
            require(value is JSONObject && value.keys().asSequence().toSet() == setOf("session", "peer"))
            return LiveCastIdentity(LiveSummaryWire.positive(value.opt("session")),
                LivePeerIdentity.parse(value.opt("peer")))
        }
    }
}
