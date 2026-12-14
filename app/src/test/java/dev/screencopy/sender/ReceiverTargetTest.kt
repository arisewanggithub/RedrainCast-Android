package dev.screencopy.sender

import android.net.Network
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

class ReceiverTargetTest {
    private val firstNetwork = Mockito.mock(Network::class.java)
    private val secondNetwork = Mockito.mock(Network::class.java)
    private val identity = "0123456789abcdef0123456789abcdef"

    @Test fun discoveredLinkLocalUsesLocalIngressScopeRatherThanReceiverScope() {
        val host = "fe80::1234"
        val bytes = InetAddress.getByName(host).address
        val source = Inet6Address.getByAddress(null, bytes, 91)
        val json = """{"protocol":"screencopy","version":4,"name":"Receiver","port":35191,"state":"available","instanceId":"$identity","addresses":["$host"]}"""
        val (receiver, endpoint) = Discovery.decode(json.toByteArray(), source, firstNetwork, "wlan0", 10)
        assertFalse(endpoint.host.contains('%'))
        val target = receiver.target(endpoint)

        withInterfaces("wlan0" to 7, "eth0" to 12) {
            val destination = target.socketAddress()
            assertArrayEquals(bytes, destination.address.address)
            assertEquals(7, (destination.address as Inet6Address).scopeId)
            assertEquals(35191, destination.port)
            assertEquals(firstNetwork, target.network)

            val other = Discovery.Endpoint(endpoint.host, endpoint.port, secondNetwork, "eth0",
                Discovery.AddressFamily.IPV6, 10)
            val both = receiver.copy(endpoints = listOf(endpoint, other))
            val candidates = both.orderedEndpoints().map(both::target)
            assertEquals(listOf(12, 7), candidates.map { (it.socketAddress().address as Inet6Address).scopeId })
        }
    }

    @Test fun mediaPeerSnapshotRetainsIngressScopeOnEveryAttachment() {
        val target = target("fe80::1234")
        withInterfaces("wlan0" to 7) {
            val connectedHost = checkNotNull(target.socketAddress().address.hostAddress)
            val mediaTarget = target.copy(host = connectedHost)
            repeat(2) {
                assertEquals(7, (mediaTarget.socketAddress().address as Inet6Address).scopeId)
            }
            assertEquals(7, (target.copy(host = "fe80::1234%91").socketAddress().address as Inet6Address).scopeId)
        }
    }

    @Test fun unavailableIngressFailsWithoutGuessingAnotherScope() {
        val target = target("fe80::1234")
        Mockito.mockStatic(NetworkInterface::class.java).use {
            assertThrows(IOException::class.java) { target.socketAddress() }
        }
        withInterfaces("wlan0" to 0) {
            assertThrows(IOException::class.java) { target.socketAddress() }
        }
        withInterfaces("wlan0" to 7) {
            assertThrows(IOException::class.java) { target.copy(network = secondNetwork).socketAddress() }
        }
    }

    @Test fun ipv4AndOtherIpv6DoNotLookUpOrAcquireScope() {
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            for (host in listOf("192.0.2.1", "fd12::1", "2001:db8::1", "::1")) {
                val destination = target(host).socketAddress()
                assertEquals(InetSocketAddress(host, 35191), destination)
                (destination.address as? Inet6Address)?.let { assertEquals(0, it.scopeId) }
            }
            interfaces.verifyNoInteractions()
        }
    }

    @Test fun manualLinkLocalRequiresScopeButPreservesExplicitZone() {
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            val error = assertThrows(IOException::class.java) { ReceiverTarget("fe80::1234", 35191).socketAddress() }
            org.junit.Assert.assertTrue(error.message.orEmpty().contains("sender interface"))
            val destination = ReceiverTarget("fe80::1234%91", 35191).socketAddress()
            assertEquals(91, (destination.address as Inet6Address).scopeId)
            interfaces.verifyNoInteractions()
        }
    }

    private fun target(host: String): ReceiverTarget {
        val endpoint = Discovery.Endpoint(host, 35191, firstNetwork, "wlan0",
            if (':' in host) Discovery.AddressFamily.IPV6 else Discovery.AddressFamily.IPV4, 10)
        return Discovery.ReceiverGroup(identity, "Receiver", "available", null, null, listOf(endpoint))
            .target(endpoint)
    }

    private fun withInterfaces(vararg indices: Pair<String, Int>, action: () -> Unit) {
        Mockito.mockStatic(NetworkInterface::class.java).use { interfaces ->
            indices.forEach { (name, index) ->
                val networkInterface = Mockito.mock(NetworkInterface::class.java)
                Mockito.`when`(networkInterface.index).thenReturn(index)
                interfaces.`when`<NetworkInterface> { NetworkInterface.getByName(name) }.thenReturn(networkInterface)
            }
            action()
        }
    }
}
