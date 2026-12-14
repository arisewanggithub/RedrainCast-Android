package dev.screencopy.sender

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.system.OsConstants
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

internal fun ReceiverTarget.resolveManualScope(manager: ConnectivityManager): ReceiverTarget {
    if (selection != null || manualScope != null || ':' !in host) return this
    val address = InetAddress.getByName(host) as? Inet6Address ?: return this
    if (!address.isLinkLocalAddress || address.scopeId != 0) return this
    data class Route(val target: ReceiverTarget, val scope: ReceiverTarget.InterfaceScope)
    val routes = mutableListOf<Route>()
    for (candidate in manager.allNetworks) {
        if (network != null && network != candidate) continue
        val capabilities = manager.getNetworkCapabilities(candidate)
            ?: throw IOException("Local networks are changing; retry Manual connection.")
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
        val properties = manager.getLinkProperties(candidate)
            ?: throw IOException("Local networks are changing; retry Manual connection.")
        val name = properties.interfaceName?.takeIf(String::isNotBlank)
            ?: throw IOException("Sender interface is not yet available; retry Manual connection.")
        val usable = properties.linkAddresses.filter {
            it.address is Inet6Address && it.address.isLinkLocalAddress &&
                it.flags and OsConstants.IFA_F_DADFAILED == 0 &&
                (it.flags and OsConstants.IFA_F_TENTATIVE == 0 || it.flags and OsConstants.IFA_F_OPTIMISTIC != 0)
        }
        if (usable.isEmpty()) continue
        val current = NetworkInterface.getByName(name)
            ?: throw IOException("Sender interface changed; retry Manual connection.")
        if (!current.isUp || current.index <= 0) continue
        val localAddresses = current.inetAddresses.toList()
        if (usable.none { entry -> localAddresses.any { it.address.contentEquals(entry.address.address) } })
            throw IOException("Sender interface addresses changed; retry Manual connection.")
        val scope = ReceiverTarget.InterfaceScope(name, current.index)
        routes.add(Route(copy(network = candidate), scope))
    }
    if (routes.size != 1) {
        val literal = checkNotNull(address.hostAddress).substringBefore('%')
        val choices = routes.map { "$literal%${it.scope.name}" }.distinct().sorted()
        throw IOException(if (choices.isEmpty())
            "No usable sender Wi-Fi/Ethernet IPv6 interface. Connect to the receiver's local network and retry, or enter its IPv4 address."
        else "Choose the sender interface: enter ${choices.joinToString(" or ")} in the address field. Use the interface on the receiver's network, not the receiver's zone.")
    }
    val route = routes.single()
    val scoped = Inet6Address.getByAddress(null, address.address, route.scope.index)
    return route.target.copy(host = checkNotNull(scoped.hostAddress), manualScope = route.scope)
}
