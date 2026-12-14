package dev.screencopy.sender

import android.net.Network
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.screencopy.receiver.protocol.DiagnosticDiscovery
import org.screencopy.receiver.protocol.ReceiveCapabilities
import java.io.IOException
import java.net.InetAddress

class ReceiverDirectoryTest {
    private val firstNetwork = Mockito.mock(Network::class.java)
    private val secondNetwork = Mockito.mock(Network::class.java)
    private val identity = "0123456789abcdef0123456789abcdef"

    @Test fun updatedPortReplacesEndpointForSameInstanceAddressAndNetwork() {
        val directory = ReceiverDirectory()
        directory.update(group(endpoint("192.168.1.108", 35191, firstNetwork, 10)),
            endpoint("192.168.1.108", 35191, firstNetwork, 10))
        directory.update(group(endpoint("192.168.1.108", 32825, firstNetwork, 20)),
            endpoint("192.168.1.108", 32825, firstNetwork, 20))

        val receivers = directory.snapshot(20)
        assertEquals(1, receivers.size)
        assertEquals(1, receivers.single().endpoints.size)
        assertEquals(32825, receivers.single().endpoints.single().port)
    }

    @Test fun sameInstanceAcrossHostsAndNetworksIsOneGroupWithEndpoints() {
        val directory = ReceiverDirectory()
        val first = endpoint("192.168.1.108", 35191, firstNetwork, 10)
        val second = endpoint("192.168.1.109", 35191, secondNetwork, 20)
        directory.update(group(first), first)
        directory.update(group(second), second)

        val receivers = directory.snapshot(20)
        assertEquals(1, receivers.size)
        assertEquals(setOf("192.168.1.108", "192.168.1.109"),
            receivers.single().endpoints.map { it.host }.toSet())
    }

    @Test fun rejectedEndpointAtCapacityDoesNotChangeGroupAndExistingEndpointCanRefresh() {
        val directory = ReceiverDirectory()
        val endpoints = (1..16).map { endpoint("192.168.1.$it", 35191, firstNetwork, 10) }
        val original = group(endpoints.first()).copy(
            receiveCapabilities = ReceiveCapabilities(true, true),
            diagnostic = DiagnosticDiscovery(43210))
        endpoints.forEach { directory.update(original, it) }
        val before = directory.snapshot(10).single()
        val rejected = endpoint("192.168.1.17", 35192, firstNetwork, 20)
        val changed = original.copy(name = "Other receiver", state = "busy",
            receiveCapabilities = ReceiveCapabilities(false, false),
            diagnostic = DiagnosticDiscovery(43211))

        assertThrows(IOException::class.java) { directory.update(changed, rejected) }
        val after = directory.snapshot(20).single()
        assertEquals(before, after)
        assertEquals(before.endpoints.map { it.seenAtNs }, after.endpoints.map { it.seenAtNs })

        val refreshed = endpoint(endpoints.first().host, 32825, firstNetwork, 30)
        directory.update(changed, refreshed)
        val updated = directory.snapshot(30).single()
        assertEquals(changed.copy(endpoints = endpoints.toMutableList().apply { this[0] = refreshed }), updated)
        assertEquals(30L, updated.endpoints.first().seenAtNs)
    }

    @Test fun endpointEqualityIncludesPortNetworkAndInterface() {
        val original = endpoint("192.168.1.108", 35191, firstNetwork, 10)
        assertEquals(original, endpoint("192.168.1.108", 35191, firstNetwork, 20))
        assertTrue(original != endpoint("192.168.1.108", 32825, firstNetwork, 10))
        assertTrue(original != endpoint("192.168.1.108", 35191, secondNetwork, 10))
        assertTrue(original != Discovery.Endpoint("192.168.1.108", 35191, firstNetwork, "eth0",
            Discovery.AddressFamily.IPV4, 10))
    }

    @Test fun receiverTargetsCaptureAutoGuidAndExactEndpoint() {
        val original = endpoint("192.168.1.108", 35191, firstNetwork, 10)
        val receiver = group(original)

        val automatic = receiver.target()
        assertEquals(identity, automatic.instanceId)
        assertTrue(automatic.selection is ReceiverSelection.Auto)

        val explicit = receiver.target(original)
        assertEquals(identity, explicit.instanceId)
        assertEquals(original.host, explicit.host)
        assertEquals(original.port, explicit.port)
        assertEquals(firstNetwork, explicit.network)
        assertTrue(explicit.selection is ReceiverSelection.Explicit)
        assertThrows(IllegalArgumentException::class.java) {
            receiver.target(endpoint(original.host, original.port + 1, firstNetwork, 20))
        }
    }

    @Test fun automaticEndpointOrderingKeepsIpv4HostAndInterfaceTieBreaks() {
        val endpoints = listOf(
            Discovery.Endpoint("fd12::1", 35191, firstNetwork, "wlan0", Discovery.AddressFamily.IPV6, 10),
            Discovery.Endpoint("192.168.1.2", 35191, firstNetwork, "wlan0", Discovery.AddressFamily.IPV4, 10),
            Discovery.Endpoint("192.168.1.1", 35191, firstNetwork, "wlan0", Discovery.AddressFamily.IPV4, 10),
            Discovery.Endpoint("192.168.1.1", 35191, secondNetwork, "eth0", Discovery.AddressFamily.IPV4, 10)
        )
        val receiver = group(endpoints.first()).copy(endpoints = endpoints)

        assertEquals(listOf("192.168.1.1@eth0", "192.168.1.1@wlan0", "192.168.1.2@wlan0", "fd12::1@wlan0"),
            receiver.orderedEndpoints().map { "${it.host}@${it.interfaceName}" })
        val automatic = receiver.autoTarget()
        assertEquals("192.168.1.1", automatic.host)
        assertEquals(ReceiverSelection.Auto(identity), automatic.selection)
    }

    @Test fun expiryAndNetworkLossRetireOnlyAffectedEndpoints() {
        val directory = ReceiverDirectory()
        val first = endpoint("192.168.1.108", 35191, firstNetwork, 10)
        val second = endpoint("192.168.1.109", 35191, secondNetwork, 20)
        directory.update(group(first), first)
        directory.update(group(second), second)

        directory.networkLost(firstNetwork)
        assertEquals(listOf(second), directory.snapshot(20).single().endpoints)
        assertTrue(directory.snapshot(20 + ReceiverDirectory.ENDPOINT_TTL_NS + 1).isEmpty())
    }

    @Test fun ingressIndexSelectsTheCorrectWorkerForBothFamilies() {
        for ((host, family) in listOf(
            "192.168.1.108" to Discovery.AddressFamily.IPV4,
            "fd12::108" to Discovery.AddressFamily.IPV6,
            "fe80::108" to Discovery.AddressFamily.IPV6
        )) {
            val directory = ReceiverDirectory()
            val packet = packet(host, 4)
            fun admit(index: Int, network: Network, interfaceName: String) =
                admitDiscoveryPacket(Any(), packet, index, family, { true },
                    { Discovery.decode(it.bytes, it.source, network, interfaceName, 10) },
                    { directory.update(it.first, it.second) })

            assertThrows(IOException::class.java) { admit(5, secondNetwork, "eth0") }
            assertTrue(directory.snapshot(10).isEmpty())
            admit(4, firstNetwork, "wlan0")
            val endpoint = directory.snapshot(10).single().endpoints.single()
            assertEquals(firstNetwork, endpoint.network)
            assertEquals("wlan0", endpoint.interfaceName)
            assertEquals(family, endpoint.family)
        }
    }

    @Test fun retiredWorkerCannotAdmitPacketAlreadyBeingDecoded() {
        val directory = ReceiverDirectory()
        val packet = packet("192.168.1.108", 4)
        var active = true
        val result = admitDiscoveryPacket(Any(), packet, 4, Discovery.AddressFamily.IPV4,
            { active },
            {
                Discovery.decode(it.bytes, it.source, firstNetwork, "wlan0", 10).also {
                    active = false
                }
            },
            { directory.update(it.first, it.second) })
        assertEquals(null, result)
        assertTrue(directory.snapshot(10).isEmpty())
    }

    @Test fun sharedInterfaceIsAmbiguousUntilOneNetworkRetires() {
        assertEquals(setOf("wlan0"), ambiguousDiscoveryInterfaces(listOf("wlan0", "wlan0", "eth0")))
        assertTrue(ambiguousDiscoveryInterfaces(listOf("wlan0", "eth0")).isEmpty())
    }

    private fun packet(host: String, ingress: Int): DiscoverySocket.Packet {
        val json = """{"protocol":"screencopy","version":4,"name":"Receiver","port":27183,"state":"available","instanceId":"$identity","addresses":["$host"]}"""
        return DiscoverySocket.Packet(json.toByteArray(), InetAddress.getByName(host), ingress)
    }

    private fun endpoint(host: String, port: Int, network: Network, seen: Long) =
        Discovery.Endpoint(host, port, network, if (network === firstNetwork) "wlan0" else "eth0",
            Discovery.AddressFamily.IPV4, seen)

    private fun group(endpoint: Discovery.Endpoint) = Discovery.ReceiverGroup(
        identity, "Projector", "available", null, null, listOf(endpoint))
}
