package dev.redrain.cast

import android.net.Network
import dev.screencopy.sender.Discovery
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.net.InetAddress

class SelfReceiversTest {
    private val network = Mockito.mock(Network::class.java)

    @Test fun currentAndRetiredSelfAreHiddenButAnotherLocalAppIsNot() {
        val identity = "a".repeat(32)
        val self = SelfReceivers(identity)
        self.remember(listOf("192.0.2.7"), 50100)
        self.remember(listOf("192.0.2.7"), 50200)
        val receivers = listOf(
            group("Self", identity, endpoint("192.0.2.7", 50200)),
            group("Retired", "c".repeat(32), endpoint("192.0.2.7", 50100)),
            group("Own new address", identity.uppercase(), endpoint("192.0.2.8", 50300)),
            group("Other instance", "b".repeat(32), endpoint("192.0.2.7", 50400)))
        assertEquals(listOf(receivers.last()), self.visible(receivers))
        assertTrue(self.contains(dev.screencopy.sender.ReceiverTarget("localhost", 50100)))
        assertTrue(self.contains(dev.screencopy.sender.ReceiverTarget("127.0.0.1", 50200)))
    }

    @Test fun discoveryRequiresStableIdentityAndObservedSourceInAddressList() {
        val identity = "a".repeat(32)
        fun advertisement(id: String, addresses: String = """["192.0.2.1"]""") =
            """{"protocol":"screencopy","version":4,"name":"Receiver","port":50100,"state":"available","instanceId":"$id","addresses":$addresses}"""
                .toByteArray()
        val decoded = Discovery.decode(advertisement(identity), InetAddress.getByName("192.0.2.1"),
            network, "wlan0", 1)
        assertEquals(identity, decoded.first.instanceId)
        assertThrows(java.io.IOException::class.java) {
            Discovery.decode(advertisement("invalid"), InetAddress.getByName("192.0.2.1"), network, "wlan0", 1)
        }
        assertThrows(java.io.IOException::class.java) {
            Discovery.decode(advertisement(identity, """["192.0.2.2"]"""),
                InetAddress.getByName("192.0.2.1"), network, "wlan0", 1)
        }
    }

    private fun endpoint(host: String, port: Int) = Discovery.Endpoint(host, port, network,
        "wlan0", Discovery.AddressFamily.IPV4, 1)

    private fun group(name: String, id: String, vararg endpoints: Discovery.Endpoint) =
        Discovery.ReceiverGroup(id, name, "available", null, null, endpoints.toList())
}
