package dev.screencopy.sender

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.net.ReceiverServer
import android.net.Network
import java.net.InetAddress
import org.mockito.Mockito

class DiagnosticDiscoveryTest {
    private val source = InetAddress.getByName("192.168.1.3")
    private val network = Mockito.mock(Network::class.java)
    private fun advertisement(extra: String = "") =
        """{"protocol":"screencopy","version":4,"name":"Receiver","port":27183,"state":"available","instanceId":"0123456789abcdef0123456789abcdef","addresses":["192.168.1.3"]$extra}"""
    private fun decode(value: String) =
        Discovery.decode(value.toByteArray(), source, network, "wlan0", 1).first
    private fun rejects(value: String) {
        try { decode(value); fail("Invalid diagnostic advertisement accepted") }
        catch (_: IllegalArgumentException) {}
        catch (_: java.io.IOException) {}
    }

    @Test fun obsoleteDiagnosticFieldDoesNotChangeObservedCastingEndpoint() {
        val receiver = decode(advertisement(""","diagnostic":{"version":1,"port":43210,"access":"lan"}"""))
        assertEquals(decode(advertisement()), receiver)
        assertEquals(27183, receiver.endpoints.single().port)
        assertEquals("192.168.1.3", receiver.endpoints.single().host)
    }

    @Test fun maximumAndMinimumPortsAreAcceptedButOriginalPacketBudgetRemains1024Bytes() {
        for (port in listOf(1, 65535))
            assertEquals(port, decode(advertisement().replace("27183", port.toString())).endpoints.single().port)
        val normal = advertisement()
        val atLimit = normal + " ".repeat(1024 - normal.toByteArray().size)
        assertEquals(27183, decode(atLimit).endpoints.single().port)
        rejects("$atLimit ")
    }

    @Test fun receiverNeverAdvertisesStandaloneDiagnosticEndpoint() {
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4).use { server ->
            server.start()
            assertFalse(JSONObject(String(server.advertisement())).has("diagnostic"))
            assertTrue(server.advertisement().size <= 1024)
            server.close()
            assertFalse(JSONObject(String(server.advertisement())).has("diagnostic"))
        }
    }

    @Test fun v3DiscoveryIsRejected() {
        assertThrows(java.io.IOException::class.java) {
            decode(advertisement().replace("\"version\":4", "\"version\":3"))
        }
    }

    @Test fun observedIpv6SourceMatchesEquivalentAdvertisedLiteralByAddressBytes() {
        val source = InetAddress.getByName("2001:0db8:0:0:0:0:0:1")
        val json = advertisement().replace("192.168.1.3", "2001:db8::1")
        val receiver = Discovery.decode(json.toByteArray(), source, network, "wlan0", 1).first

        assertEquals(Discovery.AddressFamily.IPV6, receiver.endpoints.single().family)
        assertTrue(receiver.endpoints.single().host.contains(":"))
    }

}
