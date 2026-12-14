package dev.redrain.cast

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.system.OsConstants
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.screencopy.receiver.net.ReceiverDisplayInterface
import org.screencopy.receiver.net.receiverDisplayAddressSnapshot
import org.screencopy.receiver.net.receiverDisplayAddresses
import java.net.Inet6Address
import java.net.InetAddress

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ReceiverDisplayNetworkInfoTest {
    private val manager = Mockito.mock(ConnectivityManager::class.java)
    private val ims = Mockito.mock(Network::class.java)
    private val internet = Mockito.mock(Network::class.java)
    private val other = Mockito.mock(Network::class.java)
    private val info = ReceiverDisplayNetworkInfo(manager)

    private fun link(network: Network, name: String, addresses: List<LinkAddress> = emptyList()) {
        val properties = Mockito.mock(LinkProperties::class.java)
        Mockito.`when`(properties.interfaceName).thenReturn(name)
        Mockito.`when`(properties.linkAddresses).thenReturn(addresses)
        Mockito.`when`(manager.getLinkProperties(network)).thenReturn(properties)
    }

    private fun caps(network: Network, ims: Boolean = false, internet: Boolean = false,
                     cellular: Boolean = false, vpn: Boolean = false,
                     wifi: Boolean = false, ethernet: Boolean = false) {
        val capabilities = Mockito.mock(NetworkCapabilities::class.java)
        Mockito.`when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_IMS)).thenReturn(ims)
        Mockito.`when`(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)).thenReturn(internet)
        Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)).thenReturn(cellular)
        Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).thenReturn(vpn)
        Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)).thenReturn(wifi)
        Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)).thenReturn(ethernet)
        Mockito.`when`(manager.getNetworkCapabilities(network)).thenReturn(capabilities)
    }

    @Test fun lanPolicyUsesLiveTransportAndInterfaceMetadataAndKeepsNativeScope() {
        val scoped = InetAddress.getByName("fe80::7%42") as Inet6Address
        val unscoped = InetAddress.getByName("fe80::7")
        val entry = Mockito.mock(LinkAddress::class.java)
        Mockito.`when`(entry.address).thenReturn(unscoped)
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(ims, internet, other))
        link(ims, "vendor-radio", listOf(entry))
        caps(ims, wifi = true)
        link(internet, "usb-lan", listOf(entry))
        caps(internet, ethernet = true, internet = true)
        link(other, "wlan-cellular")
        caps(other, cellular = true, internet = true)
        val ipv4 = InetAddress.getByName("192.168.1.2")
        val global = InetAddress.getByName("2001:4860::7")
        val interfaces = listOf("vendor-radio", "usb-lan", "wlan-cellular", "eth-unknown").map {
            ReceiverDisplayInterface(it, false, listOf(ipv4, scoped, global))
        }
        val metadata = info.snapshot()
        assertEquals(setOf("vendor-radio", "usb-lan"), metadata.lanInterfaces)
        val selected = receiverDisplayAddressSnapshot(interfaces, metadata)
        for ((name, network) in listOf("vendor-radio" to ims, "usb-lan" to internet)) {
            val candidates = selected.filter { it.interfaceName == name }
            assertEquals(listOf(ipv4, scoped), candidates.map { it.address })
            assertSame(scoped, candidates.last().address)
            assertEquals(42, (candidates.last().address as Inet6Address).scopeId)
            assertSame(network, candidates.last().network)
            assertFalse(candidates.last().displayHost.contains('%'))
        }
        for (name in listOf("wlan-cellular", "eth-unknown")) {
            assertEquals(listOf(ipv4, global), selected.filter { it.interfaceName == name }.map { it.address })
        }
        caps(ims, vpn = true, wifi = true)
        assertTrue(receiverDisplayAddressSnapshot(interfaces, info.snapshot()).none { it.interfaceName == "vendor-radio" })
        Mockito.`when`(manager.getNetworkCapabilities(internet)).thenReturn(null)
        assertFalse("Missing capabilities must not guess LAN from a name", "usb-lan" in info.snapshot().lanInterfaces)
    }

    @Test fun imsOnlyAndSharedInternetInterfacesFollowLiveSnapshots() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(ims, internet, other))
        link(ims, "shared")
        link(internet, "shared")
        link(other, "vpn")
        caps(ims, ims = true, cellular = true)
        caps(internet, internet = true, cellular = true)
        caps(other, vpn = true)
        var result = info.snapshot()
        assertTrue(result.imsOnlyInterfaces.isEmpty())
        assertEquals(setOf("shared"), result.internetCellularInterfaces)
        assertEquals(setOf("vpn"), result.vpnInterfaces)

        link(ims, "ims")
        result = info.snapshot()
        assertEquals(setOf("ims"), result.imsOnlyInterfaces)
        caps(ims, ims = true, internet = true, cellular = true)
        assertTrue(info.snapshot().imsOnlyInterfaces.isEmpty())
    }

    @Test fun linkAddressFlagsAndPrefixAreCaptured() {
        val address = Mockito.mock(LinkAddress::class.java)
        val ip = InetAddress.getByName("2001:4860:1:2::7") as Inet6Address
        Mockito.`when`(address.address).thenReturn(ip)
        Mockito.`when`(address.prefixLength).thenReturn(64)
        Mockito.`when`(address.scope).thenReturn(OsConstants.RT_SCOPE_UNIVERSE)
        Mockito.`when`(address.flags).thenReturn(OsConstants.IFA_F_TEMPORARY)
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(internet))
        link(internet, "wlan0", listOf(address))
        caps(internet, internet = true)
        val info = info.snapshot().ipv6Addresses.getValue("wlan0").single()
        assertEquals(ip, info.address)
        assertEquals(64, info.prefixLength)
        assertEquals(OsConstants.RT_SCOPE_UNIVERSE, info.scope)
        assertTrue(info.temporary)
        assertTrue(info.usable)
    }

    @Test fun galaxyLikeSnapshotKeepsWifiLinkLocalAndCellularGlobal() {
        fun ip(value: String) = InetAddress.getByName(value)
        fun address(value: String, flags: Int): LinkAddress {
            val entry = Mockito.mock(LinkAddress::class.java)
            Mockito.`when`(entry.address).thenReturn(ip(value))
            Mockito.`when`(entry.prefixLength).thenReturn(64)
            Mockito.`when`(entry.scope).thenReturn(OsConstants.RT_SCOPE_UNIVERSE)
            Mockito.`when`(entry.flags).thenReturn(flags)
            return entry
        }
        val stableUla = ip("fd12:3456:789a::1")
        val temporaryUla = ip("fd12:3456:789a::2")
        val global = ip("2001:4860:1234:5678::1")
        val linkLocal = ip("fe80::7%42")
        val wifi = ReceiverDisplayInterface("wlan0", false, listOf(ip("192.168.1.2"), stableUla, temporaryUla, linkLocal))
        val imsInterface = ReceiverDisplayInterface("rmnet_ims", true, listOf(ip("10.0.0.1")))
        val cellular = ReceiverDisplayInterface("rmnet_data", true, listOf(ip("192.0.0.2"), global))
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(ims, internet, other))
        link(ims, "rmnet_ims")
        caps(ims, ims = true, cellular = true)
        link(internet, "wlan0", listOf(address("fd12:3456:789a::1", 0x164),
            address("fd12:3456:789a::2", 0x65), address("fe80::7", 0)))
        caps(internet, internet = true, wifi = true)
        link(other, "rmnet_data")
        caps(other, internet = true, cellular = true)
        val displayed = receiverDisplayAddresses(listOf(wifi, imsInterface, cellular), info.snapshot())
        assertEquals(listOf("192.168.1.2") +
            listOf(global.hostAddress, checkNotNull(linkLocal.hostAddress).substringBefore('%')).sorted(), displayed)
    }

    @Test fun dadFailedAndNonOptimisticTentativeCannotReplaceTemporaryAddress() {
        val stable = InetAddress.getByName("fd12:3456::1")
        val temporary = InetAddress.getByName("fd12:3456::2")
        val stableLink = Mockito.mock(LinkAddress::class.java)
        val temporaryLink = Mockito.mock(LinkAddress::class.java)
        for ((link, ip) in listOf(stableLink to stable, temporaryLink to temporary)) {
            Mockito.`when`(link.address).thenReturn(ip)
            Mockito.`when`(link.prefixLength).thenReturn(64)
            Mockito.`when`(link.scope).thenReturn(OsConstants.RT_SCOPE_UNIVERSE)
        }
        Mockito.`when`(temporaryLink.flags).thenReturn(OsConstants.IFA_F_TEMPORARY)
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(internet))
        link(internet, "wlan0", listOf(stableLink, temporaryLink))
        caps(internet, internet = true)
        val iface = ReceiverDisplayInterface("wlan0", false, listOf(stable, temporary))
        for (flags in listOf(OsConstants.IFA_F_DADFAILED, OsConstants.IFA_F_TENTATIVE,
            OsConstants.IFA_F_DADFAILED or OsConstants.IFA_F_OPTIMISTIC)) {
            Mockito.`when`(stableLink.flags).thenReturn(flags)
            assertEquals(2, receiverDisplayAddresses(listOf(iface), info.snapshot()).size)
        }
        Mockito.`when`(stableLink.flags).thenReturn(OsConstants.IFA_F_DEPRECATED)
        assertEquals(listOf(stable.hostAddress), receiverDisplayAddresses(listOf(iface), info.snapshot()))
    }

    @Test fun missingDataAndPermissionErrorsDoNotMisclassifyInterfaces() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(ims, other))
        link(ims, "shared")
        caps(ims, ims = true)
        link(other, "shared")
        assertTrue(info.snapshot().imsOnlyInterfaces.isEmpty())

        Mockito.`when`(manager.getLinkProperties(other)).thenReturn(null)
        caps(other, internet = true)
        assertTrue(info.snapshot().imsOnlyInterfaces.isEmpty())

        Mockito.`when`(manager.getLinkProperties(other)).thenThrow(SecurityException())
        assertTrue(info.snapshot().imsOnlyInterfaces.isEmpty())
        Mockito.`when`(manager.allNetworks).thenThrow(SecurityException())
        assertTrue(info.snapshot().imsOnlyInterfaces.isEmpty())
    }
}
