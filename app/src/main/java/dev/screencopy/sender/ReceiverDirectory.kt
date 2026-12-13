package dev.screencopy.sender

import android.net.Network
import java.io.IOException

/** Source endpoint grouping and expiry; only observed advertisement sources become endpoints. */
internal class ReceiverDirectory(private val ownInstanceId: String? = null) {
    private data class EndpointKey(
        val address: List<Byte>,
        val network: Network,
        val interfaceName: String
    )

    private data class Entry(
        var name: String,
        var state: String,
        var receiveCapabilities: org.screencopy.receiver.protocol.ReceiveCapabilities?,
        var diagnostic: org.screencopy.receiver.protocol.DiagnosticDiscovery?,
        val endpoints: LinkedHashMap<EndpointKey, Discovery.Endpoint>
    )

    private val receivers = linkedMapOf<String, Entry>()

    @Synchronized
    fun update(receiver: Discovery.ReceiverGroup, source: Discovery.Endpoint) {
        val id = receiver.instanceId.lowercase()
        if (ownInstanceId?.equals(id, ignoreCase = true) == true) return
        val current = receivers[id]
        if (current == null && receivers.size >= MAX_RECEIVERS) {
            throw IOException("Discovery receiver limit exceeded")
        }
        val key = EndpointKey(source.addressBytes.toList(), source.network, source.interfaceName)
        if (current != null && key !in current.endpoints &&
            current.endpoints.size >= MAX_ENDPOINTS_PER_RECEIVER) {
            throw IOException("Discovery endpoint limit exceeded")
        }
        val entry = current ?: Entry(receiver.name, receiver.state, receiver.receiveCapabilities,
            receiver.diagnostic, linkedMapOf()).also { receivers[id] = it }
        entry.name = receiver.name
        entry.state = receiver.state
        entry.receiveCapabilities = receiver.receiveCapabilities
        entry.diagnostic = receiver.diagnostic
        entry.endpoints[key] = source
    }

    @Synchronized
    fun snapshot(now: Long): List<Discovery.ReceiverGroup> {
        val expired = receivers.values.iterator()
        while (expired.hasNext()) {
            val entry = expired.next()
            entry.endpoints.entries.removeAll { now - it.value.seenAtNs > ENDPOINT_TTL_NS }
            if (entry.endpoints.isEmpty()) expired.remove()
        }
        return receivers.map { (id, entry) ->
            Discovery.ReceiverGroup(id, entry.name, entry.state, entry.receiveCapabilities, entry.diagnostic,
                entry.endpoints.values.toList())
        }
    }

    @Synchronized
    fun networkLost(network: Network) {
        receivers.values.forEach { entry ->
            entry.endpoints.entries.removeAll { it.key.network == network }
        }
        receivers.entries.removeAll { it.value.endpoints.isEmpty() }
    }

    @Synchronized
    fun networkChanged() {
        receivers.clear()
    }

    companion object {
        const val ENDPOINT_TTL_NS = 5_000_000_000L
        private const val MAX_RECEIVERS = 64
        private const val MAX_ENDPOINTS_PER_RECEIVER = 16
    }
}
