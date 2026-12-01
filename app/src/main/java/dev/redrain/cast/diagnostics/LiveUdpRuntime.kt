package dev.redrain.cast.diagnostics

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructCmsghdr
import android.system.StructMsghdr
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.StandardSocketOptions
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal enum class LiveListenerRole { RECEIVER_LANE, SENDER_COLLECTOR }

internal data class LiveListenerSnapshot(
    val listener: Any,
    val localAddress: Long,
    val port: Int,
    val interfaceIndex: Int,
    val networkGeneration: Long,
    val listenerGeneration: Long,
    val role: LiveListenerRole,
)

/** Public channel observations, not caller assertions that a listener is "ready". */
internal interface LiveListenerBindingProbe {
    val handle: Any
    fun localAddress(): Long?
    fun localPort(): Int
    fun isOpen(): Boolean
    fun isBlocking(): Boolean
    fun reuseAddress(): Boolean
    fun reusePort(): Boolean?
}

internal class VerifiedListenerBinding private constructor(
    internal val probe: LiveListenerBindingProbe,
    internal val network: LiveNetworkLease,
    internal val address: Long,
    internal val port: Int,
    internal val native: LiveNativeListenerBinding? = null,
) {
    companion object {
        internal fun fromNative(native: LiveNativeListenerBinding, nowNs: Long): VerifiedListenerBinding? {
            if (!native.current(nowNs)) return null
            val probe = object : LiveListenerBindingProbe {
                override val handle: Any get() = native.listener.identity
                override fun localAddress() = native.network.assignment.address
                override fun localPort() = native.port
                override fun isOpen() = native.listener.isOpen()
                override fun isBlocking() = false
                override fun reuseAddress() = false
                override fun reusePort() = false
            }
            return VerifiedListenerBinding(probe, native.network, native.network.assignment.address, native.port, native)
        }

        /** Pure fake probes exercise the same checks; production probes read actual channel state. */
        internal fun inspect(probe: LiveListenerBindingProbe, network: LiveNetworkLease,
                             nowNs: Long): LiveBindingResult<VerifiedListenerBinding> {
            return try {
                if (!network.current(nowNs)) return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
                if (!probe.isOpen() || probe.isBlocking())
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.LISTENER_UNREADY)
                val address = probe.localAddress()
                val port = probe.localPort()
                if (address != network.assignment.address || port !in 1..65535)
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.INTERFACE_UNVERIFIED)
                if (probe.reuseAddress() || probe.reusePort() != false)
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.EXCLUSIVE_BINDING_UNVERIFIED)
                LiveBindingResult.Ready(VerifiedListenerBinding(probe, network, address, port))
            } catch (_: Exception) { LiveBindingResult.Unavailable(LiveUnavailableReason.EXCLUSIVE_BINDING_UNVERIFIED) }
        }
    }
}

internal class ReadyLiveListener private constructor(
    private val binding: VerifiedListenerBinding,
    private val role: LiveListenerRole,
    private val generation: Long,
    private val issuedNs: Long,
    private val expiryNs: Long,
) {
    @Volatile private var retired = false
    private var consumerClaimed = false
    private var pendingConsumerOwner: Any? = null

    /** Metadata-only: no address/options/Binder queries while a registry/owner fence is held. */
    @Synchronized fun snapshot(nowNs: Long): LiveListenerSnapshot? {
        if (retired) return null
        if (nowNs >= expiryNs || !binding.probe.isOpen() || !binding.network.current(nowNs)) {
            retired = true
            return null
        }
        try {
            if (nowNs < issuedNs) return null
            Math.subtractExact(nowNs, issuedNs)
        } catch (_: ArithmeticException) { return null }
        return LiveListenerSnapshot(binding.probe.handle, binding.address, binding.port,
            binding.network.assignment.index, binding.network.assignment.networkGeneration, generation, role)
    }

    fun retire() { retired = true }

    fun productionSnapshot(nowNs: Long): LiveListenerSnapshot? =
        if (binding.native == null) null else snapshot(nowNs)

    @Synchronized fun claimConsumer(owner: Any, nowNs: Long): LiveListenerConsumer? {
        if (consumerClaimed || productionSnapshot(nowNs) == null) return null
        if (binding.native?.claim(owner) != true) return null
        consumerClaimed = true
        pendingConsumerOwner = owner
        return LiveListenerConsumer.issue(this, owner)
    }

    @Synchronized internal fun takeConsumerClaim(owner: Any): Boolean {
        if (pendingConsumerOwner !== owner) return false
        pendingConsumerOwner = null
        return true
    }

    companion object {
        internal fun fromNative(native: LiveNativeListenerBinding, nowNs: Long, expiryNs: Long): ReadyLiveListener? {
            val binding = VerifiedListenerBinding.fromNative(native, nowNs) ?: return null
            if (nowNs >= expiryNs) return null
            return ReadyLiveListener(binding, native.role, native.generation, nowNs, expiryNs)
        }

        internal fun fromBinding(binding: VerifiedListenerBinding, role: LiveListenerRole,
                                 generation: Long, nowNs: Long, expiryNs: Long): ReadyLiveListener? {
            if (nowNs >= expiryNs || !binding.network.current(nowNs) || !binding.probe.isOpen()) return null
            return ReadyLiveListener(binding, role, generation, nowNs, expiryNs)
        }
    }
}

internal class LiveListenerConsumer private constructor(
    private val ready: ReadyLiveListener,
    private val owner: Any,
) {
    @Volatile private var retired = false
    fun current(expectedOwner: Any, nowNs: Long): LiveListenerSnapshot? =
        if (retired || owner !== expectedOwner) null else ready.productionSnapshot(nowNs)

    fun retire(expectedOwner: Any) {
        if (owner !== expectedOwner) return
        retired = true
        ready.retire()
    }

    companion object {
        internal fun issue(ready: ReadyLiveListener, owner: Any): LiveListenerConsumer? =
            if (ready.takeConsumerClaim(owner)) LiveListenerConsumer(ready, owner) else null
    }
}

/** Minted only by the sole accepted-TCP registry after its sealed, valid nonce decision. */
internal class LiveNegotiatedCastProof private constructor(
    private val origin: LiveReceiverFence,
    private val listener: ReadyLiveListener,
) {
    private val tuple get() = origin.tuple
    @Volatile private var retired = false

    fun matches(castSocket: Any, connectionOwner: Any, listener: ReadyLiveListener, nowNs: Long): Boolean {
        if (retired || this.listener !== listener || tuple.socket !== castSocket || tuple.owner !== connectionOwner)
            return false
        val current = listener.snapshot(nowNs) ?: return false
        return current.role == LiveListenerRole.RECEIVER_LANE &&
            current.localAddress == tuple.localAddress && current.networkGeneration == tuple.networkGeneration
    }

    @Deprecated("A current connection/listener/policy fence is mandatory")
    fun acknowledgement(nowNs: Long): JSONObject? = null

    fun acknowledgement(nowNs: Long, current: LiveReceiverFence): JSONObject? {
        if (!origin.same(current)) return null
        if (!matches(tuple.socket, tuple.owner, listener, nowNs)) return null
        val ready = listener.productionSnapshot(nowNs) ?: return null
        return JSONObject().put("version", 1).put("port", ready.port)
    }

    fun retire() { retired = true }

    companion object {
        internal fun issue(gate: LiveOfferNegotiation, context: LiveAcceptedConnection,
                           listener: ReadyLiveListener, nowNs: Long): LiveNegotiatedCastProof? {
            val completed = gate.takeCompletedHello(context) ?: return null
            val ready = listener.snapshot(nowNs) ?: return null
            if (ready.role != LiveListenerRole.RECEIVER_LANE || ready.listener !== completed.listener ||
                ready.listenerGeneration != completed.listenerGeneration || ready.port != completed.diagnosticPort ||
                ready.localAddress != completed.tuple.localAddress ||
                ready.networkGeneration != completed.tuple.networkGeneration) return null
            return LiveNegotiatedCastProof(completed, listener)
        }
    }
}

/** Endpoint information is available only through a current opaque capability fence. */
internal data class LiveRemoteEndpoint internal constructor(val address: Long, val port: Int)

internal class LiveRemoteCapability private constructor(
    private val origin: LiveSenderSnapshot,
    private val port: Int,
    private val currentOwner: () -> LiveSenderSnapshot?,
    private val issuedNs: Long,
    val identity: LivePeerIdentity,
) {
    @Volatile private var retired = false

    fun current(castSocket: Any, owner: Any, nowNs: Long?): LiveRemoteEndpoint? {
        // Owner callbacks run outside this token's synchronization; they must only read cached state.
        val current = try { currentOwner() } catch (_: Exception) { null }
        val controlCurrent = origin.controlProof?.let {
            nowNs != null && it.current(castSocket, owner, nowNs)
        } ?: true
        synchronized(this) {
            if (retired || current == null || nowNs == null || origin.tuple.socket !== castSocket ||
                origin.tuple.owner !== owner || !current.tuple.same(origin.tuple) ||
                current.policy != origin.policy || !current.castViable || !current.socketOpen ||
                !current.policy.permitted || !current.policy.verifiedInterfaceAndExclusiveBinding ||
                !current.policy.completeFeatureReady || !controlCurrent ||
                current.controlProof !== origin.controlProof) {
                retired = true
                return null
            }
            // Caller samples can reach this fence in reverse scheduling order. They are not raw
            // clock reads owned by this token; no last-caller timestamp is a regression oracle.
            try {
                if (nowNs < issuedNs) return null
                Math.subtractExact(nowNs, issuedNs)
            } catch (_: ArithmeticException) { return null }
            return LiveRemoteEndpoint(origin.tuple.remoteAddress, port)
        }
    }

    fun retire() { retired = true }

    fun connectDiagnostic(castSocket: Any, owner: Any, endpoint: LiveRemoteEndpoint,
                          deadlineNs: Long, current: () -> Boolean): LiveBindingResult<LiveNativeDuplex> {
        val proof = origin.controlProof
            ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
        val eligible = {
            current() && proof.current(castSocket, owner, System.nanoTime()) &&
                this.current(castSocket, owner, System.nanoTime()) == endpoint
        }
        if (!eligible()) return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
        return LiveNativeIo.connect(proof.selection, endpoint.address, endpoint.port, deadlineNs, eligible)
    }

    companion object {
        internal fun issue(model: LiveLogicalCastProbe, current: LiveSenderSnapshot, nowNs: Long,
                           currentOwner: () -> LiveSenderSnapshot?): LiveRemoteCapability? {
            val port = model.takeAcknowledgedPort(current.tuple.socket) ?: return null
            val identity = model.takeAcknowledgedIdentity(current.tuple.socket) ?: return null
            return LiveRemoteCapability(current, port, currentOwner, nowNs, identity)
        }
    }
}

/** An actual INET, exclusive, interface-specific UDP binding; no public readiness Boolean. */
/** Kernel options and routing are set on the fresh socket before Java bind/connect. */
internal class LiveUdpExclusiveOptions private constructor(
    private val channel: DatagramChannel,
    private val network: LiveNetworkLease?,
) {
    fun matches(channel: DatagramChannel, network: LiveNetworkLease?) =
        this.channel === channel && this.network === network

    companion object {
        fun prepare(channel: DatagramChannel, network: LiveNetworkLease?, nowNs: Long): LiveUdpExclusiveOptions {
            check(channel.isOpen && channel.localAddress == null && !channel.isConnected && !channel.isRegistered)
            val platform = network?.platformBinding()
            check(network == null || platform != null && network.current(nowNs))
            channel.setOption(StandardSocketOptions.SO_REUSEADDR, false)
            val descriptor = ParcelFileDescriptor.fromDatagramSocket(channel.socket())
                ?: throw java.io.IOException("UDP descriptor unavailable")
            descriptor.use {
                Os.setsockoptInt(it.fileDescriptor, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, 0)
                // Public NDK asm-generic/socket.h; Android NIO does not expose this option.
                Os.setsockoptInt(it.fileDescriptor, OsConstants.SOL_SOCKET, 15, 0)
                platform?.bindDescriptor(it.fileDescriptor, System.nanoTime())
                check(channel.isOpen && channel.localAddress == null &&
                    (network == null || network.current(System.nanoTime())))
            }
            return LiveUdpExclusiveOptions(channel, network)
        }
    }
}

internal class VerifiedUdpBinding private constructor(
    internal val channel: DatagramChannel,
    val network: LiveNetworkLease,
    val port: Int,
    val peer: Pair<Long, Int>?,
) {
    fun current(nowNs: Long): Boolean = channel.isOpen && !channel.isBlocking && network.current(nowNs)

    companion object {
        internal fun inspect(channel: DatagramChannel, network: LiveNetworkLease, requestedPort: Int,
                             peer: Pair<Long, Int>?, nowNs: Long,
                             options: LiveUdpExclusiveOptions? = null): LiveBindingResult<VerifiedUdpBinding> {
            return try {
                val local = channel.localAddress as? InetSocketAddress
                if (!network.current(nowNs) || !channel.isOpen || channel.isBlocking ||
                    liveIpv4(local?.address) != network.assignment.address ||
                    local == null || local.port !in 1..65535 || (requestedPort != 0 && local.port != requestedPort))
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.INTERFACE_UNVERIFIED)
                if (options?.matches(channel, network) != true ||
                    channel.getOption(StandardSocketOptions.SO_REUSEADDR))
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.EXCLUSIVE_BINDING_UNVERIFIED)
                if (peer != null) {
                    val remote = channel.remoteAddress as? InetSocketAddress
                    if (liveIpv4(remote?.address) != peer.first || remote?.port != peer.second)
                        return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
                }
                LiveBindingResult.Ready(VerifiedUdpBinding(channel, network, local.port, peer))
            } catch (_: Exception) { LiveBindingResult.Unavailable(LiveUnavailableReason.EXCLUSIVE_BINDING_UNVERIFIED) }
        }
    }
}

/** NDK public linux/in.h: IPv4 IP_PKTINFO=8 and in_pktinfo is int + two IPv4 addresses. */
internal data class LiveUdpPacketInfo(val interfaceIndex: Int, val destination: Long, val localAddress: Long) {
    fun outgoing(order: ByteOrder = ByteOrder.nativeOrder()): ByteArray {
        require(interfaceIndex > 0 && liveUnicastIpv4(destination))
        val bytes = ByteArray(12)
        ByteBuffer.wrap(bytes).order(order).putInt(interfaceIndex)
        putAddress(bytes, 4, destination)
        return bytes
    }

    companion object {
        const val IP_PKTINFO = 8
        internal fun decode(bytes: ByteArray, order: ByteOrder = ByteOrder.nativeOrder()): LiveUdpPacketInfo? {
            if (bytes.size != 12) return null
            val index = ByteBuffer.wrap(bytes).order(order).int
            val destination = address(bytes, 8)
            val localAddress = address(bytes, 4)
            if (index <= 0 || !liveUnicastIpv4(destination) || !liveUnicastIpv4(localAddress)) return null
            return LiveUdpPacketInfo(index, destination, localAddress)
        }
        private fun address(bytes: ByteArray, start: Int): Long =
            (start until start + 4).fold(0L) { value, index -> (value shl 8) or (bytes[index].toLong() and 255) }
        private fun putAddress(bytes: ByteArray, start: Int, address: Long) {
            repeat(4) { offset -> bytes[start + offset] = (address ushr (24 - offset * 8)).toByte() }
        }
    }
}

/**
 * Sole AF_INET wildcard owner for one fixed port. Only its worker reads/closes descriptors.
 * Pre-bind public Os setters disable both reuse options; recvmsg supplies real destination
 * and ifindex. No registry/claimed TCP tuple supplies packet ingress metadata.
 */
internal class LiveGlobalUdpBinding private constructor(
    internal val channel: DatagramChannel,
    private val descriptor: ParcelFileDescriptor,
    val port: Int,
) {
    @Volatile private var cancelled = false
    private var pending: Pair<Any, Packet>? = null
    private var replyPacket: Packet? = null
    internal data class Packet(
        val network: LiveNetworkLease, val info: LiveUdpPacketInfo,
        val sourceAddress: Long, val sourcePort: Int,
    )

    fun current(): Boolean = !cancelled && channel.isOpen

    @Synchronized internal fun takePacket(receipt: Any): Packet? {
        val candidate = pending ?: return null
        if (candidate.first !== receipt) return null
        pending = null
        return candidate.second
    }

    internal fun receive(networks: LiveAndroidNetwork): Pair<LiveUdpResponderIo, LiveUdpCodec.Datagram>? {
        if (!LiveSummaryFeature.available || !current()) return null
        if (Build.VERSION.SDK_INT < 31)
            throw UnsupportedOperationException("UDP packet metadata requires Android 12")
        val bytes = ByteBuffer.allocate(LiveUdpCodec.RECEIVE_BYTES)
        // Public recvmsg uses an input/output source-address object and caller-sized control data.
        val sourceAddressHolder = InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), 0)
        val controlCapacity = StructCmsghdr(OsConstants.IPPROTO_IP, LiveUdpPacketInfo.IP_PKTINFO, ByteArray(12))
        val message = StructMsghdr(sourceAddressHolder, arrayOf(bytes), arrayOf(controlCapacity), 0)
        val length = try { Os.recvmsg(descriptor.fileDescriptor, message, 0) }
        catch (error: ErrnoException) {
            if (error.errno == OsConstants.EAGAIN) return null
            throw error
        }
        if (length !in 0..LiveUdpCodec.RECEIVE_BYTES ||
            message.msg_flags and OsConstants.MSG_CTRUNC != 0)
            throw IllegalStateException("UDP ancillary metadata is unavailable")
        val controls = message.msg_control ?: throw IllegalStateException("Missing UDP packet info")
        val relevant = controls.filter { it.cmsg_level == OsConstants.IPPROTO_IP &&
            it.cmsg_type == LiveUdpPacketInfo.IP_PKTINFO }
        if (relevant.size != 1) throw IllegalStateException("Ambiguous UDP packet info")
        val info = LiveUdpPacketInfo.decode(relevant.single().cmsg_data) ?: return null
        val source = message.msg_name as? InetSocketAddress ?: return null
        val sourceAddress = liveIpv4(source.address) ?: return null
        val network = networks.currentLeases().singleOrNull {
            it.assignment.index == info.interfaceIndex && it.assignment.address == info.destination &&
                info.localAddress == info.destination && it.current(System.nanoTime())
        } ?: return null
        val packet = Packet(network, info, sourceAddress, source.port)
        val receipt = Any()
        synchronized(this) { pending = receipt to packet; replyPacket = packet }
        val io = LiveUdpResponderIo.fromReceipt(this, receipt) ?: return null
        return io to LiveUdpCodec.Datagram(bytes.array().copyOf(length), sourceAddress, source.port,
            network.assignment, reliableTruncationDetection = true,
            truncated = message.msg_flags and OsConstants.MSG_TRUNC != 0,
            verifiedUnicastEndpoints = network.unicast(sourceAddress) && network.unicast(info.destination))
    }

    internal fun reply(packet: Packet, bytes: ByteArray, address: Long, targetPort: Int): Boolean {
        synchronized(this) {
            if (replyPacket !== packet) return false
            replyPacket = null
        }
        if (!LiveSummaryFeature.available || !current() || bytes.size !in 1..256 ||
            address != packet.sourceAddress || targetPort != packet.sourcePort ||
            targetPort !in 1..65535 || !packet.network.current(System.nanoTime()) ||
            !packet.network.unicast(address)) return false
        if (Build.VERSION.SDK_INT < 31)
            throw UnsupportedOperationException("UDP packet metadata requires Android 12")
        // Public explicit Network binding selects the leased routing network; packet info fixes
        // the received IPv4 source/interface. No hidden fwmark or default-network inference.
        packet.network.bindDescriptor(descriptor.fileDescriptor, System.nanoTime())
        if (!current() || !packet.network.current(System.nanoTime())) return false
        val control = StructCmsghdr(OsConstants.IPPROTO_IP, LiveUdpPacketInfo.IP_PKTINFO, packet.info.outgoing())
        val message = StructMsghdr(InetSocketAddress(liveInet4(address), targetPort),
            arrayOf(ByteBuffer.wrap(bytes)), arrayOf(control), 0)
        return Os.sendmsg(descriptor.fileDescriptor, message, 0) == bytes.size &&
            current() && packet.network.current(System.nanoTime())
    }

    fun cancel() { cancelled = true }
    fun close() {
        cancelled = true
        synchronized(this) { pending = null; replyPacket = null }
        try { descriptor.close() } finally { channel.close() }
    }

    companion object {
        internal fun open(port: Int, deadlineNs: Long): LiveBindingResult<LiveGlobalUdpBinding> {
            if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
            if (Build.VERSION.SDK_INT < 31)
                return LiveBindingResult.Unavailable(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
            var channel: DatagramChannel? = null
            var descriptor: ParcelFileDescriptor? = null
            try {
                if (port !in setOf(27185, 27186) || System.nanoTime() >= deadlineNs)
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
                val opened = DatagramChannel.open(StandardProtocolFamily.INET)
                channel = opened
                val options = LiveUdpExclusiveOptions.prepare(opened, null, System.nanoTime())
                opened.configureBlocking(false)
                opened.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), port))
                val actual = opened.localAddress as? InetSocketAddress
                    ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.GLOBAL_PORT_EXCLUSIVITY_UNVERIFIED)
                val actualAddress = actual.address as? Inet4Address
                    ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.GLOBAL_PORT_EXCLUSIVITY_UNVERIFIED)
                if (!actualAddress.isAnyLocalAddress || actual.port != port ||
                    !options.matches(opened, null) || opened.getOption(StandardSocketOptions.SO_REUSEADDR))
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.GLOBAL_PORT_EXCLUSIVITY_UNVERIFIED)
                val owned = ParcelFileDescriptor.fromDatagramSocket(opened.socket())
                    ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
                descriptor = owned
                Os.setsockoptInt(owned.fileDescriptor, OsConstants.IPPROTO_IP, LiveUdpPacketInfo.IP_PKTINFO, 1)
                if (System.nanoTime() >= deadlineNs)
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
                return LiveBindingResult.Ready(LiveGlobalUdpBinding(opened, owned, port)).also {
                    channel = null; descriptor = null
                }
            } catch (_: LinkageError) {
                return LiveBindingResult.Unavailable(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
            } catch (_: Exception) {
                return LiveBindingResult.Unavailable(LiveUnavailableReason.BIND_FAILED)
            } finally {
                try { descriptor?.close() } catch (_: Exception) { }
                try { channel?.close() } catch (_: Exception) { }
            }
        }
    }
}

/**
 * Native creation is separate from pure proof inspection. All calls are gated before creation.
 * Binding/options/Network.bindSocket queries happen outside owner and registry synchronization.
 */
internal object LiveUdpRuntime {
    private val serviceFence = Any()
    private val services = arrayOfNulls<Any>(2)

    data class ReceiverOwnerSnapshot(val ready: ReadyLiveListener, val policyGeneration: Long, val permitted: Boolean)
    data class DiscoveryOwnerSnapshot(
        val owner: Any, val ready: ReadyLiveListener, val policyGeneration: Long,
        val consent: Boolean, val permitted: Boolean,
    )

    /** currentOwner must be a published metadata cache: never acquire cast/capture locks here. */
    fun startOffer(owner: Any, networks: LiveAndroidNetwork, gate: LiveOfferNegotiation,
                   currentOwner: (LiveTcpTuple) -> ReceiverOwnerSnapshot?,
                   currentInterface: (LiveInterfaceAssignment) -> ReceiverOwnerSnapshot?,
                   bindDeadlineNs: Long, log: (LiveUnavailableReason) -> Unit = {}): LiveBindingResult<LiveUdpService> {
        return start(27185, owner, networks, bindDeadlineNs, log, { assignment ->
            currentInterface(assignment)?.let { state ->
                val ready = state.ready.productionSnapshot(System.nanoTime())
                state.permitted && ready?.role == LiveListenerRole.RECEIVER_LANE &&
                    ready.localAddress == assignment.address &&
                    ready.networkGeneration == assignment.networkGeneration
            } == true
        }) { io, datagram ->
            val transport = LiveUdpTransport()
            transport.respondOffer(datagram, io, gate, System::nanoTime,
                { currentInterface(io.assignment)?.let { state ->
                    val ready = state.ready.productionSnapshot(System.nanoTime())
                    state.permitted && ready?.role == LiveListenerRole.RECEIVER_LANE &&
                        ready.localAddress == io.assignment.address &&
                        ready.networkGeneration == io.assignment.networkGeneration
                } == true },
                { tuple ->
                    currentOwner(tuple)?.let { state ->
                        val ready = state.ready.productionSnapshot(System.nanoTime()) ?: return@let null
                        if (ready.role != LiveListenerRole.RECEIVER_LANE || ready.localAddress != tuple.localAddress ||
                            ready.networkGeneration != tuple.networkGeneration) return@let null
                        LiveReceiverFence(tuple, ready.listener, ready.listenerGeneration, state.policyGeneration,
                            ready.port, state.permitted, true, LiveSummaryFeature.available)
                    }
                })
        }
    }

    /** Separate sender live-only collector listener; receiver-lane and legacy listeners never qualify. */
    fun startDiscovery(owner: Any, networks: LiveAndroidNetwork,
                       currentOwner: (LiveInterfaceAssignment) -> DiscoveryOwnerSnapshot?,
                       bindDeadlineNs: Long, log: (LiveUnavailableReason) -> Unit = {}): LiveBindingResult<LiveUdpService> {
        return start(27186, owner, networks, bindDeadlineNs, log, { assignment ->
            currentOwner(assignment)?.let { state ->
                val ready = state.ready.productionSnapshot(System.nanoTime())
                state.consent && state.permitted && ready?.role == LiveListenerRole.SENDER_COLLECTOR &&
                    ready.localAddress == assignment.address &&
                    ready.networkGeneration == assignment.networkGeneration
            } == true
        }) { io, datagram ->
            val state = currentOwner(io.assignment) ?: return@start
            val ready = state.ready.productionSnapshot(System.nanoTime()) ?: return@start
            if (ready.role != LiveListenerRole.SENDER_COLLECTOR || ready.localAddress != io.assignment.address ||
                ready.networkGeneration != io.assignment.networkGeneration) return@start
            LiveUdpTransport().respondDiscovery(datagram, io, serviceFence, System::nanoTime) {
                val latest = currentOwner(io.assignment)
                val listener = latest?.ready?.productionSnapshot(System.nanoTime())
                LiveUdpTransport.DiscoveryState(latest?.owner ?: state.owner,
                    listener?.listener ?: ready.listener, listener?.listenerGeneration ?: ready.listenerGeneration,
                    latest?.policyGeneration ?: state.policyGeneration, io.assignment, listener?.port ?: ready.port,
                    latest?.consent == true, latest?.permitted == true &&
                        listener?.role == LiveListenerRole.SENDER_COLLECTOR &&
                        listener.localAddress == io.assignment.address &&
                        listener.networkGeneration == io.assignment.networkGeneration,
                    listener != null, LiveSummaryFeature.available)
            }
        }
    }

    private fun start(port: Int, owner: Any, networks: LiveAndroidNetwork, deadlineNs: Long,
                      log: (LiveUnavailableReason) -> Unit,
                      eligible: (LiveInterfaceAssignment) -> Boolean,
                      dispatch: (LiveUdpResponderIo, LiveUdpCodec.Datagram) -> Unit): LiveBindingResult<LiveUdpService> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        val index = if (port == 27185) 0 else 1
        val reservation = Any()
        synchronized(serviceFence) {
            if (services[index] != null) return LiveBindingResult.Unavailable(LiveUnavailableReason.BIND_FAILED)
            services[index] = reservation
        }
        val regulator = if (port == 27185) LiveUdpRegulators.offer else LiveUdpRegulators.discovery
        var binding: LiveGlobalUdpBinding? = null
        var committed = false
        try {
            val selected = networks.currentLeases().take(4)
            if (selected.isEmpty()) return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
            if (selected.none { eligible(it.assignment) })
                return LiveBindingResult.Unavailable(LiveUnavailableReason.LISTENER_UNREADY)
            val actual = when (val bound = LiveGlobalUdpBinding.open(port, deadlineNs)) {
                is LiveBindingResult.Ready -> bound.value
                is LiveBindingResult.Unavailable -> return bound
            }
            binding = actual
            val service = LiveUdpService(owner, actual, networks, regulator, dispatch, log) {
                synchronized(serviceFence) {
                    if (services[index] === reservation) {
                        services[index] = null
                    }
                }
            }
            synchronized(serviceFence) {
                if (services[index] !== reservation || !regulator.configure(selected.map { it.assignment }, System.nanoTime()))
                    return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            }
            service.start()
            committed = true
            return LiveBindingResult.Ready(service)
        } catch (_: LinkageError) {
            return LiveBindingResult.Unavailable(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
        } catch (_: Exception) { return LiveBindingResult.Unavailable(LiveUnavailableReason.IO) }
        finally {
            if (!committed) {
                synchronized(serviceFence) { if (services[index] === reservation) services[index] = null }
                try { binding?.close() } catch (_: Exception) { }
            }
        }
    }

    fun verifyListener(channel: ServerSocketChannel, network: LiveNetworkLease, role: LiveListenerRole,
                       listenerGeneration: Long, nowNs: Long = System.nanoTime(),
                       expiryNs: Long = Long.MAX_VALUE): LiveBindingResult<ReadyLiveListener> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        // No public ServerSocketChannel -> FileDescriptor/Network query or adoption API exists.
        // Address/interface eligibility must never be promoted to socket-routing provenance.
        return LiveBindingResult.Unavailable(LiveUnavailableReason.LISTENER_NETWORK_ASSOCIATION_UNPROVEN)
    }

    data class BoundListener(val listener: LiveNativeListener, val ready: ReadyLiveListener)

    fun bindListener(owner: Any, network: LiveNetworkLease, role: LiveListenerRole, port: Int,
                     listenerGeneration: Long, deadlineNs: Long, current: () -> Boolean,
                     now: () -> Long = System::nanoTime,
                     expiryNs: Long = Long.MAX_VALUE): LiveBindingResult<BoundListener> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        if (now() >= deadlineNs) return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
        return LiveNativeIo.bindListener(owner, network, role, port, listenerGeneration, deadlineNs, current, expiryNs)
    }

    fun bindListener(network: LiveNetworkLease, role: LiveListenerRole, port: Int,
                     listenerGeneration: Long, deadlineNs: Long,
                     now: () -> Long = System::nanoTime,
                     expiryNs: Long = Long.MAX_VALUE): LiveBindingResult<BoundListener> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        if (port !in 0..65535 || now() >= deadlineNs || !network.current(now()))
            return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
        // Do not create an unprovable listener, or pretend Network.bindSocket(ServerSocket) exists.
        return LiveBindingResult.Unavailable(LiveUnavailableReason.LISTENER_NETWORK_ASSOCIATION_UNPROVEN)
    }

        /** One wildcard receive handle and at most four selected interfaces; stop is metadata-only. */
        internal class LiveUdpService internal constructor(
            private val owner: Any,
            private val binding: LiveGlobalUdpBinding,
            private val networks: LiveAndroidNetwork,
            private val regulator: LiveUdpRegulator,
            private val dispatch: (LiveUdpResponderIo, LiveUdpCodec.Datagram) -> Unit,
            private val log: (LiveUnavailableReason) -> Unit,
            private val release: () -> Unit,
        ) {
            @Volatile private var stopped = false
            @Volatile private var selector: Selector? = null

            internal fun start() {
                check(LiveSummaryFeature.available)
                Thread({
                    var opened: Selector? = null
                    try {
                        val actualSelector = Selector.open()
                        opened = actualSelector
                        selector = actualSelector
                        binding.channel.register(actualSelector, SelectionKey.OP_READ)
                        while (!stopped && LiveSummaryFeature.available) {
                            actualSelector.select()
                            val keys = actualSelector.selectedKeys().iterator()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                keys.remove()
                                if (stopped || !binding.current()) break
                                if (!regulator.configure(networks.currentLeases().map { it.assignment }, System.nanoTime()))
                                    throw IllegalStateException("UDP regulator failed")
                                if (key.isValid && key.isReadable)
                                    binding.receive(networks)?.let { dispatch(it.first, it.second) }
                            }
                            if (!binding.current()) break
                        }
                    } catch (_: LinkageError) {
                        regulator.fail()
                        log(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
                    } catch (_: IllegalStateException) {
                        regulator.fail()
                        log(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
                    } catch (_: Exception) { log(LiveUnavailableReason.IO) }
                    finally {
                        stopped = true
                        try { binding.close() } catch (_: Exception) { }
                        try { opened?.close() } catch (_: Exception) { }
                        selector = null
                        release()
                    }
                }, "live-udp").also { it.isDaemon = true; it.start() }
            }

            fun stop(expectedOwner: Any) {
                if (owner !== expectedOwner) return
                stopped = true
                binding.cancel()
                selector?.wakeup()
            }
        }

    fun open(network: LiveNetworkLease, port: Int, peer: Pair<Long, Int>? = null,
             deadlineNs: Long, now: () -> Long = System::nanoTime): LiveBindingResult<LiveNioUdpIo> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        if (network.platformBinding() == null)
            return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
        var channel: DatagramChannel? = null
        try {
            if (port !in 0..65535 || port in setOf(27185, 27186) ||
                now() >= deadlineNs || !network.current(now()))
                return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            val opened = DatagramChannel.open(StandardProtocolFamily.INET)
            channel = opened
            val options = LiveUdpExclusiveOptions.prepare(opened, network, now())
            opened.configureBlocking(false)
            opened.bind(InetSocketAddress(liveInet4(network.assignment.address), port))
            if (peer != null) {
                if (!network.unicast(peer.first)) return LiveBindingResult.Unavailable(LiveUnavailableReason.IPV4_REQUIRED)
                opened.connect(InetSocketAddress(liveInet4(peer.first), peer.second))
            }
            if (now() >= deadlineNs) return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            return when (val verified = VerifiedUdpBinding.inspect(opened, network, port, peer, now(), options)) {
                is LiveBindingResult.Unavailable -> verified
                is LiveBindingResult.Ready -> LiveBindingResult.Ready(LiveNioUdpIo(verified.value)).also { channel = null }
            }
        } catch (_: LinkageError) {
            return LiveBindingResult.Unavailable(LiveUnavailableReason.PACKET_METADATA_UNAVAILABLE)
        } catch (_: Exception) { return LiveBindingResult.Unavailable(LiveUnavailableReason.BIND_FAILED) }
        finally { channel?.let { try { it.close() } catch (_: Exception) { } } }
    }

    /**
     * Probe readiness wait is before the host writer gate. Never changes outer cancellation or
     * deadlines; descriptor cleanup is included before the model confirms a response.
     */
    fun awaitReply(io: LiveNioUdpIo, deadlineNs: Long, current: () -> Boolean,
                   now: () -> Long = System::nanoTime): Boolean {
        if (!LiveSummaryFeature.available) return false
        val selector = Selector.open()
        try {
            io.channel.register(selector, SelectionKey.OP_READ)
            while (current()) {
                val time = now()
                if (time >= deadlineNs) return false
                val remaining = try { Math.subtractExact(deadlineNs, time) } catch (_: ArithmeticException) { return false }
                val milliseconds = maxOf(1L, remaining / 1_000_000L)
                if (selector.select(milliseconds) > 0) return current() && now() < deadlineNs
            }
            return false
        } finally { selector.close() }
    }
}
