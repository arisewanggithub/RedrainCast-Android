package dev.redrain.cast.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receiver-only ownership. Proofs are issued by the verified platform/sole HELLO gate, not by
 * callers supplying capability flags. All callbacks below are bounded, metadata-only and do no I/O.
 */
internal class LiveReceiverAdmissionRegistry(private val clock: () -> Long?) {
    interface ListenerProof {
        fun snapshot(nowNs: Long): ListenerSnapshot?
        fun retire()
    }
    data class ListenerSnapshot(
        val listener: Any, val localAddress: Long, val port: Int, val interfaceIndex: Int,
        val networkGeneration: Long, val listenerGeneration: Long
    )
    interface CastProof {
        fun matches(castSocket: Any, connectionOwner: Any, listener: ListenerProof, nowNs: Long): Boolean
        fun retire()
    }
    data class Generation(val track: Int, val generation: Int) {
        init { require(track in 1..2 && generation > 0) }
    }
    interface Producer {
        /** Must reserve the actual shared recorder/delegation resources, not a shadow capacity bit. */
        fun reserve(owner: AdmittedOwner, captureOwner: AtomicBoolean): Any
        fun commit(reservation: Any, owner: AdmittedOwner, captureOwner: AtomicBoolean, nowNs: Long): Source
        fun releaseExact(reservation: Any)
    }
    interface Source {
        val captureId: String
        val clockId: String
        val attachedNs: Long
        val initialLeaseDeadlineNs: Long
        fun snapshot(afterSeq: Long, limit: Int): Snapshot
        fun renew(committedNs: Long)
        fun requestStop(frozenNs: Long, deadlineNs: Long)
        fun stopReady(): Boolean
        fun finish(reason: String)
        fun retireExact()
    }
    data class Snapshot(
        val records: List<ByteArray>, val watermarks: JSONArray, val terminalPinned: Boolean
    )
    class AdmittedOwner(
        val owner: Any, val connectionOwner: Any, val castSocket: Any, val session: Long,
        val mediaOwnerToken: String, val applicability: LiveTrackApplicability,
        val generations: () -> List<Generation>?, val producer: Producer,
        val listenerProof: ListenerProof, val negotiatedProof: CastProof,
        val identity: LivePeerIdentity,
        val ownerCurrent: () -> Boolean
    )
    class OwnerHandle internal constructor(owner: AdmittedOwner) {
        internal val identity = WeakReference(owner.owner)
        internal var admittedValue: AdmittedOwner? = owner
        internal val admitted: AdmittedOwner get() = checkNotNull(admittedValue)
        internal var epoch = 0L
        internal var retired = false
        val session: Long = owner.session
    }
    class Reservation internal constructor(
        internal val handle: OwnerHandle, val pairId: String, val epoch: Long,
        val socket: Any, val listener: ListenerProof, val acceptedNs: Long,
        val reservedNs: Long, val helloDeadlineNs: Long, val attachDeadlineNs: Long, val initialLeaseDeadlineNs: Long,
        internal val attachToken: String
    ) {
        internal val captureOwner = AtomicBoolean(true)
        internal val admitted = handle.admitted
        internal var resource: Any? = null
        internal var source: Source? = null
        internal var committed = false
        internal var committing = false
        internal var retired = false
        val session: Long get() = handle.session
        fun ack(): JSONObject = JSONObject().put("role", "diagnostic-live").put("version", 1)
            .put("state", "reserved").put("pairId", pairId).put("captureEpoch", epoch.toString())
    }
    class Rejection(val code: String) : IllegalArgumentException("diagnostic unavailable")

    private val fence = Any()
    private val owners = ArrayList<OwnerHandle>()
    private var slot: Reservation? = null
    private var provisionalConnection: Any? = null
    private var activeConnection: Any? = null
    private var lastNs: Long? = null
    private var clockFailed = false

    private fun now(): Long {
        val value = try { clock() } catch (_: Exception) {
            clockFailed = true
            throw Rejection("PROTOCOL")
        }
        if (clockFailed || value == null || lastNs?.let { LiveSummaryWire.elapsed(it, value) == null } == true) {
            clockFailed = true
            throw Rejection("PROTOCOL")
        }
        lastNs = value
        return value
    }

    fun registerAdmitted(owner: AdmittedOwner): OwnerHandle = synchronized(fence) {
        require(owner.session > 0)
        LiveSummaryWire.tokensEqual(owner.mediaOwnerToken, owner.mediaOwnerToken, false)
        val time = now()
        require(owner.ownerCurrent() && listenerCurrent(owner.listenerProof, time) &&
            owner.negotiatedProof.matches(owner.castSocket, owner.connectionOwner, owner.listenerProof, time))
        owners.removeAll { it.retired && it.identity.get() == null }
        val same = owners.firstOrNull { it.identity.get() === owner.owner }
        if (same != null) {
            require(!same.retired && same.admitted === owner) { "Owner identity cannot be recycled" }
            return@synchronized same
        }
        // Live identities and still-referenced retired owners remain fenced without an unbounded map.
        require(owners.size < 32) { "Receiver owner registry exhausted" }
        OwnerHandle(owner).also { owners.add(it) }
    }

    private fun listenerCurrent(proof: ListenerProof, time: Long): Boolean {
        val view = proof.snapshot(time) ?: return false
        return liveUnicastIpv4(view.localAddress) && view.port in 1..65535 && view.interfaceIndex > 0
    }

    private fun current(handle: OwnerHandle, listener: ListenerProof, time: Long): Boolean {
        if (handle.retired) return false
        val owner = handle.admitted
        return !handle.retired && owner.ownerCurrent() && owner.listenerProof === listener &&
            listenerCurrent(listener, time) &&
            owner.negotiatedProof.matches(owner.castSocket, owner.connectionOwner, listener, time)
    }

    internal fun identityCurrent(handle: OwnerHandle, peer: LivePeerIdentity): Boolean = synchronized(fence) {
        !handle.retired && handle.admitted.identity == peer &&
            current(handle, handle.admitted.listenerProof, now())
    }

    /** One process receiver registry fences provisional capacity across every permitted listener. */
    internal fun claimConnection(identity: Any): Boolean = synchronized(fence) {
        if (provisionalConnection === identity || activeConnection === identity) true
        else if (provisionalConnection != null) false
        else { provisionalConnection = identity; true }
    }

    internal fun releaseConnection(identity: Any) {
        synchronized(fence) {
            if (provisionalConnection === identity) provisionalConnection = null
            if (activeConnection === identity && slot?.socket !== identity) activeConnection = null
        }
    }

    fun reserve(
        handshake: LiveSummaryWire.Handshake, socket: Any, listener: ListenerProof, acceptedNs: Long
    ): Reservation {
        val reservation = synchronized(fence) {
            val time = now()
            val helloDeadline = deadline(acceptedNs, 5_000_000_000L)
            if (LiveSummaryWire.elapsed(acceptedNs, time) == null || time >= helloDeadline ||
                handshake.type != 1) throw Rejection("PROTOCOL")
            val payload = handshake.payload
            // Revalidate public Handshake values; construction alone is not parsed wire evidence.
            LiveSummaryWire.encodeHandshake(1, handshake.session, payload)
            if (payload.has("state")) throw Rejection("PROTOCOL")
            val handle = owners.singleOrNull { it.session == handshake.session && !it.retired }
                ?: throw Rejection("SESSION_ENDED")
            if (!current(handle, listener, time)) throw Rejection("SESSION_ENDED")
            handle.admitted.identity.let { peer ->
                val expected = try { LiveCastIdentity.parse(payload.opt("expected")) }
                catch (_: IllegalArgumentException) { throw Rejection("PROTOCOL") }
                if (expected.session != handle.session || expected.peer != peer)
                    throw Rejection("SESSION_ENDED")
            }
            if (!LiveSummaryWire.tokensEqual(payload.opt("ownerToken"), handle.admitted.mediaOwnerToken, false))
                throw Rejection("PROTOCOL")
            val epoch = LiveSummaryWire.positive(payload.opt("captureEpoch"))
            if (handle.epoch == Long.MAX_VALUE) throw Rejection("EPOCH_EXHAUSTED")
            if (epoch <= handle.epoch) throw Rejection("PROTOCOL")
            handle.epoch = epoch
            // An otherwise-valid BUSY consumes the epoch without invalidating the existing handle.
            if (slot != null) throw Rejection("BUSY")
            if (activeConnection != null && activeConnection !== socket) throw Rejection("BUSY")
            val until = deadline(time, 5_000_000_000L)
            val leaseUntil = deadline(time, 60_000_000_000L)
            val created = Reservation(handle, LiveSummaryWire.identifier(payload.opt("pairId")), epoch, socket,
                listener, acceptedNs, time, helloDeadline, until, leaseUntil, payload.getString("attachToken"))
            activeConnection = socket
            if (provisionalConnection === socket) provisionalConnection = null
            created.also { slot = it }
        }
        try {
            val resource = reservation.admitted.producer.reserve(
                reservation.admitted, reservation.captureOwner)
            val late = synchronized(fence) {
                if (reservation.retired) true
                else {
                    reservation.resource = resource
                    false
                }
            }
            if (late) {
                reservation.admitted.producer.releaseExact(resource)
                throw Rejection("SESSION_ENDED")
            }
            synchronized(fence) {
                if (!validLocked(reservation, now(), minOf(reservation.attachDeadlineNs, reservation.helloDeadlineNs)))
                    throw Rejection("SESSION_ENDED")
            }
            return reservation
        } catch (error: Exception) {
            release(reservation)
            if (error is Rejection) throw error
            throw Rejection(if (error is DiagnosticError && error.code in
                setOf("BUSY", "CAPTURE_ACTIVE", "RETAINED_CAPTURE_EXISTS")) "BUSY" else "PROTOCOL")
        }
    }

    fun commitAttach(reservation: Reservation, attach: JSONObject): LiveReceiverSession {
        val committedAt = synchronized(fence) {
            val time = now()
            if (!validLocked(reservation, time, reservation.attachDeadlineNs) ||
                reservation.committed || reservation.committing)
                throw Rejection("SESSION_ENDED")
            val validation = LiveSummaryWire.Binding(reservation.pairId, reservation.epoch,
                reservation.session, "validation", "validation", "receiver")
            LiveSummaryWire.validateAttach(attach, validation, reservation.attachToken)
            reservation.admitted.identity.let { peer ->
                val expected = try { LiveCastIdentity.parse(attach.opt("expected")) }
                catch (_: IllegalArgumentException) { throw Rejection("PROTOCOL") }
                if (expected.session != reservation.session || expected.peer != peer)
                    throw Rejection("SESSION_ENDED")
            }
            reservation.committing = true
            time
        }
        try {
            val producer = reservation.admitted.producer
            val source = producer.commit(checkNotNull(reservation.resource),
                reservation.admitted, reservation.captureOwner, committedAt)
            val late = synchronized(fence) {
                if (reservation.retired) true
                else { reservation.source = source; false }
            }
            if (late) {
                source.retireExact()
                throw Rejection("SESSION_ENDED")
            }
            synchronized(fence) {
                if (!validLocked(reservation, now(), reservation.attachDeadlineNs))
                    throw Rejection("SESSION_ENDED")
                LiveSummaryWire.identifier(source.captureId); LiveSummaryWire.identifier(source.clockId)
                if (source.initialLeaseDeadlineNs != reservation.initialLeaseDeadlineNs)
                    throw Rejection("PROTOCOL")
                reservation.committed = true
            }
            return LiveReceiverSession(this, reservation, source, clock)
        } catch (error: Exception) {
            release(reservation)
            throw if (error is Rejection) error else Rejection("PROTOCOL")
        }
    }

    internal fun valid(reservation: Reservation, deadlineNs: Long): Boolean = synchronized(fence) {
        try { validLocked(reservation, now(), deadlineNs) } catch (_: Exception) { false }
    }
    private fun validLocked(reservation: Reservation, time: Long, limit: Long): Boolean =
        slot === reservation && !reservation.retired && reservation.captureOwner.get() &&
            time < limit && current(reservation.handle, reservation.listener, time)

    internal fun admitted(reservation: Reservation): AdmittedOwner = reservation.admitted
    internal fun fence(reservation: Reservation) {
        synchronized(fence) { reservation.captureOwner.set(false) }
    }

    fun release(reservation: Reservation) {
        val cleanup = synchronized(fence) {
            if (reservation.retired) return
            reservation.retired = true
            reservation.captureOwner.set(false)
            if (slot === reservation) {
                slot = null
                if (activeConnection === reservation.socket) activeConnection = null
            }
            reservation.source to reservation.resource
        }
        // No registry/owner lock during producer cleanup, and never release another reservation.
        try { cleanup.first?.retireExact() }
        finally { cleanup.second?.let { reservation.admitted.producer.releaseExact(it) } }
    }

    fun revoke(handle: OwnerHandle) {
        val state = synchronized(fence) {
            if (handle.retired) return
            handle.retired = true
            handle.admitted to slot?.takeIf { it.handle === handle }?.also { it.captureOwner.set(false) }
        }
        try { state.first.negotiatedProof.retire() }
        finally {
            try { state.second?.let(::release) }
            finally { synchronized(fence) { handle.admittedValue = null } }
        }
    }

    fun revokeOwner(owner: Any) {
        val handles = synchronized(fence) { owners.filter { it.identity.get() === owner } }
        handles.forEach(::revoke)
    }

    companion object {
        data class Proofs(val listener: ListenerProof, val cast: CastProof)

        private class IssuedListener(val ready: ReadyLiveListener) : ListenerProof {
            private var consumer: LiveListenerConsumer? = null
            private var consumerOwner: Any? = null

            @Synchronized fun claim(owner: Any, nowNs: Long): Boolean {
                consumer?.let { return consumerOwner === owner && it.current(owner, nowNs) != null }
                val claim = ready.claimConsumer(owner, nowNs) ?: return false
                consumerOwner = owner
                consumer = claim
                return true
            }

            @Synchronized override fun snapshot(nowNs: Long): ListenerSnapshot? {
                val value = consumer?.current(checkNotNull(consumerOwner), nowNs)
                    ?: (if (consumer == null) ready.productionSnapshot(nowNs) else null)
                    ?: return null
                if (value.role != LiveListenerRole.RECEIVER_LANE) return null
                return ListenerSnapshot(value.listener, value.localAddress, value.port, value.interfaceIndex,
                    value.networkGeneration, value.listenerGeneration)
            }
            override fun retire() {
                val state = synchronized(this) { consumerOwner to consumer }
                state.second?.retire(checkNotNull(state.first))
                ready.retire()
            }
        }

        fun listenerProof(ready: ReadyLiveListener): ListenerProof = IssuedListener(ready)
        internal fun issuedListener(proof: ListenerProof): Boolean = proof is IssuedListener
        internal fun claimListener(proof: ListenerProof, owner: Any, nowNs: Long): Boolean =
            (proof as? IssuedListener)?.claim(owner, nowNs) == true

        fun castProof(
            ready: ReadyLiveListener, consumed: LiveNegotiatedCastProof, listener: ListenerProof
        ): CastProof {
            require(listener is IssuedListener && listener.ready === ready)
            return object : CastProof {
                override fun matches(
                    castSocket: Any, connectionOwner: Any, suppliedListener: ListenerProof, nowNs: Long
                ): Boolean = suppliedListener === listener &&
                    consumed.matches(castSocket, connectionOwner, ready, nowNs)
                override fun retire() = consumed.retire()
            }
        }

        /** Production adapters can only wrap opaque platform/gate-issued proofs. */
        fun proofs(ready: ReadyLiveListener, consumed: LiveNegotiatedCastProof): Proofs {
            val listener = listenerProof(ready)
            return Proofs(listener, castProof(ready, consumed, listener))
        }

        internal fun deadline(time: Long, duration: Long): Long =
            try { Math.addExact(time, duration) } catch (_: ArithmeticException) { throw Rejection("PROTOCOL") }
    }
}

/** Uses the actual shared recorder's atomic reservation and pinned snapshot, including legacy conflicts. */
internal class LiveReceiverRecorderProducer(
    private val recorder: DiagnosticRecorder,
    private val audioSource: () -> LiveAudioSource?,
    private val queueSources: (Int) -> LiveQueueSource?
) : LiveReceiverAdmissionRegistry.Producer {
    override fun reserve(owner: LiveReceiverAdmissionRegistry.AdmittedOwner, captureOwner: AtomicBoolean): Any =
        recorder.reserveLiveSummary("receiver", owner.session, captureOwner)

    override fun commit(
        reservation: Any, owner: LiveReceiverAdmissionRegistry.AdmittedOwner,
        captureOwner: AtomicBoolean, nowNs: Long
    ): LiveReceiverAdmissionRegistry.Source {
        val exact = reservation as DiagnosticRecorder.LiveReservation
        try {
            val result = recorder.commitLiveReservation(exact, audioSource, nowNs, owner.applicability, queueSources)
            val id = LiveSummaryWire.identifier(result.opt("captureId"))
            val sourceClockId = LiveSummaryWire.identifier(result.opt("clockId"))
            val attached = LiveSummaryWire.signed(result.opt("startedNs"))
            val expires = LiveSummaryWire.signed(result.opt("expiresNs"))
            return object : LiveReceiverAdmissionRegistry.Source {
                override val captureId = id
                override val clockId = sourceClockId
                override val attachedNs = attached
                override val initialLeaseDeadlineNs = expires
                override fun snapshot(afterSeq: Long, limit: Int): LiveReceiverAdmissionRegistry.Snapshot {
                    val value = recorder.liveLaneSnapshot(id, afterSeq, limit)
                    return LiveReceiverAdmissionRegistry.Snapshot(value.records, value.watermarks, value.terminalPinned)
                }
                override fun renew(committedNs: Long) = recorder.commitLiveLease(id, committedNs)
                override fun requestStop(frozenNs: Long, deadlineNs: Long) {
                    recorder.fenceLiveSummaryAdmissions(id, frozenNs, deadlineNs)
                    recorder.prepareLiveSummaryStop(id)
                }
                override fun stopReady(): Boolean = recorder.isLiveSummaryStopReady(id)
                override fun finish(reason: String) { recorder.end(id, reason) }
                override fun retireExact() = recorder.retireLiveCapture(id, captureOwner)
            }
        } catch (error: Exception) {
            recorder.retireLiveCapture(exact.captureId, captureOwner)
            throw error
        }
    }
    override fun releaseExact(reservation: Any) =
        recorder.releaseLiveReservation(reservation as DiagnosticRecorder.LiveReservation)
}
