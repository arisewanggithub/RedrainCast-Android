package dev.screencopy.sender

import android.net.Network
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface

/** Name is a label, never peer identity. Endpoint selection is in-memory only. */
data class ReceiverTarget(
    val host: String,
    val port: Int,
    val name: String = "Receiver",
    val network: Network? = null,
    val selection: ReceiverSelection? = null,
    val manualScope: InterfaceScope? = null
) {
    data class InterfaceScope(val name: String, val index: Int)

    val instanceId: String? get() = selection?.instanceId

    internal fun socketAddress(): InetSocketAddress {
        val socketAddress = InetSocketAddress(host, port)
        val address = socketAddress.address as? Inet6Address ?: return socketAddress
        if (!address.isLinkLocalAddress) return socketAddress
        manualScope?.let { scope ->
            val current = NetworkInterface.getByName(scope.name)
            if (current == null || current.index != scope.index || !current.isUp ||
                current.inetAddresses.toList().none { it is Inet6Address && it.isLinkLocalAddress })
                throw IOException("Selected sender interface is no longer available; reconnect and choose the interface again.")
            return InetSocketAddress(Inet6Address.getByAddress(null, address.address, scope.index), port)
        }
        val endpoint = (selection as? ReceiverSelection.Explicit)?.endpoint ?: run {
            if (address.scopeId == 0)
                throw IOException("Link-local receiver needs a sender interface. Use Manual connection and add a sender-local zone, for example fe80::1234%wlan0.")
            return socketAddress
        }
        if (network != endpoint.network)
            throw IOException("Selected receiver network does not match discovery ingress")
        val index = NetworkInterface.getByName(endpoint.interfaceName)?.index
            ?.takeIf { it > 0 }
            ?: throw IOException("Selected receiver interface is no longer available")
        // Network binding selects routing, not the destination's IPv6 link-local zone.
        return InetSocketAddress(Inet6Address.getByAddress(null, address.address, index), port)
    }

    init {
        Settings.require(host.isNotBlank() && host.length <= 253 && host == host.trim(), "Enter receiver IP/address")
        Settings.range(port, 1, 65535, "Receiver port")
        Settings.require(name.isNotEmpty() && name.length <= 80, "Invalid receiver name")
    }
}
