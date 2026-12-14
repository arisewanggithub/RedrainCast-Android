package dev.screencopy.sender

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.system.OsConstants
import dev.redrain.cast.diagnostics.DiagnosticArmRegistry
import dev.redrain.cast.diagnostics.DiagnosticRecorder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.screencopy.receiver.protocol.DiagnosticProxyNegotiation
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ManualReceiverRoutingTest {
    private val manager = Mockito.mock(ConnectivityManager::class.java)
    private val wifi = Mockito.mock(Network::class.java)
    private val ethernet = Mockito.mock(Network::class.java)
    private val target = ReceiverTarget("fe80::1234", 35191)
    private val localAddress = InetAddress.getByName("fe80::7")

    private fun route(network: Network, name: String, transport: Int = NetworkCapabilities.TRANSPORT_WIFI,
                      flags: Int = 0, host: String = "fe80::7") {
        val capabilities = Mockito.mock(NetworkCapabilities::class.java)
        Mockito.`when`(capabilities.hasTransport(transport)).thenReturn(true)
        Mockito.`when`(manager.getNetworkCapabilities(network)).thenReturn(capabilities)
        val address = Mockito.mock(LinkAddress::class.java)
        Mockito.`when`(address.address).thenReturn(InetAddress.getByName(host))
        Mockito.`when`(address.flags).thenReturn(flags)
        val properties = Mockito.mock(LinkProperties::class.java)
        Mockito.`when`(properties.interfaceName).thenReturn(name)
        Mockito.`when`(properties.linkAddresses).thenReturn(listOf(address))
        Mockito.`when`(manager.getLinkProperties(network)).thenReturn(properties)
    }

    private fun localInterface(name: String, index: Int): NetworkInterface {
        val current = Mockito.mock(NetworkInterface::class.java)
        Mockito.`when`(current.name).thenReturn(name)
        Mockito.`when`(current.index).thenReturn(index)
        Mockito.`when`(current.isUp).thenReturn(true)
        Mockito.`when`(current.inetAddresses).thenAnswer { Collections.enumeration(listOf(localAddress)) }
        return current
    }

    @Test fun uniqueLanWithoutInternetOrMulticastPinsLocalScopeAndNetwork() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi))
        route(wifi, "vendor-lan")
        val current = localInterface("vendor-lan", 7)
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("vendor-lan") }.thenReturn(current)
            val scoped = target.resolveManualScope(manager)
            assertEquals(wifi, scoped.network)
            assertNull(scoped.selection)
            assertEquals(7, (scoped.socketAddress().address as Inet6Address).scopeId)
            assertArrayEquals(InetAddress.getByName(target.host).address, scoped.socketAddress().address.address)
            assertEquals(target.port, scoped.port)
            assertEquals(ReceiverTarget.InterfaceScope("vendor-lan", 7), scoped.manualScope)
            Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi, ethernet))
            route(ethernet, "other")
            assertSame(scoped, scoped.resolveManualScope(manager))
            assertEquals(7, (scoped.copy(host = "fe80::1234%91").socketAddress().address as Inet6Address).scopeId)
        }
    }

    @Test fun ambiguityListsUsableSenderZonesWithoutGuessingAndRecoversOnRetry() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(ethernet, wifi))
        route(wifi, "wlan0")
        route(ethernet, "eth0", NetworkCapabilities.TRANSPORT_ETHERNET)
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val wlan = localInterface("wlan0", 7)
            val eth = localInterface("eth0", 12)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(wlan)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("eth0") }.thenReturn(eth)
            val error = assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
            assertTrue(error.message.orEmpty().contains("%wlan0"))
            assertTrue(error.message.orEmpty().contains("%eth0"))
            assertTrue(error.message.orEmpty().contains("address field"))
            Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(ethernet))
            assertEquals(12, (target.resolveManualScope(manager).socketAddress().address as Inet6Address).scopeId)
            route(ethernet, "wlan0", NetworkCapabilities.TRANSPORT_ETHERNET)
            Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi, ethernet))
            assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
        }
    }

    @Test fun unusableAndNonLanPathsAreNotAutomaticChoices() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi, ethernet))
        route(ethernet, "cell", NetworkCapabilities.TRANSPORT_CELLULAR)
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val current = localInterface("wlan0", 7)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(current)
            for (flags in listOf(OsConstants.IFA_F_TENTATIVE, OsConstants.IFA_F_DADFAILED)) {
                route(wifi, "wlan0", flags = flags)
                assertTrue(assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
                    .message.orEmpty().contains("IPv4"))
            }
            route(wifi, "wlan0", flags = OsConstants.IFA_F_TENTATIVE or OsConstants.IFA_F_OPTIMISTIC)
            assertEquals(wifi, target.resolveManualScope(manager).network)
            val capabilities = checkNotNull(manager.getNetworkCapabilities(wifi))
            Mockito.`when`(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)).thenReturn(true)
            assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
            route(wifi, "wlan0", host = "2001:db8::7")
            assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
            route(wifi, "wlan0")
            Mockito.`when`(current.inetAddresses).thenAnswer {
                Collections.enumeration(listOf(InetAddress.getByName("fe80::99")))
            }
            assertTrue(assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
                .message.orEmpty().contains("addresses changed"))
            Mockito.`when`(current.isUp).thenReturn(false)
            assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
        }
    }

    @Test fun incompleteOrDeniedMetadataNeverBecomesAnUnambiguousChoice() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi, ethernet))
        route(wifi, "wlan0")
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val wlan = localInterface("wlan0", 7)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(wlan)
            assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
            route(ethernet, "eth0")
            Mockito.`when`(manager.getLinkProperties(ethernet)).thenReturn(null)
            assertThrows(IOException::class.java) { target.resolveManualScope(manager) }
            Mockito.`when`(manager.allNetworks).thenThrow(SecurityException("permission revoked"))
            assertThrows(SecurityException::class.java) { target.resolveManualScope(manager) }
        }
    }

    @Test fun interfaceDisappearanceOrIndexReuseFailsRatherThanReselects() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi))
        route(wifi, "wlan0")
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val current = localInterface("wlan0", 7)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(current)
            val scoped = target.resolveManualScope(manager)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(null)
            assertThrows(IOException::class.java) { scoped.socketAddress() }
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(current)
            Mockito.`when`(current.index).thenReturn(12)
            assertThrows(IOException::class.java) { scoped.socketAddress() }
            Mockito.`when`(current.index).thenReturn(7)
            Mockito.`when`(current.inetAddresses).thenAnswer { Collections.emptyEnumeration<InetAddress>() }
            assertThrows(IOException::class.java) { scoped.socketAddress() }
        }
    }

    @Test fun explicitZonesOtherAddressesAndDiscoveredTargetsDoNotQueryManualNetworks() {
        val endpoint = Discovery.Endpoint(target.host, target.port, wifi, "wlan0", Discovery.AddressFamily.IPV6, 1)
        val discovered = target.copy(network = wifi, selection = ReceiverSelection.Explicit("receiver", endpoint))
        for (original in listOf(discovered) + listOf("fe80::1234%91", "192.0.2.1", "fd12::1",
                "2001:db8::1", "::1", "receiver.example").map { ReceiverTarget(it, target.port) }) {
            assertSame(original, original.resolveManualScope(manager))
        }
        Mockito.verifyNoInteractions(manager)
    }

    @Test fun pinnedManualNetworkLossBeforeControlPreventsConnectAndReleasesWatcher() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi))
        route(wifi, "wlan0")
        val context = Mockito.mock(android.content.Context::class.java)
        Mockito.`when`(context.getSystemService(ConnectivityManager::class.java)).thenReturn(manager)
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val wlan = localInterface("wlan0", 7)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(wlan)
            val scoped = target.resolveManualScope(manager)
            Mockito.mockConstruction(Socket::class.java).use { sockets ->
                ReceiverLink(scoped).use { link ->
                    link.watchCandidateNetworks(context)
                    val callback = org.mockito.ArgumentCaptor.forClass(ConnectivityManager.NetworkCallback::class.java)
                    Mockito.verify(manager).registerNetworkCallback(
                        Mockito.any(android.net.NetworkRequest::class.java), callback.capture())
                    callback.value.onLost(wifi)
                    val method = ReceiverLink::class.java.getDeclaredMethod("connectCandidates", java.lang.Long.TYPE)
                        .apply { isAccessible = true }
                    val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                        method.invoke(link, System.nanoTime() + 5_000_000_000L)
                    }
                    assertTrue(error.cause?.message.orEmpty().contains("no longer available"))
                    sockets.constructed().forEach {
                        Mockito.verify(it, Mockito.never()).connect(Mockito.any(java.net.SocketAddress::class.java), Mockito.anyInt())
                    }
                }
                Mockito.verify(manager).unregisterNetworkCallback(Mockito.any(ConnectivityManager.NetworkCallback::class.java))
            }
        }
    }

    @Test fun scopedManualTargetReachesControlBothMediaReattachmentsAndDiagnostics() {
        Mockito.`when`(manager.allNetworks).thenReturn(arrayOf(wifi))
        route(wifi, "wlan0")
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val wlan = localInterface("wlan0", 7)
            interfaces.`when`<NetworkInterface> { NetworkInterface.getByName("wlan0") }.thenReturn(wlan)
            val scoped = target.resolveManualScope(manager)
            val destinations = mutableListOf<InetSocketAddress>()
            val stop = IOException("captured destination")
            Mockito.mockConstruction(Socket::class.java) { socket, _ ->
                Mockito.`when`(socket.localPort).thenReturn(-1)
                Mockito.doAnswer { invocation ->
                    destinations.add(invocation.getArgument(0))
                    throw stop
                }.`when`(socket).connect(Mockito.any(java.net.SocketAddress::class.java), Mockito.anyInt())
            }.use {
                ReceiverLink(scoped).use { link ->
                    ReceiverLink::class.java.getDeclaredField("networkManager").apply { isAccessible = true }.set(link, manager)
                    val fence = ReceiverLink::class.java.getDeclaredField("candidateAttemptFence")
                        .apply { isAccessible = true }.get(link) as CandidateAttemptFence
                    fence.networkAvailable(wifi)
                    val method = ReceiverLink::class.java.getDeclaredMethod("connectCandidates", java.lang.Long.TYPE)
                        .apply { isAccessible = true }
                    val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                        method.invoke(link, System.nanoTime() + 5_000_000_000L)
                    }
                    assertSame(stop, error.cause)
                }
                for (track in listOf(1, 2)) SenderV4Lane(scoped.copy(host = scoped.host), 77, track, "a".repeat(64)).use { lane ->
                    repeat(2) { assertSame(stop, assertThrows(IOException::class.java) { lane.attach() }) }
                }
                val registry = DiagnosticArmRegistry(DiagnosticRecorder().apply { grantConsent() })
                registry.start("collector", setOf("session"), setOf("audio.timing"), 10_000, 100)
                val claim = checkNotNull(registry.claim(77))
                val timer = Executors.newSingleThreadScheduledExecutor()
                val client = DiagnosticProxyClient(scoped, registry, claim, timer)
                try {
                    assertThrows(IOException::class.java) {
                        client.start(DiagnosticProxyNegotiation.Accepted("a".repeat(64), "capture", "clock"),
                            System.nanoTime() + 5_000_000_000L) { registry.remainingMs(claim) }
                    }
                } finally {
                    client.cancel("test_done")
                    timer.shutdownNow()
                    registry.revoke()
                }
            }
            assertEquals(6, destinations.size)
            destinations.forEach {
                assertEquals(7, (it.address as Inet6Address).scopeId)
                assertArrayEquals(InetAddress.getByName(target.host).address, it.address.address)
                assertEquals(target.port, it.port)
            }
            Mockito.verify(wifi, Mockito.times(6)).bindSocket(Mockito.any(Socket::class.java))
        }
    }
}
