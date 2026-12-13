package dev.screencopy.sender

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.screencopy.receiver.net.ReceiverServer
import org.screencopy.receiver.protocol.DiagnosticDiscovery
import android.net.Network
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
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

    @Test fun legacyAndValidEndpointRetainCastingIdentityWithoutTrustingTheHint() {
        assertNull(decode(advertisement()).diagnostic)
        val receiver = decode(advertisement(""","diagnostic":{"version":1,"port":43210,"access":"lan"}"""))
        assertEquals(43210, receiver.diagnostic?.port)
        assertEquals(27183, receiver.endpoints.single().port)
        assertEquals("192.168.1.3", receiver.endpoints.single().host)
    }

    @Test fun malformedTypedValuesRangesMissingFieldsAndDuplicateKeysAreRejected() {
        for (envelope in listOf(
            "null", "true", "[]", "\"diagnostic\"", "{}",
            """{"version":1}""", """{"port":1234}""",
            """{"version":"1","port":1234}""", """{"version":true,"port":1234}""",
            """{"version":1.0,"port":1234}""", """{"version":0,"port":1234}""",
            """{"version":-1,"port":1234}""", """{"version":1,"port":"1234"}""",
            """{"version":1,"port":true}""", """{"version":1,"port":1234.0}""",
            """{"version":1,"port":0}""", """{"version":1,"port":65536}""",
            """{"version":1,"port":1234,"port":5678}""",
            """{"version":1,"version":2,"port":1234}""",
            """{"version":1,"port":1234}""",
            """{"version":1,"port":1234,"access":"tls"}""",
            """{"version":1,"port":1234,"access":null}""",
            """{"version":1,"port":1234,"access":"lan","access":"lan"}"""
        )) rejects(advertisement(""","diagnostic":$envelope"""))
        rejects(advertisement(""","diagnostic":{"version":1,"port":1234},"diagnostic":{"version":1,"port":5678}"""))
    }

    @Test fun futureRevisionIsIgnoredOnlyWhenEnvelopeIsWellTypedAndPortValid() {
        assertNull(decode(advertisement(""","diagnostic":{"version":2,"port":1234,"future":true}""")).diagnostic)
        rejects(advertisement(""","diagnostic":{"version":2,"port":"1234"}"""))
        rejects(advertisement(""","diagnostic":{"version":2,"port":65536}"""))
    }

    @Test fun maximumAndMinimumPortsAreAcceptedButOriginalPacketBudgetRemains1024Bytes() {
        for (port in listOf(1, 65535))
            assertEquals(port, decode(advertisement(""","diagnostic":{"version":1,"port":$port,"access":"lan"}""")).diagnostic?.port)
        val normal = advertisement(""","diagnostic":{"version":1,"port":1234,"access":"lan"}""")
        val atLimit = normal + " ".repeat(1024 - normal.toByteArray().size)
        assertEquals(1234, decode(atLimit).diagnostic?.port)
        rejects("$atLimit ")
    }

    @Test fun receiverNeverAdvertisesStandaloneDiagnosticEndpoint() {
        val called = AtomicInteger()
        ReceiverServer.forProtocolTests("Receiver", protocolVersionForTests = 4, diagnosticDiscovery = {
            called.incrementAndGet()
            DiagnosticDiscovery(43210)
        }).use { server ->
            server.start()
            assertFalse(JSONObject(String(server.advertisement())).has("diagnostic"))
            assertTrue(server.advertisement().size <= 1024)
            server.close()
            assertFalse(JSONObject(String(server.advertisement())).has("diagnostic"))
            assertEquals(0, called.get())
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

    @Test fun multicastAdvertisementDoesNotExposeDiagnosticEndpoint() {
        ReceiverServer.forProtocolTests("Receiver", diagnosticDiscovery = { DiagnosticDiscovery(43210) }).use { server ->
            server.start()
            assertFalse(JSONObject(String(server.advertisement())).has("diagnostic"))
        }
    }
}
