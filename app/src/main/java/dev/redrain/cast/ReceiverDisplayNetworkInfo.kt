package dev.redrain.cast

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.system.OsConstants
import android.util.Log
import org.screencopy.receiver.net.ReceiverDisplayNetworks
import org.screencopy.receiver.net.ReceiverIpv6Address
import org.screencopy.receiver.net.receiverAddressNetworkKey
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicReference

internal class ReceiverDisplayNetworkInfo(private val manager: ConnectivityManager?) {
    private val lastIssue = AtomicReference<String?>(null)

    fun snapshot(): ReceiverDisplayNetworks {
        val issues = sortedSetOf<String>()
        val byInterface = mutableMapOf<String, MutableList<NetworkCapabilities?>>()
        val addresses = mutableMapOf<String, MutableList<ReceiverIpv6Address>>()
        val addressNetworks = mutableMapOf<String, android.net.Network>()
        var incompleteLinks = false
        val networks = try {
            manager?.allNetworks ?: run {
                issues.add("manager-unavailable")
                emptyArray()
            }
        } catch (_: SecurityException) {
            issues.add("network-permission")
            emptyArray()
        }
        for (network in networks) {
            val link = try {
                manager?.getLinkProperties(network)
            } catch (_: SecurityException) {
                issues.add("link-permission")
                null
            }
            val capabilities = try {
                manager?.getNetworkCapabilities(network)
            } catch (_: SecurityException) {
                issues.add("capabilities-permission")
                null
            }
            if (capabilities == null) issues.add("capabilities-unavailable")
            if (link == null) {
                issues.add("link-unavailable")
                incompleteLinks = true
                continue
            }
            val name = link.interfaceName
            if (name.isNullOrBlank()) {
                issues.add("interface-unavailable")
                incompleteLinks = true
            } else {
                byInterface.getOrPut(name) { mutableListOf() }.add(capabilities)
                for (entry in link.linkAddresses) {
                    addressNetworks[receiverAddressNetworkKey(name, entry.address)] = network
                    val address = entry.address as? Inet6Address ?: continue
                    val flags = entry.flags
                    // Deprecated addresses remain valid destinations. Optimistic DAD permits use;
                    // only failed DAD or non-optimistic tentative addresses are unsuitable here.
                    val receivable = flags and OsConstants.IFA_F_DADFAILED == 0 &&
                        (flags and OsConstants.IFA_F_TENTATIVE == 0 || flags and OsConstants.IFA_F_OPTIMISTIC != 0)
                    addresses.getOrPut(name) { mutableListOf() }.add(ReceiverIpv6Address(
                        address, entry.prefixLength, entry.scope,
                        flags and OsConstants.IFA_F_TEMPORARY != 0, receivable))
                }
            }
        }
        val issue = issues.joinToString(",").ifEmpty { null }
        if (lastIssue.getAndSet(issue) != issue) {
            if (issue != null) Log.w("ScreenCopyReceiver", "event=DISPLAY_NETWORK_INFO_INCOMPLETE reason=$issue")
            else Log.i("ScreenCopyReceiver", "event=DISPLAY_NETWORK_INFO_RESTORED")
        }
        fun NetworkCapabilities.internet() = hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        return ReceiverDisplayNetworks(
            vpnInterfaces = byInterface.filterValues { entries ->
                entries.any { it?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
            }.keys,
            imsOnlyInterfaces = if (incompleteLinks) emptySet() else byInterface.filterValues { entries ->
                entries.isNotEmpty() && entries.all {
                    it != null && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_IMS) && !it.internet()
                }
            }.keys,
            internetCellularInterfaces = byInterface.filterValues { entries ->
                entries.any { it != null && it.internet() && it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
            }.keys,
            lanInterfaces = byInterface.filterValues { entries ->
                entries.any { it != null && (it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) }
            }.keys,
            ipv6Addresses = addresses,
            addressNetworks = addressNetworks
        )
    }
}
