package dev.screencopy.sender

import dev.redrain.cast.diagnostics.HelloPlan
import dev.redrain.cast.diagnostics.LiveAndroidNetwork
import dev.redrain.cast.diagnostics.LiveBindingResult
import dev.redrain.cast.diagnostics.LiveCastNetworkSelection
import dev.redrain.cast.diagnostics.LiveControlOwnerStamp
import dev.redrain.cast.diagnostics.LiveCreatedControl
import dev.redrain.cast.diagnostics.LiveNativeIo
import dev.redrain.cast.diagnostics.LiveHelloAdmission
import dev.redrain.cast.diagnostics.LiveLogicalCastProbe
import dev.redrain.cast.diagnostics.LiveNetworkLease
import dev.redrain.cast.diagnostics.LiveNioUdpIo
import dev.redrain.cast.diagnostics.LiveProbePolicy
import dev.redrain.cast.diagnostics.LiveRemoteCapability
import dev.redrain.cast.diagnostics.LiveSenderSnapshot
import dev.redrain.cast.diagnostics.LiveSummaryFeature
import dev.redrain.cast.diagnostics.LiveTcpTuple
import dev.redrain.cast.diagnostics.LiveUdpCodec
import dev.redrain.cast.diagnostics.LiveUdpRuntime
import dev.redrain.cast.diagnostics.LiveUnavailableReason
import dev.redrain.cast.diagnostics.liveIpv4
import org.json.JSONObject
import java.net.Socket
import java.security.SecureRandom

/** Authoritative host fields only; no fabricated diagnostic readiness or network ownership flags. */
internal data class LiveCastSocketState(
    val connection: Socket,
    val owner: Any,
    val ownerGeneration: Long,
    val policyGeneration: Long,
    val cancellationGeneration: Long,
    val castViable: Boolean,
    val noHelloBytes: Boolean,
    val deadlineNs: Long?,
    val admittedSession: Long? = null,
    val probeOptIn: Boolean = false,
    val permitted: Boolean = false,
)

internal fun interface LiveCastSocketOwner {
    /** Cached owner/current control-socket/cancellation/deadline snapshot under the host fence. */
    fun current(connection: Socket): LiveCastSocketState?
    fun construction(): LiveCastConstructionState? = null
}

internal data class LiveCastConstructionState(
    val owner: Any,
    val ownerGeneration: Long,
    val policyGeneration: Long,
    val cancellationGeneration: Long,
    val castViable: Boolean,
    val deadlineNs: Long?,
    val probeOptIn: Boolean = false,
    val permitted: Boolean = false,
)

/**
 * Factory is captured once per cast. target is not capability evidence and supplies no endpoint
 * for probing: only the connected Socket's actual IPv4 tuple is used.
 */
internal fun createLiveCastUdpGate(
    target: ReceiverTarget,
    owner: Any,
    capturedOptIn: Boolean,
    host: LiveCastSocketOwner,
    networks: LiveAndroidNetwork,
    selectedNetwork: LiveCastNetworkSelection? = null,
    now: () -> Long? = { System.nanoTime() },
    unavailable: (LiveUnavailableReason) -> Unit = {},
): LiveCastHelloGate? {
    if (!capturedOptIn || !LiveSummaryFeature.available || selectedNetwork == null ||
        !selectedNetwork.claim(owner)) return null
    // Retain no hostname/discovery hint in the provider.
    return LiveCastUdpProvider(owner, host, networks, selectedNetwork, now, unavailable)
}

/**
 * prepareHello runs on the sender worker BEFORE writer acquisition. admitHello/finishHello read
 * cached tuple/network/host state only. No cast TCP socket is rebound, reopened or closed here.
 * Managed control uses the explicit selected network only when compatible with the captured
 * candidate. Manual targets may still override ordinary media routing.
 */
private class LiveCastUdpProvider(
    private val owner: Any,
    private val host: LiveCastSocketOwner,
    private val networks: LiveAndroidNetwork,
    private val selectedNetwork: LiveCastNetworkSelection,
    private val now: () -> Long?,
    private val unavailable: (LiveUnavailableReason) -> Unit,
) : LiveCastHelloGate {
    private val model = LiveLogicalCastProbe()
    @Volatile private var connection: Socket? = null
    @Volatile private var tuple: LiveTcpTuple? = null
    @Volatile private var association: LiveNetworkLease? = null
    @Volatile private var boundProbe: LiveNioUdpIo? = null
    @Volatile private var plan: HelloPlan? = null
    @Volatile private var managedControl: LiveCreatedControl? = null
    private var incompatibleCandidate = false

    override fun createControlConnection(deadlineNs: Long, candidate: ReceiverTarget): Socket? {
        val state = host.construction() ?: return null
        if (state.owner !== owner || !state.castViable || !state.probeOptIn || !state.permitted) return null
        if (candidate.network != null && candidate.network.networkHandle != selectedNetwork.networkHandle) {
            incompatibleCandidate = true
            report(LiveUnavailableReason.TCP_NETWORK_ASSOCIATION_UNPROVEN)
            return null
        }
        val effectiveDeadline = minOf(deadlineNs, state.deadlineNs ?: deadlineNs)
        val origin = stamp(state)
        return when (val created = LiveNativeIo.createControlConnection(selectedNetwork, origin, effectiveDeadline,
            { host.construction()?.takeIf { it.owner === owner }?.let { stamp(it) } },
            { socket -> host.current(socket)?.takeIf { it.owner === owner && it.connection === socket }?.let { stamp(it) } })) {
            is LiveBindingResult.Unavailable -> { report(created.reason); null }
            is LiveBindingResult.Ready -> {
                managedControl?.proof?.retire()
                managedControl = created.value
                created.value.socket
            }
        }
    }

    override fun prepareHello(connection: Socket) {
        if (this.connection !== connection) {
            this.connection?.let { model.retireConnection(it) }
            this.connection = connection
            association = null
            boundProbe = null
            plan = null
            // Socket endpoint metadata and public network queries are outside owner/writer locks.
            val state = host.current(connection)
            tuple = state?.takeIf { it.connection === connection && it.owner === owner }?.let {
                LiveTcpTuple(connection, owner, liveIpv4(connection.localAddress) ?: 0,
                    connection.localPort, liveIpv4(connection.inetAddress) ?: 0, connection.port, 0)
            }
        }
        val initial = snapshot(connection) ?: return
        val entry = now()
        val attempt = model.reserveProbe(initial, entry)
        if (attempt != null && entry != null) {
            var io: LiveNioUdpIo? = null
            var validReply = false
            var nonce: String? = null
            try {
                val managed = managedControl?.takeIf {
                    it.socket === connection && it.proof.current(connection, owner, entry)
                }
                if (managed == null) {
                    if (!incompatibleCandidate) report(LiveUnavailableReason.TCP_NETWORK_ASSOCIATION_UNPROVEN)
                }
                else {
                        val network = managed.proof.selection.network
                        association = network
                        tuple = tuple?.copy(networkGeneration = network.assignment.networkGeneration)
                        val random = ByteArray(16)
                        SecureRandom().nextBytes(random)
                        val hex = "0123456789abcdef"
                        val selectedNonce = buildString(32) {
                            random.forEach { byte ->
                                val value = byte.toInt() and 0xff
                                append(hex[value ushr 4]); append(hex[value and 15])
                            }
                        }
                        nonce = selectedNonce
                        if (!model.setNonce(attempt, selectedNonce)) return
                        val actual = tuple ?: return
                        when (val opened = LiveUdpRuntime.open(network, 0,
                            actual.remoteAddress to 27185, attempt.deadlineNs, { now() ?: Long.MAX_VALUE })) {
                            is LiveBindingResult.Unavailable -> report(opened.reason)
                            is LiveBindingResult.Ready -> {
                                io = opened.value
                                boundProbe = opened.value
                                val current = snapshot(connection) ?: return
                                if (!model.bindProbe(attempt, current, now())) return
                                val request = LiveUdpCodec.Request(selectedNonce, actual.localPort, actual.remotePort)
                                val bytes = LiveUdpCodec.request(27185, selectedNonce, actual.localPort, actual.remotePort)
                                if (!opened.value.send(bytes, actual.remoteAddress, 27185)) return
                                if (!LiveUdpRuntime.awaitReply(opened.value, attempt.deadlineNs,
                                        { snapshot(connection)?.let { model.current(attempt, it, now()) } == true },
                                        { now() ?: Long.MAX_VALUE })) return
                                val reply = opened.value.receive()
                                validReply = reply != null && reply.sourceAddress == actual.remoteAddress &&
                                    reply.sourcePort == 27185 &&
                                    LiveUdpCodec.parseReply(27185, reply, request) != null
                        }
                    }
                }
            } catch (_: LinkageError) { report(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE) }
            catch (_: Exception) { report(LiveUnavailableReason.IO) }
            finally {
                var closed = true
                try { io?.close() } catch (_: Exception) { closed = false }
                val current = snapshot(connection)
                val completedNonce = nonce
                if (!validReply || !closed || completedNonce == null || current == null ||
                    !model.confirm(attempt, current, completedNonce, now())) model.discard(attempt)
            }
        }
        snapshot(connection)?.let { plan = model.prepareHello(it) }
    }

    override fun admitHello(connection: Socket): LiveHelloAdmission {
        val current = snapshot(connection) ?: return LiveHelloAdmission.CastNotViable
        return model.admitHello(plan, current, now())
    }

    override fun finishHello(connection: Socket, payload: ByteArray, validatedHello: JSONObject): LiveRemoteCapability? {
        val current = snapshot(connection) ?: return null
        return model.finishHelloPayload(current, payload, validatedHello, now()) { snapshot(connection) }
    }

    override fun retireConnection(connection: Socket) {
        model.retireConnection(connection)
        managedControl?.takeIf { it.socket === connection }?.let {
            it.proof.retire()
            managedControl = null
        }
        if (this.connection === connection) {
            plan = null
            association = null
            val pending = boundProbe
            boundProbe = null
            pending?.cancel()
        }
    }

    private fun report(reason: LiveUnavailableReason) {
        try { unavailable(reason) } catch (_: Exception) { }
    }

    private fun stamp(state: LiveCastConstructionState) = LiveControlOwnerStamp(state.owner,
        state.ownerGeneration, state.policyGeneration, state.cancellationGeneration,
        state.castViable, state.probeOptIn, state.permitted)

    private fun stamp(state: LiveCastSocketState) = LiveControlOwnerStamp(state.owner,
        state.ownerGeneration, state.policyGeneration, state.cancellationGeneration,
        state.castViable, state.probeOptIn, state.permitted)

    private fun snapshot(connection: Socket): LiveSenderSnapshot? {
        val state = host.current(connection) ?: return null
        if (this.connection !== connection || state.connection !== connection || state.owner !== owner) return null
        val cached = tuple ?: return null
        val lease = association
        val time = now()
        val control = managedControl?.takeIf { it.socket === connection }?.proof
        val verified = lease != null && time != null && lease.current(time) && boundProbe != null &&
            control?.current(connection, owner, time) == true
        return LiveSenderSnapshot(cached, LiveProbePolicy(state.ownerGeneration, state.policyGeneration,
            state.cancellationGeneration, probeOptIn = state.probeOptIn, permitted = state.permitted && verified,
            verifiedInterfaceAndExclusiveBinding = verified, completeFeatureReady = LiveSummaryFeature.available),
            castViable = state.castViable, socketOpen = connection.isConnected && !connection.isClosed &&
                !connection.isOutputShutdown, noHelloBytes = state.noHelloBytes,
            independentDeadlineNs = state.deadlineNs ?: Long.MIN_VALUE, controlProof = control)
    }
}
