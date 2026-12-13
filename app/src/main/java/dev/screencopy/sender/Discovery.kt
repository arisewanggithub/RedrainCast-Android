package dev.screencopy.sender

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

internal const val DISCOVERY_MAX_PACKET_BYTES = 1024

internal fun ambiguousDiscoveryInterfaces(interfaceNames: List<String>): Set<String> =
    interfaceNames.groupingBy { it }.eachCount().filterValues { it > 1 }.keys

internal fun <T> admitDiscoveryPacket(
    lock: Any,
    packet: DiscoverySocket.Packet,
    interfaceIndex: Int,
    family: Discovery.AddressFamily,
    isActive: () -> Boolean,
    decode: (DiscoverySocket.Packet) -> T,
    update: (T) -> Unit
): T? {
    if (packet.bytes.size > DISCOVERY_MAX_PACKET_BYTES) throw IOException("Oversized discovery packet")
    if (packet.interfaceIndex != interfaceIndex)
        throw IOException("Discovery ingress interface does not match receiving worker")
    if ((packet.source is Inet4Address) != (family == Discovery.AddressFamily.IPV4))
        throw IOException("Discovery source family does not match receiving worker")
    val decoded = decode(packet)
    return synchronized(lock) {
        if (!isActive()) null else decoded.also(update)
    }
}

internal class DiscoverySnapshotPublisher<T>(
    private val minimumIntervalNs: Long,
    private val snapshot: (Long) -> List<T>,
    private val update: (List<T>) -> Unit
) {
    private val lock = Any()
    private var lastPublishedNs = 0L

    fun publish(nowNs: Long, force: Boolean = false, isActive: () -> Boolean = { true }) {
        synchronized(lock) {
            if (!isActive()) return
            if (!force && lastPublishedNs != 0L &&
                nowNs - lastPublishedNs < minimumIntervalNs) return
            lastPublishedNs = nowNs
            val current = snapshot(nowNs)
            if (isActive()) update(current)
        }
    }
}

private fun parseEndpointAddress(value: String): InetAddress {
    require(value.isNotBlank() && '%' !in value) { "Endpoint must be a zone-free IP literal" }
    if (':' in value) {
        require(value.matches(Regex("[0-9A-Fa-f:.]+"))) { "Invalid IPv6 endpoint" }
        return (InetAddress.getByName(value) as? Inet6Address)
            ?: throw IllegalArgumentException("Invalid IPv6 endpoint")
    }
    val pieces = value.split('.')
    require(pieces.size == 4) { "Invalid IPv4 endpoint" }
    val octets = pieces.map { piece ->
        require(piece.isNotEmpty() && piece.length <= 3 && piece.all(Char::isDigit)) { "Invalid IPv4 endpoint" }
        piece.toIntOrNull()?.takeIf { it in 0..255 }?.toByte()
            ?: throw IllegalArgumentException("Invalid IPv4 endpoint")
    }
    return InetAddress.getByAddress(octets.toByteArray())
}

class Discovery(
    context: Context,
    private val update: (List<ReceiverGroup>) -> Unit,
    private val error: (String) -> Unit
) : Closeable {
    enum class AddressFamily { IPV4, IPV6 }

    class Endpoint(
        val host: String,
        val port: Int,
        val network: Network,
        val interfaceName: String,
        val family: AddressFamily,
        val seenAtNs: Long
    ) {
        internal val addressBytes: List<Byte> = parseEndpointAddress(host).address.toList()

        init {
            require(port in 1..65535)
            require(interfaceName.isNotBlank())
            require((parseEndpointAddress(host) is Inet4Address) == (family == AddressFamily.IPV4))
        }

        override fun equals(other: Any?): Boolean = other is Endpoint &&
            addressBytes == other.addressBytes && port == other.port &&
            network == other.network && interfaceName == other.interfaceName

        override fun hashCode(): Int =
            31 * (31 * (31 * addressBytes.hashCode() + port) + network.hashCode()) +
                interfaceName.hashCode()

        override fun toString(): String = "$host:$port@$interfaceName"
    }

    interface Receiver {
        val instanceId: String
        val name: String
        val state: String
        val receiveCapabilities: org.screencopy.receiver.protocol.ReceiveCapabilities?
        val diagnostic: org.screencopy.receiver.protocol.DiagnosticDiscovery?
        val endpoints: List<Endpoint>

        fun target(): ReceiverTarget
        fun target(endpoint: Endpoint): ReceiverTarget
    }

    data class ReceiverGroup(
        override val instanceId: String,
        override val name: String,
        override val state: String,
        override val receiveCapabilities: org.screencopy.receiver.protocol.ReceiveCapabilities?,
        override val diagnostic: org.screencopy.receiver.protocol.DiagnosticDiscovery?,
        override val endpoints: List<Endpoint>
    ) : Receiver {
        fun autoTarget(): ReceiverTarget {
            val first = orderedEndpoints().firstOrNull()
                ?: throw IllegalStateException("Receiver has no available endpoints")
            return ReceiverTarget(first.host, first.port, name,
                selection = ReceiverSelection.Auto(instanceId))
        }

        override fun target(): ReceiverTarget = autoTarget()

        override fun target(endpoint: Endpoint): ReceiverTarget {
            val current = endpoints.firstOrNull { it == endpoint && it.port == endpoint.port }
                ?: throw IllegalArgumentException("Receiver endpoint is no longer available")
            return ReceiverTarget(current.host, current.port, name, current.network,
                ReceiverSelection.Explicit(instanceId, current))
        }

        internal fun orderedEndpoints() = endpoints.sortedWith(
            compareBy<Endpoint> { if (it.family == AddressFamily.IPV4) 0 else 1 }
                .thenBy { it.host }.thenBy { it.interfaceName }
        )
    }

    private data class WorkerKey(val interfaceName: String, val family: AddressFamily)
    private class NetworkState(val network: Network) {
        var capabilities: NetworkCapabilities? = null
        var properties: LinkProperties? = null
        var signature = ""
        var interfaceIdentityLost = false
        var expectedInterfaceIndices: Set<Int>? = null
        val workers = mutableMapOf<WorkerKey, ReceiveWorker>()
    }
    private inner class ReceiveWorker(
        val state: NetworkState,
        val key: WorkerKey,
        val networkInterface: NetworkInterface,
        val socket: MulticastSocket,
        val ingress: DiscoverySocket
    ) {
        @Volatile var running = true
    }

    private val appContext = context.applicationContext
    private val multicastLock = checkNotNull(
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager?
    ).createMulticastLock("redraincast-discovery").apply { setReferenceCounted(false) }
    private val connectivity = checkNotNull(appContext.getSystemService(ConnectivityManager::class.java))
    private val lock = Any()
    private val states = linkedMapOf<Network, NetworkState>()
    private var reportedAmbiguousInterfaces = emptySet<String>()
    private var reportedUnknownInterfaces = emptySet<Network>()
    private val directory = ReceiverDirectory()
    private val snapshotPublisher = DiscoverySnapshotPublisher(
        SNAPSHOT_MIN_INTERVAL_NS, directory::snapshot, update)
    @Volatile private var closed = false
    private var networkRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            synchronized(lock) {
                if (closed) return
                states.getOrPut(network) { NetworkState(network) }
                reconcileAll()
            }
            publishSnapshot(force = true)
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            synchronized(lock) {
                val state = states[network] ?: return
                state.capabilities = capabilities
                reconcileAll()
            }
            publishSnapshot(force = true)
        }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            synchronized(lock) {
                val state = states[network] ?: return
                val signature = "${properties.interfaceName}:${properties.linkAddresses.joinToString()}"
                if (state.signature != signature) {
                    if (state.signature.isNotEmpty()) {
                        if (state.properties?.interfaceName != properties.interfaceName) {
                            state.expectedInterfaceIndices = null
                        } else if (state.workers.isNotEmpty()) {
                            state.expectedInterfaceIndices = state.workers.values
                                .map { it.networkInterface.index }.toSet()
                        }
                        stopWorkers(state)
                        directory.networkLost(network)
                    }
                    state.signature = signature
                    state.properties = properties
                }
                reconcileAll()
            }
            publishSnapshot(force = true)
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                val state = states.remove(network) ?: return
                stopWorkers(state)
                directory.networkLost(network)
                reconcileAll()
            }
            publishSnapshot(force = true)
        }
    }

    init {
        try {
            multicastLock.acquire()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            connectivity.registerNetworkCallback(request, networkCallback)
            networkRegistered = true
        } catch (e: Exception) {
            if (multicastLock.isHeld) multicastLock.release()
            throw e
        }
    }

    private fun isEligible(state: NetworkState): Boolean {
        val capabilities = state.capabilities ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    private fun reconcileAll() {
        if (closed) return
        if (states.values.any { it.capabilities == null || it.properties == null }) {
            states.values.forEach { state ->
                stopWorkers(state)
                directory.networkLost(state.network)
            }
            return
        }
        val unknownInterfaces = states.values.filter {
            isEligible(it) && it.properties?.interfaceName.isNullOrBlank()
        }.map { it.network }.toSet()
        val newlyUnknown = unknownInterfaces - reportedUnknownInterfaces
        reportedUnknownInterfaces = unknownInterfaces
        if (unknownInterfaces.isNotEmpty()) {
            states.values.forEach { state ->
                stopWorkers(state)
                directory.networkLost(state.network)
            }
            newlyUnknown.forEach { network ->
                android.util.Log.w("ScreenCopySender",
                    "event=DISCOVERY_UNKNOWN_INTERFACE network=$network")
                error("Discovery is unavailable while a local network path is being identified.")
            }
            return
        }
        val interfaceNames = states.values.filter(::isEligible)
            .mapNotNull { it.properties?.interfaceName?.takeIf(String::isNotBlank) }
        val ambiguous = ambiguousDiscoveryInterfaces(interfaceNames)
        val newlyAmbiguous = ambiguous - reportedAmbiguousInterfaces
        reportedAmbiguousInterfaces = ambiguous
        states.values.forEach { state ->
            if (state.properties?.interfaceName in ambiguous) {
                stopWorkers(state)
                directory.networkLost(state.network)
            } else {
                reconcile(state)
            }
        }
        newlyAmbiguous.forEach { interfaceName ->
            android.util.Log.w("ScreenCopySender",
                "event=DISCOVERY_AMBIGUOUS_INTERFACE interface=$interfaceName")
            error("Discovery is unavailable on one local network path. Other networks remain available.")
        }
    }

    private fun reconcile(state: NetworkState) {
        if (closed) return
        if (state.interfaceIdentityLost) {
            stopWorkers(state)
            directory.networkLost(state.network)
            return
        }
        val properties = state.properties ?: return
        if (!isEligible(state)) {
            stopWorkers(state)
            directory.networkLost(state.network)
            return
        }
        val interfaceName = properties.interfaceName?.takeIf { it.isNotBlank() } ?: return
        val networkInterface = try {
            val current = NetworkInterface.getByName(interfaceName)
                ?: throw IOException("Network interface is unavailable")
            if (!current.supportsMulticast())
                throw IOException("Network interface does not support multicast")
            if (current.index <= 0) throw IOException("Network interface has no index")
            current
        } catch (e: Exception) {
            stopWorkers(state)
            directory.networkLost(state.network)
            reportWorkerFailure(state.network, interfaceName, e)
            return
        }
        val expectedInterfaceIndices = state.expectedInterfaceIndices
        state.expectedInterfaceIndices = null
        if ((expectedInterfaceIndices != null &&
                (expectedInterfaceIndices.size != 1 || networkInterface.index !in expectedInterfaceIndices)) ||
            state.workers.values.any { it.networkInterface.index != networkInterface.index }) {
            state.interfaceIdentityLost = true
            stopWorkers(state)
            directory.networkLost(state.network)
            reportWorkerFailure(state.network, interfaceName, IOException("Network interface index changed"))
            return
        }
        val families = properties.linkAddresses.mapNotNull {
            when (it.address) {
                is Inet4Address -> AddressFamily.IPV4
                is Inet6Address -> AddressFamily.IPV6
                else -> null
            }
        }.toSet()
        val desired = families.map { WorkerKey(interfaceName, it) }.toSet()
        state.workers.keys.toList().filterNot { it in desired }.forEach { key ->
            state.workers.remove(key)?.let(::stopWorker)
        }
        for (key in desired) {
            if (key in state.workers) continue
            try {
                val group = multicastGroup(key.family)
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                try {
                    state.network.bindSocket(socket)
                    socket.networkInterface = networkInterface
                    socket.timeToLive = 1
                    socket.soTimeout = 500
                    socket.joinGroup(InetSocketAddress(group, DISCOVERY_PORT), networkInterface)
                } catch (e: Exception) {
                    socket.close()
                    throw e
                }
                val ingress = try {
                    DiscoverySocket.open(socket)
                } catch (e: Exception) {
                    socket.close()
                    throw e
                }
                val worker = ReceiveWorker(state, key, networkInterface, socket, ingress)
                state.workers[key] = worker
                try {
                    Thread({ read(worker) }, "receiver-discovery-${key.family}-${interfaceName}").apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: Exception) {
                    state.workers.remove(key)
                    stopWorker(worker)
                    try {
                        ingress.close()
                    } catch (closeError: IOException) {
                        e.addSuppressed(closeError)
                    }
                    throw e
                }
            } catch (e: Exception) {
                reportWorkerFailure(state.network, interfaceName, e)
            }
        }
    }

    private fun read(worker: ReceiveWorker) {
        var lastWarning = 0L
        try {
            while (!closed && worker.running) {
                try {
                    val packet = worker.ingress.receive()
                    if (packet == null) {
                        publishSnapshot()
                        continue
                    }
                    val decoded = admitDiscoveryPacket(
                        lock, packet, worker.networkInterface.index, worker.key.family,
                        isActive = {
                            !closed && worker.running &&
                                worker.state.workers[worker.key] === worker &&
                                states[worker.state.network] === worker.state
                        },
                        decode = {
                            decodeAdvertisement(it.bytes, it.source, worker.state.network,
                                worker.key.interfaceName, System.nanoTime())
                        },
                        update = { directory.update(it.receiver, it.endpoint) }
                    )
                    if (decoded != null && dev.redrain.cast.BuildConfig.DEBUG) {
                        android.util.Log.d("ScreenCopySender",
                            "event=DISCOVERY_PACKET_ACCEPTED source=${packet.source.hostAddress?.substringBefore('%')} " +
                                "addresses=${decoded.addresses.joinToString(",")} network=${worker.state.network} " +
                                "interface=${worker.key.interfaceName} family=${worker.key.family} " +
                                "instanceId=${decoded.receiver.instanceId} port=${decoded.endpoint.port}")
                    }
                } catch (e: Exception) {
                    if (!closed && worker.running &&
                        (lastWarning == 0L || System.nanoTime() - lastWarning >= FAILURE_WARNING_NS)) {
                        android.util.Log.w("ScreenCopySender",
                            "event=DISCOVERY_RECEIVE_REJECTED network=${worker.state.network} interface=${worker.key.interfaceName} cause=${e.javaClass.simpleName}")
                        lastWarning = System.nanoTime()
                    }
                }
                publishSnapshot()
            }
        } finally {
            try {
                worker.ingress.close()
            } catch (e: IOException) {
                android.util.Log.w("ScreenCopySender", "event=DISCOVERY_SOCKET_CLOSE_FAILED", e)
            }
        }
    }

    private fun publishSnapshot(force: Boolean = false) {
        snapshotPublisher.publish(System.nanoTime(), force) { !closed }
    }

    private fun reportWorkerFailure(network: Network, interfaceName: String, cause: Exception) {
        android.util.Log.w("ScreenCopySender",
            "event=DISCOVERY_SOURCE_UNAVAILABLE network=$network interface=$interfaceName cause=${cause.javaClass.simpleName}")
        if (!closed) error("Discovery is unavailable on one local network path. Other networks remain available.")
    }

    private fun stopWorkers(state: NetworkState) {
        state.workers.values.toList().forEach(::stopWorker)
        state.workers.clear()
    }

    private fun stopWorker(worker: ReceiveWorker) {
        worker.running = false
        worker.socket.close()
    }

    override fun close() {
        if (closed) return
        closed = true
        synchronized(lock) {
            states.values.forEach(::stopWorkers)
            states.clear()
        }
        if (networkRegistered) {
            connectivity.unregisterNetworkCallback(networkCallback)
            networkRegistered = false
        }
        if (multicastLock.isHeld) multicastLock.release()
    }

    companion object {
        const val DISCOVERY_PORT = 27183
        private const val MAX_ADDRESSES = 16
        private const val FAILURE_WARNING_NS = 5_000_000_000L
        private const val SNAPSHOT_MIN_INTERVAL_NS = 500_000_000L
        private val IPV4_GROUP = InetAddress.getByName("239.255.83.67")
        private val IPV6_GROUP = InetAddress.getByName("ff12::d343:5243")

        private data class DecodedAdvertisement(
            val receiver: ReceiverGroup,
            val endpoint: Endpoint,
            val addresses: List<String>
        )

        private fun multicastGroup(family: AddressFamily): InetAddress =
            if (family == AddressFamily.IPV4) IPV4_GROUP else IPV6_GROUP

        internal fun decode(
            bytes: ByteArray,
            source: InetAddress,
            network: Network,
            interfaceName: String,
            now: Long
        ): Pair<ReceiverGroup, Endpoint> =
            decodeAdvertisement(bytes, source, network, interfaceName, now).let { it.receiver to it.endpoint }

        private fun decodeAdvertisement(
            bytes: ByteArray,
            source: InetAddress,
            network: Network,
            interfaceName: String,
            now: Long
        ): DecodedAdvertisement {
            if (bytes.size > DISCOVERY_MAX_PACKET_BYTES) throw IOException("Oversized discovery packet")
            val json = Wire.parseJson(bytes)
            if (Json.string(json, "protocol") != "screencopy" ||
                Json.integer(json, "version") != org.screencopy.receiver.protocol.WireV4.VERSION)
                throw IOException("VERSION: discovery requires wire protocol version 4")
            val name = Json.string(json, "name")
            val port = Json.integer(json, "port")
            val state = Json.string(json, "state")
            ReceiverTarget(source.hostAddress.substringBefore('%'), port, name, network)
            if (state !in setOf("available", "busy")) throw IOException("Invalid discovery state")
            val identity = Json.string(json, "instanceId")
            if (!identity.matches(Regex("[A-Fa-f0-9]{32}")))
                throw IOException("Invalid discovery instance identity")
            val addressesJson = json.optJSONArray("addresses")
                ?: throw IOException("Discovery advertisement has no address list")
            if (addressesJson.length() !in 1..MAX_ADDRESSES)
                throw IOException("Invalid discovery address count")
            val addresses = (0 until addressesJson.length()).map { index ->
                val value = addressesJson.opt(index) as? String
                    ?: throw IOException("Invalid discovery address")
                parseIpLiteral(value)
            }
            val sourceBytes = source.address.toList()
            if (addresses.none { it.address.toList() == sourceBytes })
                throw IOException("Discovery source is not in the advertised address list")
            val capabilities = if (json.has("receiveCapabilities"))
                org.screencopy.receiver.protocol.ReceiveCapabilities.parse(json.getJSONObject("receiveCapabilities")) else null
            val diagnostic = if (json.has("diagnostic"))
                org.screencopy.receiver.protocol.DiagnosticDiscovery.parse(json.opt("diagnostic")) else null
            val endpoint = Endpoint(source.hostAddress.substringBefore('%'), port, network, interfaceName,
                family(source), now)
            val group = ReceiverGroup(identity.lowercase(), name, state, capabilities, diagnostic, listOf(endpoint))
            return DecodedAdvertisement(group, endpoint, addresses.map {
                it.hostAddress.substringBefore('%')
            })
        }

        private fun family(address: InetAddress) = when (address) {
            is Inet4Address -> AddressFamily.IPV4
            is Inet6Address -> AddressFamily.IPV6
            else -> throw IOException("Unsupported discovery source address family")
        }

        private fun parseIpLiteral(value: String): InetAddress = try { parseEndpointAddress(value) }
        catch (error: IllegalArgumentException) { throw IOException("Invalid discovery address literal", error) }
    }
}
