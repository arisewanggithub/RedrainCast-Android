package dev.redrain.cast.diagnostics

import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/** Admitted cast ownership is independent of the replaceable diagnostic capture. */
internal class LiveSenderSessions {
    class TrackEvidence private constructor(val applicability: LiveTrackApplicability) {
        companion object {
            fun validated(videoRequested: Boolean?, audioRequested: Boolean?, acceptedTracks: Set<Int>?): TrackEvidence {
                require(acceptedTracks == null || acceptedTracks.all { it in 1..2 })
                fun track(requested: Boolean?, id: Int): String {
                    if (requested == null || acceptedTracks == null) return "unknown"
                    if (requested != acceptedTracks.contains(id)) throw DiagnosticError("PROTOCOL")
                    return if (requested) "enabled" else "disabled"
                }
                return TrackEvidence(LiveTrackApplicability(track(videoRequested, 1), track(audioRequested, 2)))
            }
        }
    }

    class Admitted internal constructor(
        val owner: Any, val castSocket: Socket, val session: Long,
        internal val mediaOwnerToken: String, val receiverIp: Inet4Address,
        internal val capability: LiveRemoteCapability?,
        val applicability: LiveTrackApplicability,
        val queueSources: (Int) -> LiveQueueSource?, internal val ownerValid: () -> Boolean
    ) {
        internal val alive = AtomicBoolean(true)
        internal val epochs = LiveCaptureEpochs()
        internal fun valid() = alive.get() && !castSocket.isClosed && castSocket.isConnected &&
            castSocket.inetAddress == receiverIp && ownerValid()
    }

    private var current: Admitted? = null
    @Volatile private var retirement: ((Admitted) -> Unit)? = null

    fun registerAdmitted(
        owner: Any, castSocket: Socket, session: Long, mediaOwnerToken: String,
        receiverIp: Inet4Address, capability: LiveRemoteCapability?, tracks: TrackEvidence,
        queueSources: (Int) -> LiveQueueSource?, ownerValid: () -> Boolean
    ): Admitted {
        require(session > 0 && mediaOwnerToken.matches(Regex("[0-9a-fA-F]{64}")))
        require(castSocket.isConnected && !castSocket.isClosed && castSocket.inetAddress == receiverIp)
        val next = Admitted(owner, castSocket, session, mediaOwnerToken, receiverIp, capability,
            tracks.applicability, queueSources, ownerValid)
        val previous = synchronized(this) {
            check(current?.owner !== owner) { "An admitted owner cannot be registered twice" }
            val old = current
            old?.alive?.set(false)
            current = next
            old
        }
        previous?.let {
            it.capability?.retire()
            retirement?.invoke(it)
        }
        return next
    }

    fun retireOwner(owner: Any) {
        val old = synchronized(this) {
            current?.takeIf { it.owner === owner }?.also {
                it.alive.set(false)
                current = null
            }
        }
        old?.let {
            it.capability?.retire()
            retirement?.invoke(it)
        }
    }

    @Synchronized internal fun onRetirement(callback: (Admitted) -> Unit): AutoCloseable {
        check(retirement == null)
        retirement = callback
        return AutoCloseable {
            synchronized(this) { if (retirement === callback) retirement = null }
        }
    }

    internal fun admitted(): Admitted {
        val value = synchronized(this) { current } ?: throw DiagnosticError("SESSION_ENDED")
        if (!isCurrent(value)) throw DiagnosticError("SESSION_ENDED")
        return value
    }

    internal fun isCurrent(value: Admitted): Boolean {
        if (!synchronized(this) { current === value && value.alive.get() }) return false
        if (!value.valid()) return false
        return synchronized(this) { current === value && value.alive.get() }
    }

    internal fun endpoint(value: Admitted, nowNs: Long): LiveRemoteEndpoint? {
        if (!isCurrent(value)) return null
        val endpoint = value.capability?.current(value.castSocket, value.owner, nowNs) ?: return null
        val numericAddress = value.receiverIp.address.fold(0L) { total, byte ->
            (total shl 8) or (byte.toLong() and 255L)
        }

        return endpoint.takeIf {
            it.address == numericAddress && it.port in 1..65535 &&
                synchronized(this) { current === value && value.alive.get() }
        }
    }

    internal fun identity(value: Admitted, clockId: String): LiveCastIdentity = commit(value) {
        val peer = value.capability?.identity ?: throw DiagnosticError("STATE_UNAVAILABLE")
        if (peer.senderClockId != clockId) throw DiagnosticError("STATE_UNAVAILABLE")
        LiveCastIdentity(value.session, peer)
    }

    internal fun <T> commitExpected(value: Admitted, expected: LiveCastIdentity,
                                    clockId: String, action: () -> T): T = commit(value) {
        if (identity(value, clockId) != expected) throw DiagnosticError("SESSION_ENDED")
        action()
    }

    /** Only short local commits run here; callers must never perform transport or worker I/O. */
    internal fun <T> commit(value: Admitted, action: () -> T): T {
        if (!isCurrent(value)) throw DiagnosticError("SESSION_ENDED")
        return synchronized(this) {
            if (current !== value || !value.alive.get()) throw DiagnosticError("SESSION_ENDED")
            action()
        }
    }
}
