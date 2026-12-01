package dev.redrain.cast.diagnostics

import org.json.JSONObject

/**
 * Identity values are actual handles, not reusable IDs. The host must serialize all socket,
 * owner, listener and policy mutations with [LiveOfferNegotiation.fence].
 */
internal data class LiveTcpTuple(
    val socket: Any,
    val owner: Any,
    val localAddress: Long,
    val localPort: Int,
    val remoteAddress: Long,
    val remotePort: Int,
    val networkGeneration: Long,
) {
    fun valid(): Boolean = liveUnicastIpv4(localAddress) && liveUnicastIpv4(remoteAddress) &&
        localPort in 1..65535 && remotePort in 1..65535

    fun same(other: LiveTcpTuple): Boolean = socket === other.socket && owner === other.owner &&
        localAddress == other.localAddress && localPort == other.localPort &&
        remoteAddress == other.remoteAddress && remotePort == other.remotePort &&
        networkGeneration == other.networkGeneration
}

internal data class LiveReceiverFence(
    val tuple: LiveTcpTuple,
    val listener: Any,
    val listenerGeneration: Long,
    val policyGeneration: Long,
    val diagnosticPort: Int,
    val permittedAndOpen: Boolean,
    val verifiedInterfaceAndExclusiveBinding: Boolean,
    val completeFeatureReady: Boolean,
) {
    fun eligible(): Boolean = tuple.valid() && permittedAndOpen &&
        verifiedInterfaceAndExclusiveBinding && completeFeatureReady && diagnosticPort in 1..65535

    fun same(other: LiveReceiverFence): Boolean = tuple.same(other.tuple) &&
        listener === other.listener && listenerGeneration == other.listenerGeneration &&
        policyGeneration == other.policyGeneration && diagnosticPort == other.diagnosticPort &&
        eligible() && other.eligible()

    companion object {
        fun fromEndpoint(endpoint: LiveReceiverEndpointProof, ready: ReadyLiveListener,
                         policyGeneration: Long, permitted: Boolean, nowNs: Long): LiveReceiverFence? {
            if (!endpoint.current(nowNs)) return null
            val listener = ready.productionSnapshot(nowNs) ?: return null
            if (listener.role != LiveListenerRole.RECEIVER_LANE ||
                listener.localAddress != endpoint.tuple.localAddress ||
                listener.interfaceIndex != endpoint.network.assignment.index ||
                listener.networkGeneration != endpoint.tuple.networkGeneration) return null
            return LiveReceiverFence(endpoint.tuple, listener.listener, listener.listenerGeneration,
                policyGeneration, listener.port, permitted, true, LiveSummaryFeature.available)
        }
    }
}

internal class LiveAcceptedConnection internal constructor(val tuple: LiveTcpTuple)

/** Bounded causal gate; registration is sealed at complete-frame receipt, before JSON validation. */
internal class LiveOfferNegotiation {
    val fence = Any()
    private class Connection(val context: LiveAcceptedConnection) {
        val tuple: LiveTcpTuple get() = context.tuple
        var sealed = false
        var decided = false
        var pending: Pending? = null
        var completedFence: LiveReceiverFence? = null
        var proof: LiveNegotiatedCastProof? = null
    }
    internal class Pending internal constructor(
        val state: LiveReceiverFence,
        val nonce: String,
        val expiryNs: Long,
    ) {
        internal var replyStarted = false
    }
    private val connections = arrayOfNulls<Connection>(32)
    private var lastNs: Long? = null
    private var failed = false
    private var failureRegulator: LiveUdpRegulator? = null

    /** Once a real responder uses this gate, its clock/expiry failure latches the retained port. */
    fun bindFailureLatch(regulator: LiveUdpRegulator): Boolean = synchronized(fence) {
        if (regulator.port != 27185) return@synchronized false
        val previous = failureRegulator
        if (previous != null && previous !== regulator) {
            previous.fail()
            regulator.fail()
            fail()
            return@synchronized false
        }
        failureRegulator = regulator
        if (failed) regulator.fail()
        !failed && !regulator.isFailed()
    }

    fun accepted(tuple: LiveTcpTuple): Boolean = accept(tuple) != null

    /** Host registers before the accepted connection's single TCP reader starts. */
    fun accept(tuple: LiveTcpTuple): LiveAcceptedConnection? = synchronized(fence) {
        if (failed || !tuple.valid() || connections.any { it?.tuple?.socket === tuple.socket })
            return@synchronized null
        val free = connections.indexOfFirst { it == null }
        if (free < 0) return@synchronized null
        LiveAcceptedConnection(tuple).also { connections[free] = Connection(it) }
    }

    fun retire(socket: Any) = synchronized(fence) {
        for (i in connections.indices) if (connections[i]?.tuple?.socket === socket) {
            connections[i]?.proof?.retire()
            connections[i] = null
        }
    }

    fun retire(context: LiveAcceptedConnection) = synchronized(fence) {
        for (i in connections.indices) if (connections[i]?.context === context) {
            connections[i]?.proof?.retire()
            connections[i] = null
        }
    }

    fun invalidatePending() = synchronized(fence) {
        for (connection in connections) {
            connection?.pending = null
            connection?.completedFence = null
            connection?.proof?.retire()
        }
    }

    /** Called only after budget/strict request validation. current() is metadata-only, never I/O. */
    fun register(
        sourceAddress: Long, receivingAddress: Long, clientPort: Int, serverPort: Int,
        nonce: String, nowNs: Long, current: (LiveTcpTuple) -> LiveReceiverFence?,
    ): Pending? = synchronized(fence) {
        if (!clock(nowNs) || !liveNonce(nonce)) return@synchronized null
        val matches = connections.filterNotNull().filter {
            it.tuple.remoteAddress == sourceAddress && it.tuple.localAddress == receivingAddress &&
                it.tuple.remotePort == clientPort && it.tuple.localPort == serverPort
        }
        if (matches.size != 1) return@synchronized null
        val connection = matches.single()
        if (connection.sealed || connection.decided) return@synchronized null
        val state = current(connection.tuple) ?: return@synchronized null
        if (!state.eligible() || !state.tuple.same(connection.tuple)) return@synchronized null
        val prior = connection.pending
        if (prior != null && prior.state.same(state) && nowNs < prior.expiryNs) return@synchronized null
        connection.pending = null
        val expiry = try { Math.addExact(nowNs, 5_000_000_000L) } catch (_: ArithmeticException) {
            fail(); return@synchronized null
        }
        Pending(state, nonce, expiry).also { connection.pending = it }
    }

    fun replyStart(pending: Pending, nowNs: Long, current: LiveReceiverFence): Boolean =
        synchronized(fence) {
            if (!clock(nowNs)) return@synchronized false
            val connection = connections.firstOrNull { it?.tuple?.socket === pending.state.tuple.socket }
                ?: return@synchronized false
            if (connection.sealed || connection.decided || connection.pending !== pending || pending.replyStarted ||
                !pending.state.same(current) || nowNs >= pending.expiryNs) return@synchronized false
            pending.replyStarted = true
            true
        }

    fun replyComplete(pending: Pending, nowNs: Long, current: LiveReceiverFence): Boolean =
        synchronized(fence) {
            if (!clock(nowNs)) return@synchronized false
            val connection = connections.firstOrNull { it?.tuple?.socket === pending.state.tuple.socket }
            // HELLO may legitimately win after reply-start, while the datagram is already in flight.
            connection != null && pending.state.same(current) && nowNs < pending.expiryNs
        }

    /**
     * Invoke once from the single existing parser, only after its complete first HELLO validation.
     * null/wrong/malformed offer means ordinary HELLO. Never splice or reparse a later frame.
     */
    fun completeHello(socket: Any, offeredNonce: String?, validFrame: Boolean,
                      nowNs: Long, current: LiveReceiverFence): Int? = synchronized(fence) {
        val connection = connections.firstOrNull { it?.tuple?.socket === socket } ?: return@synchronized null
        connection.sealed = true
        finishDecision(connection, offeredNonce, validFrame, nowNs, current)?.diagnosticPort
    }

    /** Actual complete Wire frame return seals registration before invoking the existing parser. */
    fun sealCompleteHello(context: LiveAcceptedConnection) = synchronized(fence) {
        connections.firstOrNull { it?.context === context }?.sealed = true
    }

    /**
     * Uses the host's already strict-decoded JSON and successful ordinary HELLO validation.
     * Diagnostic/media/invalid/ordinary first HELLO permanently discards its pending nonce.
     */
    fun finishValidatedHello(context: LiveAcceptedConnection, payload: ByteArray, hello: JSONObject,
                             validOrdinaryHello: Boolean, nowNs: Long, current: LiveReceiverFence,
                             ready: ReadyLiveListener): LiveNegotiatedCastProof? =
        finishValidatedHello(context, hello, validOrdinaryHello && liveBoundedHelloPayload(payload),
            nowNs, current, ready)

    fun finishValidatedHello(context: LiveAcceptedConnection, hello: JSONObject,
                             validOrdinaryHello: Boolean, nowNs: Long, current: LiveReceiverFence,
                             ready: ReadyLiveListener): LiveNegotiatedCastProof? = synchronized(fence) {
        val connection = connections.firstOrNull { it?.context === context } ?: return@synchronized null
        val listener = ready.snapshot(nowNs)
        val listenerMatches = listener != null && listener.role == LiveListenerRole.RECEIVER_LANE &&
            listener.listener === current.listener && listener.listenerGeneration == current.listenerGeneration &&
            listener.localAddress == current.tuple.localAddress && listener.port == current.diagnosticPort &&
            listener.networkGeneration == current.tuple.networkGeneration
        val completed = finishDecision(connection, LiveUdpCodec.offeredNonce(hello.opt("liveSummary")),
            validOrdinaryHello && listenerMatches, nowNs, current) ?: return@synchronized null
        connection.completedFence = completed
        LiveNegotiatedCastProof.issue(this, context, ready, nowNs).also { connection.proof = it }
    }

    internal fun takeCompletedHello(context: LiveAcceptedConnection): LiveReceiverFence? = synchronized(fence) {
        val connection = connections.firstOrNull { it?.context === context } ?: return@synchronized null
        connection.completedFence.also { connection.completedFence = null }
    }

    private fun finishDecision(connection: Connection, offeredNonce: String?, validFrame: Boolean,
                               nowNs: Long, current: LiveReceiverFence): LiveReceiverFence? {
        if (!clock(nowNs)) return null
        if (connection.decided) return null
        connection.decided = true
        val pending = connection.pending
        connection.pending = null
        if (!connection.sealed || !validFrame || pending == null || !liveNonce(offeredNonce) ||
            offeredNonce != pending.nonce || !pending.state.same(current) ||
            nowNs >= pending.expiryNs) return null
        return current
    }

    private fun clock(nowNs: Long): Boolean {
        if (failed) return false
        val previous = lastNs
        try {
            if (previous != null) {
                if (nowNs < previous) throw ArithmeticException()
                Math.subtractExact(nowNs, previous)
            }
            lastNs = nowNs
            return true
        } catch (_: ArithmeticException) { fail(); return false }
    }

    private fun fail() {
        failed = true
        failureRegulator?.fail()
        for (connection in connections) {
            connection?.pending = null
            connection?.completedFence = null
            connection?.proof?.retire()
        }
    }
}

internal fun liveNonce(value: String?): Boolean =
    value != null && value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** Host generations must change on every retirement/revocation, including false-to-true returns. */
internal data class LiveProbePolicy(
    val ownerGeneration: Long,
    val policyGeneration: Long,
    val cancellationGeneration: Long,
    val probeOptIn: Boolean = false,
    val permitted: Boolean = false,
    val verifiedInterfaceAndExclusiveBinding: Boolean = false,
    val completeFeatureReady: Boolean = false,
)

/**
 * One current snapshot, sampled under the host fence. castViable MUST independently establish
 * the existing cast's cancellation/deadline validity; the nullable live clock cannot establish it.
 */
internal data class LiveSenderSnapshot(
    val tuple: LiveTcpTuple,
    val policy: LiveProbePolicy,
    val castViable: Boolean,
    val socketOpen: Boolean,
    val noHelloBytes: Boolean,
    val independentDeadlineNs: Long,
    val controlProof: LiveManagedControlProof? = null,
) {
    fun ordinaryViable(): Boolean = castViable && socketOpen && noHelloBytes
    fun liveEligible(): Boolean = ordinaryViable() && tuple.valid() && policy.probeOptIn &&
        policy.permitted && policy.verifiedInterfaceAndExclusiveBinding && policy.completeFeatureReady
}

/** Opaque, single-use preparation token; neither an exposed nonce nor permission to write. */
internal class HelloPlan internal constructor(private val model: Any, private val epoch: Any) {
    private var spent = false
    @Synchronized internal fun take(model: Any, epoch: Any): Boolean {
        if (spent || this.model !== model || this.epoch !== epoch) return false
        spent = true
        return true
    }
    @Synchronized internal fun retire() { spent = true }
}

/**
 * Historical admission for the currently held host writer gate, not transferable write authority.
 * The host must construct fresh ordinary HELLO, apply an Offered value only there, release owner
 * synchronization, and immediately write the same actual socket with no intervening await.
 * This is not actual OS-byte proof; later revocation cannot retract an in-flight write.
 */
internal sealed class LiveHelloAdmission {
    class Offered internal constructor(private val socket: Any, probeNonce: String) : LiveHelloAdmission() {
        init { require(liveNonce(probeNonce)) }
        private var nonce: String? = probeNonce
        private var used = false
        private val admittedNonce = probeNonce

        /** A wrong socket burns the token too; there is no transferable raw nonce accessor. */
        @Synchronized internal fun takeNonce(expectedSocket: Any): String? {
            val value = nonce
            nonce = null
            if (socket === expectedSocket && value != null) used = true
            return if (socket === expectedSocket) value else null
        }
        @Synchronized internal fun wasTakenOn(expectedSocket: Any): Boolean = used && socket === expectedSocket
        @Synchronized internal fun matchesIdentity(expectedSocket: Any, identity: LivePeerIdentity): Boolean =
            used && socket === expectedSocket && identity.senderCastId == admittedNonce
    }
    object Ordinary : LiveHelloAdmission()
    object CastNotViable : LiveHelloAdmission()
}

/** Pure model, created once per logical cast. One probe budget; one bounded current connection. */
internal class LiveLogicalCastProbe {
    internal class Attempt internal constructor(
        internal var tuple: LiveTcpTuple,
        val entryNs: Long,
        val deadlineNs: Long,
        internal val epoch: Any,
        internal var policy: LiveProbePolicy,
        internal var bound: Boolean = true,
    ) {
        internal var nonce: String? = null
        internal var confirmed = false
    }
    private class OfferProof(
        val tuple: LiveTcpTuple, val policy: LiveProbePolicy, val deadlineNs: Long, val nonce: String,
    )
    private class Planned(val token: HelloPlan, var proof: OfferProof?)
    private class Connection(val epoch: Any, var snapshot: LiveSenderSnapshot) {
        var helloAdmitted = false
        var retired = false
        var planned: Planned? = null
        var offered: LiveHelloAdmission.Offered? = null
        var admission: LiveSenderSnapshot? = null
        var ackDecided = false
        var acknowledgedPort: Int? = null
        var acknowledgedIdentity: LivePeerIdentity? = null
        var capability: LiveRemoteCapability? = null
    }
    private val identity = Any()
    private var consumed = false
    private var connection: Connection? = null
    private var lastNs: Long? = null
    private var liveClockFailed = false
    private var active: Attempt? = null

    /** Reserve before nonce creation/local work, including local failure and unknown live time. */
    @Synchronized fun enter(current: LiveSenderSnapshot, nowNs: Long?): Attempt? {
        if (!current.policy.probeOptIn || consumed) return null
        consumed = true
        val conn = observeConnection(current)
        if (conn.helloAdmitted || conn.retired || conn.planned != null) return null
        if (!liveClock(nowNs) || !current.liveEligible()) return null
        val now = nowNs ?: return null
        val deadline = try { minOf(Math.addExact(now, 1_000_000_000L), current.independentDeadlineNs) }
            catch (_: ArithmeticException) { failLiveClock(); return null }
        if (now >= deadline) return null
        return Attempt(current.tuple, now, deadline, conn.epoch, current.policy).also { active = it }
    }

    /** Production reserves before public interface/binding queries; those queries cannot mint proof. */
    @Synchronized fun reserveProbe(current: LiveSenderSnapshot, nowNs: Long?): Attempt? {
        if (!current.policy.probeOptIn || consumed) return null
        consumed = true
        val conn = observeConnection(current)
        if (conn.retired || conn.helloAdmitted || conn.planned != null || !current.ordinaryViable() ||
            !current.tuple.valid() || !current.policy.completeFeatureReady || !liveClock(nowNs)) return null
        val now = nowNs ?: return null
        val deadline = try { minOf(Math.addExact(now, 1_000_000_000L), current.independentDeadlineNs) }
            catch (_: ArithmeticException) { failLiveClock(); return null }
        if (now >= deadline) return null
        return Attempt(current.tuple, now, deadline, conn.epoch, current.policy, false).also { active = it }
    }

    /** Called only after actual network association and exclusive UDP binding are verified. */
    @Synchronized fun bindProbe(attempt: Attempt, current: LiveSenderSnapshot, nowNs: Long?): Boolean {
        val conn = connection ?: return false
        if (active !== attempt || attempt.bound || conn.epoch !== attempt.epoch ||
            !attempt.tuple.copy(networkGeneration = current.tuple.networkGeneration).same(current.tuple) ||
            attempt.policy.ownerGeneration != current.policy.ownerGeneration ||
            attempt.policy.policyGeneration != current.policy.policyGeneration ||
            attempt.policy.cancellationGeneration != current.policy.cancellationGeneration ||
            !current.liveEligible() || !liveClock(nowNs) || nowNs == null ||
            nowNs >= minOf(attempt.deadlineNs, current.independentDeadlineNs)) return false
        attempt.tuple = current.tuple
        attempt.policy = current.policy
        attempt.bound = true
        conn.snapshot = current
        return true
    }

    @Synchronized fun setNonce(attempt: Attempt, nonce: String): Boolean {
        if (liveClockFailed || active !== attempt || attempt.nonce != null || !liveNonce(nonce)) return false
        attempt.nonce = nonce
        return true
    }

    @Synchronized fun current(attempt: Attempt, current: LiveSenderSnapshot, nowNs: Long?): Boolean {
        if (active !== attempt || !attempt.bound) return false
        val conn = connection ?: return false
        // A late probe callback cannot install/retire a successor connection or its plan.
        if (conn.epoch !== attempt.epoch) return false
        if (!conn.snapshot.tuple.same(current.tuple)) { discard(attempt); return false }
        observePolicy(conn, current)
        if (active !== attempt || conn.retired || conn.helloAdmitted ||
            !current.liveEligible() || attempt.policy != current.policy) return false
        if (!liveClock(nowNs)) return false
        val now = nowNs ?: return false
        if (now >= minOf(attempt.deadlineNs, current.independentDeadlineNs)) {
            discard(attempt)
            return false
        }
        return true
    }

    @Synchronized fun confirm(attempt: Attempt, current: LiveSenderSnapshot, nonce: String,
                              nowNs: Long?): Boolean {
        if (attempt.confirmed || !this.current(attempt, current, nowNs) || nonce != attempt.nonce) return false
        attempt.confirmed = true
        return true
    }

    @Synchronized fun discard(attempt: Attempt) {
        attempt.confirmed = false
        attempt.nonce = null
        if (active === attempt) active = null
    }

    /**
     * May run before writer acquisition. Detaches the candidate into a bounded, opaque plan.
     * A fresh preparation is required for a replacement TCP socket, even for ordinary HELLO.
     */
    @Synchronized fun prepareHello(current: LiveSenderSnapshot): HelloPlan? {
        val conn = observeConnection(current)
        if (conn.retired || conn.helloAdmitted || !current.ordinaryViable()) return null
        if (conn.planned != null) return null
        val attempt = active?.takeIf { it.confirmed && it.epoch === conn.epoch &&
            it.tuple.same(current.tuple) && it.policy == current.policy && current.liveEligible() }
        val proof = attempt?.nonce?.let { OfferProof(attempt.tuple, attempt.policy, attempt.deadlineNs, it) }
        active?.let { discard(it) }
        val token = HelloPlan(identity, conn.epoch)
        conn.planned = Planned(token, proof)
        return token
    }

    /**
     * Invoke synchronously AFTER writer acquisition under the current host ownership/policy fence.
     * The snapshot must describe the actual socket to be written, never the preparation snapshot.
     * Releases this model's monitor on return; do not retain the result for a later write.
     */
    @Synchronized fun admitHello(plan: HelloPlan?, current: LiveSenderSnapshot,
                                liveNowNs: Long?): LiveHelloAdmission {
        val conn = connection ?: return LiveHelloAdmission.CastNotViable
        if (conn.snapshot.tuple.socket !== current.tuple.socket) return LiveHelloAdmission.CastNotViable
        if (plan != null && !plan.take(identity, conn.epoch)) return LiveHelloAdmission.CastNotViable
        val prepared = conn.planned?.takeIf { it.token === plan }
        observePolicy(conn, current)
        if (conn.retired || conn.helloAdmitted || !current.ordinaryViable()) {
            invalidateProof(conn)
            return LiveHelloAdmission.CastNotViable
        }
        val proof = prepared?.proof
        val nonce = if (proof != null && current.liveEligible() &&
            proof.tuple.same(current.tuple) && proof.policy == current.policy &&
            liveClock(liveNowNs) && liveNowNs != null &&
            liveNowNs < minOf(proof.deadlineNs, current.independentDeadlineNs)) proof.nonce else null
        conn.helloAdmitted = true
        invalidateProof(conn)
        conn.admission = current
        return if (nonce != null) LiveHelloAdmission.Offered(current.tuple.socket, nonce).also { conn.offered = it }
            else LiveHelloAdmission.Ordinary
    }

    /** Host invokes only after complete valid receiver HELLO, on this exact offered TCP socket. */
    @Synchronized fun finishHello(current: LiveSenderSnapshot, response: JSONObject, liveNowNs: Long?,
                                  currentOwner: () -> LiveSenderSnapshot?): LiveRemoteCapability? {
        val conn = connection ?: return null
        if (conn.snapshot.tuple.socket !== current.tuple.socket || conn.ackDecided) return null
        conn.ackDecided = true
        val admission = conn.admission ?: return null
        if (conn.retired || !conn.helloAdmitted || conn.offered?.wasTakenOn(current.tuple.socket) != true ||
            !current.tuple.same(admission.tuple) || current.policy != admission.policy ||
            !current.castViable || !current.socketOpen || current.noHelloBytes ||
            !liveClock(liveNowNs) || liveNowNs == null ||
            liveNowNs >= minOf(admission.independentDeadlineNs, current.independentDeadlineNs)) return null
        val acknowledgement = response.opt("liveSummary") as? JSONObject ?: return null
        if (acknowledgement.keys().asSequence().toSet() != setOf("version", "port", "identity") ||
            acknowledgement.opt("version") != 1) return null
        val port = acknowledgement.opt("port") as? Int ?: return null
        if (port !in 1..65535) return null
        val peer = try { LivePeerIdentity.parse(acknowledgement.opt("identity")) }
        catch (_: IllegalArgumentException) { return null }
        if (conn.offered?.matchesIdentity(current.tuple.socket, peer) != true) return null
        conn.acknowledgedIdentity = peer
        conn.acknowledgedPort = port
        return LiveRemoteCapability.issue(this, current, liveNowNs, currentOwner).also { conn.capability = it }
    }

    /** Production uses exact received bytes for limits; the host has already performed strict JSON parsing. */
    fun finishHelloPayload(current: LiveSenderSnapshot, payload: ByteArray, validatedHello: JSONObject,
                           liveNowNs: Long?, currentOwner: () -> LiveSenderSnapshot?): LiveRemoteCapability? {
        if (!liveHelloPayloadBounded(payload)) {
            synchronized(this) {
                connection?.takeIf { it.snapshot.tuple.socket === current.tuple.socket }?.ackDecided = true
            }
            return null
        }
        return finishHello(current, validatedHello, liveNowNs, currentOwner)
    }

    internal fun takeAcknowledgedPort(socket: Any): Int? {
        val conn = connection ?: return null
        if (conn.snapshot.tuple.socket !== socket) return null
        return conn.acknowledgedPort.also { conn.acknowledgedPort = null }
    }

    internal fun takeAcknowledgedIdentity(socket: Any): LivePeerIdentity? =
        connection?.takeIf { it.snapshot.tuple.socket === socket }?.let {
            it.acknowledgedIdentity.also { _ -> it.acknowledgedIdentity = null }
        }

    @Synchronized fun retireConnection(socket: Any) {
        val conn = connection ?: return
        if (conn.snapshot.tuple.socket !== socket) return
        conn.retired = true
        invalidateProof(conn)
        conn.planned?.token?.retire()
        conn.capability?.retire()
    }

    /** Structural depth count only; no second HELLO parser or reserialization of received bytes. */
    internal fun liveHelloPayloadBounded(payload: ByteArray): Boolean = liveBoundedHelloPayload(payload)

    private fun observeConnection(current: LiveSenderSnapshot): Connection {
        val previous = connection
        if (previous != null && previous.snapshot.tuple.socket === current.tuple.socket) {
            observePolicy(previous, current)
            return previous
        }
        if (previous != null) {
            previous.retired = true
            invalidateProof(previous)
            previous.planned?.token?.retire()
            previous.capability?.retire()
        }
        return Connection(Any(), current).also {
            connection = it
            observePolicy(it, current)
        }
    }

    private fun observePolicy(conn: Connection, current: LiveSenderSnapshot) {
        if (!conn.snapshot.tuple.same(current.tuple) || conn.snapshot.policy != current.policy ||
            !current.castViable || !current.socketOpen) conn.capability?.retire()
        if (!conn.snapshot.tuple.same(current.tuple) || conn.snapshot.policy != current.policy ||
            !current.ordinaryViable() || !current.liveEligible()) invalidateProof(conn)
        conn.snapshot = current
        if (!current.socketOpen) conn.retired = true
        if (!current.noHelloBytes) conn.helloAdmitted = true
    }

    private fun invalidateProof(conn: Connection) {
        active?.takeIf { it.epoch === conn.epoch }?.let { discard(it) }
        // Keep the pending token so a live-only revoke can still admit ordinary HELLO once.
        conn.planned?.proof = null
    }

    private fun liveClock(nowNs: Long?): Boolean {
        if (liveClockFailed) return false
        try {
            if (nowNs == null) throw ArithmeticException()
            lastNs?.let { if (nowNs < it) throw ArithmeticException(); Math.subtractExact(nowNs, it) }
            lastNs = nowNs
            return true
        } catch (_: ArithmeticException) { failLiveClock(); return false }
    }

    private fun failLiveClock() {
        liveClockFailed = true
        connection?.let { invalidateProof(it) }
        connection?.capability?.retire()
    }
}

internal fun liveBoundedHelloPayload(payload: ByteArray): Boolean {
    if (payload.size !in 1..16_384) return false
    var depth = 0
    var quoted = false
    var escaped = false
    for (byte in payload) {
        val char = byte.toInt() and 0xff
        if (quoted) {
            if (escaped) escaped = false
            else if (char == 0x5c) escaped = true
            else if (char == 0x22) quoted = false
        } else when (char) {
            0x22 -> quoted = true
            0x7b, 0x5b -> { depth++; if (depth > 11) return false }
            0x7d, 0x5d -> { depth--; if (depth < 0) return false }
        }
    }
    return depth == 0 && !quoted
}
