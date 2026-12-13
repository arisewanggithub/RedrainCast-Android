package dev.screencopy.sender

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class DiscoverySocketTest {
    @Test fun ipv4DatagramIncludesActualIngress() = verifyIngress("127.0.0.1")

    @Test fun ipv6DatagramIncludesActualIngress() = verifyIngress("::1")

    private fun verifyIngress(host: String) {
        val source = InetAddress.getByName(host)
        val expectedInterface = NetworkInterface.getByInetAddress(source)
        assertNotNull(expectedInterface)
        MulticastSocket(null).use { socket ->
            socket.bind(InetSocketAddress(0))
            val ingress = DiscoverySocket.open(socket)
            try {
                val payload = "discovery".toByteArray()
                DatagramSocket().use { sender ->
                    sender.send(DatagramPacket(payload, payload.size, source, socket.localPort))
                }
                val received = ingress.receive()
                assertNotNull(received)
                assertArrayEquals(payload, received!!.bytes)
                assertEquals(source, received.source)
                assertEquals(expectedInterface.index, received.interfaceIndex)
                val family = if (host.contains(':')) Discovery.AddressFamily.IPV6
                    else Discovery.AddressFamily.IPV4
                assertThrows(IOException::class.java) {
                    admitDiscoveryPacket(Any(), received, expectedInterface.index + 1, family,
                        { true }, { it }, {})
                }
                assertNotNull(admitDiscoveryPacket(Any(), received, expectedInterface.index, family,
                    { true }, { it }, {}))
            } finally {
                ingress.close()
            }
        }
    }
}
