package dev.redrain.cast.diagnostics

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dev.redrain.cast.LocalNetworkPermission
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.io.FileDescriptor

internal enum class LiveUnavailableReason {
    DISABLED, PERMISSION_REQUIRED, IPV4_REQUIRED, INTERFACE_UNVERIFIED,
    NETWORK_UNOWNED, NETWORK_AMBIGUOUS, TCP_NETWORK_ASSOCIATION_UNPROVEN,
    EXCLUSIVE_BINDING_UNVERIFIED, GLOBAL_PORT_EXCLUSIVITY_UNVERIFIED,
    PACKET_METADATA_UNAVAILABLE, LISTENER_NETWORK_ASSOCIATION_UNPROVEN,
    BIND_FAILED, LISTENER_UNREADY, RETIRED, CLOCK_FAILED, IO
}

internal sealed class LiveBindingResult<out T> {
    data class Ready<T>(val value: T) : LiveBindingResult<T>()
    data class Unavailable(val reason: LiveUnavailableReason) : LiveBindingResult<Nothing>()
}

/** Public-API network handle; fakes implement this boundary without constructing Android objects. */
internal interface LiveNetworkHandle {
    val identity: Any
    val id: Long
    fun bindUdp(socket: DatagramSocket)
    fun bindControl(socket: Socket) {
        throw UnsupportedOperationException("Managed control routing is unavailable")
    }
    fun bindDescriptor(descriptor: FileDescriptor) {
        throw UnsupportedOperationException("Descriptor routing is unavailable")
    }
}

internal data class LiveIpv4Fact(val address: Long, val prefixLength: Int)
internal data class LiveNetworkFacts(
    val handle: LiveNetworkHandle,
    val interfaceName: String,
    val interfaceIndex: Int,
    val interfaceUp: Boolean,
    val loopback: Boolean,
    val nonVpn: Boolean,
    val linkAddresses: List<LiveIpv4Fact>,
    val interfaceAddresses: Set<Long>,
)

internal data class LiveNetworkChoice(
    val networkHandle: Long, val interfaceName: String, val interfaceIndex: Int,
    val localAddress: Long, val networkGeneration: Long,
)

/** Real Android handle authority; model inspectors cannot issue this type. */
internal class LivePlatformNetworkBinding private constructor(
    private val network: LiveNetworkLease,
    private val handle: LiveNetworkHandle,
) {
    val assignment get() = network.assignment
    fun current(nowNs: Long) = network.current(nowNs)
    fun bindControl(socket: Socket, nowNs: Long) {
        check(current(nowNs) && !socket.isConnected)
        handle.bindControl(socket)
    }
    fun bindDescriptor(descriptor: FileDescriptor, nowNs: Long) {
        check(current(nowNs) && descriptor.valid())
        handle.bindDescriptor(descriptor)
    }
    companion object {
        internal fun issue(cache: LiveAndroidNetwork, lease: LiveNetworkLease): LivePlatformNetworkBinding? =
            cache.actualHandle(lease)?.let { LivePlatformNetworkBinding(lease, it) }
    }
}

/** Captured explicit user choice. Revocation never closes a handed-off cast socket. */
internal class LiveCastNetworkSelection private constructor(
    internal val network: LiveNetworkLease,
    internal val platform: LivePlatformNetworkBinding,
) {
    @Volatile private var retired = false
    private var claimed = false
    private var owner: Any? = null
    val assignment get() = network.assignment
    val networkHandle get() = network.handle.id
    fun current(nowNs: Long): Boolean = !retired && platform.current(nowNs)
    fun retire() { retired = true }
    @Synchronized internal fun claim(owner: Any): Boolean {
        if (retired || claimed) return false
        claimed = true
        this.owner = owner
        return true
    }

    @Synchronized internal fun owns(expectedOwner: Any) = !retired && claimed && owner === expectedOwner
    companion object {
        internal fun issue(network: LiveNetworkLease): LiveCastNetworkSelection? =
            network.platformBinding()?.let { LiveCastNetworkSelection(network, it) }
    }
}

/** Receiver endpoint/interface evidence only; not TCP physical-ingress or routing authentication. */
internal class LiveReceiverEndpointProof private constructor(
    val tuple: LiveTcpTuple,
    val network: LiveNetworkLease,
) {
    fun current(nowNs: Long): Boolean = network.current(nowNs) &&
        (tuple.socket as? Socket)?.let { it.isConnected && !it.isClosed } == true
    companion object {
        internal fun issue(cache: LiveAndroidNetwork, connection: Socket, connectionOwner: Any,
                           nowNs: Long): LiveBindingResult<LiveReceiverEndpointProof> {
            if (!connection.isConnected || connection.isClosed)
                return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            val local = liveIpv4(connection.localAddress)
                ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.IPV4_REQUIRED)
            val remote = liveIpv4(connection.inetAddress)
                ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.IPV4_REQUIRED)
            val network = cache.currentLeases().singleOrNull {
                it.assignment.address == local && it.platformBinding() != null && it.current(nowNs)
            } ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_AMBIGUOUS)
            if (!network.unicast(remote)) return LiveBindingResult.Unavailable(LiveUnavailableReason.IPV4_REQUIRED)
            val tuple = LiveTcpTuple(connection, connectionOwner, local, connection.localPort,
                remote, connection.port, network.assignment.networkGeneration)
            if (!tuple.valid()) return LiveBindingResult.Unavailable(LiveUnavailableReason.INTERFACE_UNVERIFIED)
            return LiveBindingResult.Ready(LiveReceiverEndpointProof(tuple, network))
        }
    }
}

internal interface LiveNetworkInspector {
    fun permissionGranted(): Boolean
    fun observations(): List<LiveNetworkFacts>
}

/** No default-network inference: policy explicitly owns each allowed Android network handle. */
internal fun interface LiveNetworkPolicy {
    fun permits(networkHandle: Long): Boolean
}

internal class LiveNetworkLease private constructor(
    internal val handle: LiveNetworkHandle,
    val assignment: LiveInterfaceAssignment,
    private val prefixes: List<LiveIpv4Fact>,
    private val stillOwned: () -> Boolean,
) {
    @Volatile private var retired = false
    @Volatile private var platform: LivePlatformNetworkBinding? = null
    /** Revocation-only lease: caller timestamps are not an owned raw-clock regression oracle. */
    fun current(nowNs: Long): Boolean = !retired && stillOwned()

    fun retire() { retired = true }
    internal fun isRetired(): Boolean = retired
    internal fun platformBinding(): LivePlatformNetworkBinding? = platform
    internal fun recordPlatform(cache: LiveAndroidNetwork) {
        if (platform == null) platform = LivePlatformNetworkBinding.issue(cache, this)
    }

    /** Local prefix broadcast/network addresses are excluded; no physical-ingress claim is made. */
    fun unicast(address: Long): Boolean {
        if (!liveUnicastIpv4(address)) return false
        for (prefix in prefixes) {
            if (prefix.prefixLength !in 1..30) continue
            val mask = (0xffffffffL shl (32 - prefix.prefixLength)) and 0xffffffffL
            val base = prefix.address and mask
            if (address == base || address == (base or (0xffffffffL xor mask))) return false
        }
        return true
    }

    internal fun bindUdp(socket: DatagramSocket, nowNs: Long) {
        check(current(nowNs) && !socket.isConnected)
        handle.bindUdp(socket)
    }

    internal fun bindDescriptor(descriptor: FileDescriptor, nowNs: Long) {
        check(current(nowNs) && descriptor.valid())
        handle.bindDescriptor(descriptor)
    }

    companion object {
        /** Same verification path for public-API observations and in-memory inspector fixtures. */
        internal fun inspect(facts: LiveNetworkFacts, generation: Long, stillOwned: () -> Boolean): LiveNetworkLease? {
            if (!facts.nonVpn || !facts.interfaceUp || facts.loopback || facts.interfaceName.isEmpty() ||
                facts.interfaceIndex <= 0 || facts.linkAddresses.size > 64 || facts.interfaceAddresses.size > 64)
                return null
            val addresses = facts.linkAddresses.filter {
                it.prefixLength in 1..32 && liveUnicastIpv4(it.address) && it.address in facts.interfaceAddresses
            }
            val selected = addresses.minByOrNull { it.address } ?: return null
            return LiveNetworkLease(facts.handle, LiveInterfaceAssignment(
                facts.interfaceName, facts.interfaceIndex, selected.address, generation), addresses, stillOwned)
        }
    }
}

/**
 * Observation/cache owner. Platform/Binder/interface queries run before the cache fence. Final
 * admission uses selected leases only. Identical physical observations retain generations through
 * permission/policy churn. Eligibility alone is NOT proof of an existing TCP socket's network.
 */
internal class LiveAndroidNetwork(
    private val inspector: LiveNetworkInspector,
    private val policy: LiveNetworkPolicy,
) : AutoCloseable {
    private val fence = Any()
    private var generation = 0L
    private var selected = emptyList<LiveNetworkLease>()
    private data class Known(val facts: LiveNetworkFacts, val generation: Long)
    private val known = HashMap<Long, Known>()
    @Volatile private var closed = false

    fun refresh(): LiveBindingResult<List<LiveNetworkLease>> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        return refreshObserved()
    }

    internal fun refreshObserved(): LiveBindingResult<List<LiveNetworkLease>> {
        val permitted = try {
            if (!inspector.permissionGranted()) return revoke(LiveUnavailableReason.PERMISSION_REQUIRED)
            inspector.observations().takeIf { it.size <= 64 }
                ?: return revoke(LiveUnavailableReason.INTERFACE_UNVERIFIED)
        } catch (_: Exception) { return revoke(LiveUnavailableReason.INTERFACE_UNVERIFIED) }
        val owned = try { permitted.filter { policy.permits(it.handle.id) }.map { it.handle.id }.toSet() }
        catch (_: Exception) { return revoke(LiveUnavailableReason.NETWORK_UNOWNED) }
        synchronized(fence) {
            if (closed) return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            val ids = permitted.map { it.handle.id }.toSet()
            known.keys.retainAll(ids)
            for (facts in permitted) {
                val previous = known[facts.handle.id]
                if (previous == null || !sameFacts(previous.facts, facts)) {
                    generation = try { Math.incrementExact(generation) } catch (_: ArithmeticException) {
                        closed = true
                        selected.forEach { it.retire() }
                        return LiveBindingResult.Unavailable(LiveUnavailableReason.CLOCK_FAILED)
                    }
                    known[facts.handle.id] = Known(facts.copy(linkAddresses = facts.linkAddresses.toList(),
                        interfaceAddresses = facts.interfaceAddresses.toSet()), generation)
                }
            }
            val candidates = permitted.filter { it.handle.id in owned }.mapNotNull { facts ->
                val state = known[facts.handle.id] ?: return@mapNotNull null
                selected.firstOrNull { it.handle.id == facts.handle.id && !it.isRetired() &&
                    it.assignment.networkGeneration == state.generation } ?: run {
                    var lease: LiveNetworkLease? = null
                    lease = LiveNetworkLease.inspect(facts, state.generation) {
                        synchronized(fence) { !closed && selected.any { it === lease } }
                    }
                    lease
                }
            }
            val unique = candidates.filter { candidate ->
                candidates.count { it.assignment.index == candidate.assignment.index ||
                    it.assignment.address == candidate.assignment.address } == 1
            }.sortedWith(compareBy<LiveNetworkLease> { it.assignment.address }.thenBy { it.assignment.index }).take(4)
            selected.filter { old -> unique.none { it === old } }.forEach { it.retire() }
            selected = unique
            selected.forEach { it.recordPlatform(this) }
            return LiveBindingResult.Ready(unique.toList())
        }
    }

    fun currentLeases(): List<LiveNetworkLease> = synchronized(fence) { selected.toList() }

    internal fun actualHandle(lease: LiveNetworkLease): LiveNetworkHandle? = synchronized(fence) {
        if (!closed && selected.any { it === lease } && lease.handle is AndroidHandle) lease.handle else null
    }

    fun availableChoices(): List<LiveNetworkChoice> = currentLeases().filter {
        it.platformBinding() != null && it.current(System.nanoTime())
    }.map { LiveNetworkChoice(it.handle.id, it.assignment.identity, it.assignment.index,
        it.assignment.address, it.assignment.networkGeneration) }

    fun captureSelection(selectedNetworkHandle: Long): LiveBindingResult<LiveCastNetworkSelection> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        val network = currentLeases().singleOrNull { it.handle.id == selectedNetworkHandle && it.current(System.nanoTime()) }
            ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
        return LiveCastNetworkSelection.issue(network)?.let { LiveBindingResult.Ready(it) }
            ?: LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
    }

    fun receiverEndpoint(connection: Socket, connectionOwner: Any,
                         nowNs: Long): LiveBindingResult<LiveReceiverEndpointProof> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        return LiveReceiverEndpointProof.issue(this, connection, connectionOwner, nowNs)
    }

    fun invalidate() { synchronized(fence) { selected.forEach { it.retire() }; selected = emptyList() } }
    fun lost(networkHandle: Long) {
        synchronized(fence) {
            known.remove(networkHandle)
            selected.filter { it.handle.id == networkHandle }.forEach { it.retire() }
            selected = selected.filter { it.handle.id != networkHandle }
        }
    }

    private fun sameFacts(first: LiveNetworkFacts, second: LiveNetworkFacts): Boolean =
        first.handle.id == second.handle.id && first.interfaceName == second.interfaceName &&
            first.interfaceIndex == second.interfaceIndex && first.interfaceUp == second.interfaceUp &&
            first.loopback == second.loopback && first.nonVpn == second.nonVpn &&
            first.linkAddresses.toSet() == second.linkAddresses.toSet() &&
            first.interfaceAddresses == second.interfaceAddresses

    private fun revoke(reason: LiveUnavailableReason): LiveBindingResult.Unavailable {
        invalidate()
        return LiveBindingResult.Unavailable(reason)
    }

    /**
     * Public SDK 37 has Network.bindSocket and getSocketFactory, but NO TCP socket->Network
     * lookup. A connected ordinary Socket cannot be retroactively bound without changing the
     * cast route. Therefore address/interface uniqueness alone deliberately returns unavailable.
     * The provider never rebinds, replaces or reopens cast TCP for diagnostics.
     */
    fun proveExistingTcp(socket: Socket, nowNs: Long): LiveBindingResult<LiveNetworkLease> {
        if (!socket.isConnected || socket.isClosed || socket.localAddress !is Inet4Address ||
            socket.inetAddress !is Inet4Address)
            return LiveBindingResult.Unavailable(LiveUnavailableReason.IPV4_REQUIRED)
        val address = liveIpv4(socket.localAddress) ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.IPV4_REQUIRED)
        val matches = currentLeases().filter { it.assignment.address == address && it.current(nowNs) }
        if (matches.size != 1) return LiveBindingResult.Unavailable(
            if (matches.isEmpty()) LiveUnavailableReason.NETWORK_UNOWNED else LiveUnavailableReason.NETWORK_AMBIGUOUS)
        return LiveBindingResult.Unavailable(LiveUnavailableReason.TCP_NETWORK_ASSOCIATION_UNPROVEN)
    }

    override fun close() { synchronized(fence) { closed = true; selected.forEach { it.retire() }; selected = emptyList() } }

    companion object {
        /** Construction subscribes to nothing; explicit start is gated and never used by fixtures. */
        private var processInstance: Pair<LiveAndroidNetwork, LiveAndroidNetworkEvents>? = null
        private var processPolicy: LiveNetworkPolicy? = null

        @Synchronized fun android(context: Context, policy: LiveNetworkPolicy):
            LiveBindingResult<Pair<LiveAndroidNetwork, LiveAndroidNetworkEvents>> {
            if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
            val previous = processInstance
            previous?.let {
                if (!it.first.closed) {
                    return if (processPolicy === policy) LiveBindingResult.Ready(it)
                    else LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
                }
            }
            val manager = context.getSystemService(ConnectivityManager::class.java)
                ?: return LiveBindingResult.Unavailable(LiveUnavailableReason.NETWORK_UNOWNED)
            val inspector = object : LiveNetworkInspector {
                override fun permissionGranted() = LocalNetworkPermission.granted(context)
                override fun observations(): List<LiveNetworkFacts> = manager.allNetworks.mapNotNull { network ->
                    val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
                    val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                    val name = properties.interfaceName ?: return@mapNotNull null
                    val local = NetworkInterface.getByName(name) ?: return@mapNotNull null
                    val addresses = properties.linkAddresses.mapNotNull {
                        liveIpv4(it.address)?.let { address -> LiveIpv4Fact(address, it.prefixLength) }
                    }
                    val members = java.util.Collections.list(local.inetAddresses).mapNotNull { liveIpv4(it) }.toSet()
                    LiveNetworkFacts(AndroidHandle(network), name, local.index, local.isUp, local.isLoopback,
                        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
                            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                        addresses, members)
                }
            }
            val cache = LiveAndroidNetwork(inspector, policy)
            // A stopped observer cannot revive old leases; a new cache advances past its epochs.
            cache.generation = previous?.first?.generation ?: 0L
            return (cache to LiveAndroidNetworkEvents(manager, cache)).let {
                processPolicy = policy
                processInstance = it
                LiveBindingResult.Ready(it)
            }
        }
    }

    private class AndroidHandle(private val network: Network) : LiveNetworkHandle {
        override val identity: Any get() = network
        override val id: Long get() = network.networkHandle
        override fun bindUdp(socket: DatagramSocket) { network.bindSocket(socket) }
        override fun bindControl(socket: Socket) { network.bindSocket(socket) }
        override fun bindDescriptor(descriptor: FileDescriptor) { network.bindSocket(descriptor) }
    }
}

internal class LiveAndroidNetworkEvents(
    private val manager: ConnectivityManager,
    private val cache: LiveAndroidNetwork,
) : AutoCloseable {
    private val lifecycleFence = Any()
    private var registered = false
    private var starting = false
    private var closed = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { cache.refresh() }
        override fun onLost(network: Network) { cache.lost(network.networkHandle); cache.refresh() }
        override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) {
            cache.refresh()
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            cache.refresh()
        }
    }
    fun start(): LiveBindingResult<Unit> {
        if (!LiveSummaryFeature.available) return LiveBindingResult.Unavailable(LiveUnavailableReason.DISABLED)
        synchronized(lifecycleFence) {
            if (closed) return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            if (registered) return LiveBindingResult.Ready(Unit)
            if (starting) return LiveBindingResult.Unavailable(LiveUnavailableReason.BIND_FAILED)
            starting = true
        }
        return try {
            manager.registerNetworkCallback(NetworkRequest.Builder().clearCapabilities()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback)
            val keep = synchronized(lifecycleFence) {
                starting = false
                if (closed) false else { registered = true; true }
            }
            if (!keep) {
                unregister()
                return LiveBindingResult.Unavailable(LiveUnavailableReason.RETIRED)
            }
            cache.refresh()
            LiveBindingResult.Ready(Unit)
        } catch (_: Exception) {
            synchronized(lifecycleFence) { starting = false }
            LiveBindingResult.Unavailable(LiveUnavailableReason.PERMISSION_REQUIRED)
        }
    }
    override fun close() {
        val remove = synchronized(lifecycleFence) {
            closed = true
            registered.also { registered = false }
        }
        cache.close()
        if (remove) unregister()
    }
    private fun unregister() {
        try { manager.unregisterNetworkCallback(callback) } catch (_: Exception) { }
    }
}

internal fun liveIpv4(address: InetAddress?): Long? {
    if (address !is Inet4Address) return null
    return address.address.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xff) }
}

internal fun liveInet4(address: Long): Inet4Address {
    require(address in 1L..0xffffffffL)
    return InetAddress.getByAddress(byteArrayOf((address ushr 24).toByte(), (address ushr 16).toByte(),
        (address ushr 8).toByte(), address.toByte())) as Inet4Address
}
