package dev.redrain.cast.diagnostics

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.redrain.cast.BuildConfig
import dev.redrain.cast.LocalNetworkPermission
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manual two-idle-phone, synthetic-byte validation. No cast, diagnostic HELLO, offer or collection.
 * Both roles require explicit test consent and one matching interface/address; never a default route.
 */
@RunWith(AndroidJUnit4::class)
class LiveNativeNetworkInstrumentedTest {
    @Test(timeout = 90_000)
    fun permittedNetworkDescriptorsAndPacketMetadata() {
        val config = Configuration.read(InstrumentationRegistry.getArguments())
        check(BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 31) { "Requires debug target and API 31+" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(LocalNetworkPermission.granted(context)) { "Grant OS local-network permission manually first" }
        check(LiveSummaryRuntime.consentSnapshot() == null) { "Production collection must be inactive" }
        val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        val observed = manager.allNetworks
        check(observed.size <= 64) { "Ambiguous network observations" }
        val chosen = observed.filter { network ->
            val link = manager.getLinkProperties(network)
            val caps = manager.getNetworkCapabilities(network)
            link?.interfaceName == config.interfaceName &&
                link.linkAddresses.any { liveIpv4(it.address) == config.local } &&
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.singleOrNull() ?: error("No unique explicitly selected non-VPN network")
        val link = requireNotNull(manager.getLinkProperties(chosen))
        check(link.linkAddresses.any {
            liveIpv4(it.address) == config.local && it.prefixLength in 1..30 &&
                config.prefix >= it.prefixLength &&
                config.base and mask(it.prefixLength) == config.local and mask(it.prefixLength)
        }) { "Permitted CIDR must fit the actual directly attached prefix" }

        val allowed = AtomicBoolean(true)
        val consent = LiveSummaryConsent { }
        val epoch = consent.grant("Synthetic native test peer only; no collection",
            "In-memory synthetic bytes only; instrumentation status is retained by the operator",
            acknowledgedDelegation = true, acknowledgedRisk = true)
        val (networks, events) = ready(LiveAndroidNetwork.android(context,
            LiveNetworkPolicy { allowed.get() && it == chosen.networkHandle }))
        try {
            ready(events.start())
            val network = ready(networks.refresh()).single()
            check(network.assignment.identity == config.interfaceName &&
                network.assignment.index == config.interfaceIndex &&
                network.assignment.address == config.local &&
                network.platformBinding() != null) { "Actual assignment does not match explicit selection" }
            val current = { consent.allowed(epoch) && LocalNetworkPermission.granted(context) &&
                network.current(System.nanoTime()) }
            val denyAndCheck: (LiveNativeDuplex) -> Unit = { duplex ->
                allowed.set(false)
                assertTrue(ready(networks.refresh()).isEmpty())
                assertFalse(network.current(System.nanoTime()))
                assertThrows(InterruptedIOException::class.java) {
                    duplex.read(ByteArray(1), 0, 1, deadline(), { true })
                }
                assertEquals(LiveUnavailableReason.RETIRED, unavailable(LiveUdpRuntime.open(
                    network, 0, deadlineNs = deadline())))
                assertEquals(LiveUnavailableReason.RETIRED, unavailable(LiveNativeIo.bindListener(
                    this, network, LiveListenerRole.SENDER_COLLECTOR, 0, 2, deadline(),
                    { true }, Long.MAX_VALUE)))
                allowed.set(true)
                val replacement = ready(networks.refresh()).single()
                assertNotSame(network, replacement)
                assertEquals(network.assignment, replacement.assignment)
                assertFalse(network.current(System.nanoTime()))
                consent.revoke()
                assertFalse(consent.allowed(epoch))
                assertEquals(LiveUnavailableReason.RETIRED, unavailable(LiveNativeIo.bindListener(
                    this, replacement, LiveListenerRole.SENDER_COLLECTOR, 0, 3, deadline(),
                    { consent.allowed(epoch) }, Long.MAX_VALUE)))
            }
            if (config.server) server(config, networks, network, current, denyAndCheck)
            else client(config, networks, network, current, denyAndCheck)
        } finally {
            consent.revoke()
            events.close()
        }
        status("LIVE_NATIVE_PASS role=${if (config.server) "server" else "client"} nonce=${config.nonce}")
    }

    private fun server(config: Configuration, networks: LiveAndroidNetwork, network: LiveNetworkLease,
                       current: () -> Boolean, denyAndCheck: (LiveNativeDuplex) -> Unit) {
        val owner = Any()
        val bound = ready(LiveNativeIo.bindListener(owner, network, LiveListenerRole.SENDER_COLLECTOR,
            config.port, 1, deadline(), current, Long.MAX_VALUE))
        try {
            val snapshot = requireNotNull(bound.ready.productionSnapshot(System.nanoTime()))
            assertEquals(config.local, snapshot.localAddress)
            assertEquals(config.port, snapshot.port)
            assertEquals(config.interfaceIndex, snapshot.interfaceIndex)
            assertNotNull(bound.ready.claimConsumer(owner, System.nanoTime()))
            assertNull(bound.ready.claimConsumer(Any(), System.nanoTime()))
            exclusive(network, OsConstants.SOCK_STREAM, config.port)
            ServerSocketChannel.open().use { unproven ->
                unproven.bind(InetSocketAddress(liveInet4(config.local), 0))
                assertEquals(LiveUnavailableReason.LISTENER_NETWORK_ASSOCIATION_UNPROVEN,
                    unavailable(LiveUdpRuntime.verifyListener(unproven, network,
                        LiveListenerRole.SENDER_COLLECTOR, 1)))
            }
            val udp = ready(LiveGlobalUdpBinding.open(27186, deadline()))
            try {
                exclusive(network, OsConstants.SOCK_DGRAM, 27186)
                status("LIVE_NATIVE_READY role=server nonce=${config.nonce}")
                readable(udp.channel, deadline(30_000))
                check(current())
                val (responder, datagram) = requireNotNull(udp.receive(networks)) {
                    "Actual recvmsg did not produce permitted interface/destination metadata"
                }
                assertEquals(config.peer, datagram.sourceAddress)
                assertEquals(network.assignment, datagram.receiving)
                assertTrue(datagram.verifiedUnicastEndpoints)
                assertFalse(datagram.truncated)
                assertArrayEquals(config.wire("udp"), datagram.bytes)
                check(current())
                assertTrue(responder.send(config.wire("udp-ack"), config.peer, datagram.sourcePort))
                val accepted = requireNotNull(bound.listener.accept(deadline(), current))
                accepted.use { duplex ->
                    assertSame(bound.listener.identity, duplex.listenerIdentity)
                    assertEquals(config.local, duplex.localAddress)
                    assertEquals(config.port, duplex.localPort)
                    assertEquals(config.peer, duplex.remoteAddress)
                    duplex.write(config.wire("server"), deadline(), current)
                    read(duplex, config.wire("client"), current)
                    duplex.write(config.wire("send-oversize"), deadline(), current)
                    readable(udp.channel, deadline())
                    check(current())
                    val oversized = requireNotNull(udp.receive(networks)).second
                    assertEquals(config.peer, oversized.sourceAddress)
                    assertEquals(datagram.sourcePort, oversized.sourcePort)
                    assertEquals(network.assignment, oversized.receiving)
                    assertTrue(oversized.truncated)
                    assertEquals(257, oversized.bytes.size)
                    assertArrayEquals(config.wire("oversize"),
                        oversized.bytes.copyOf(config.wire("oversize").size))
                    assertFalse(oversized.bounded(true))
                    assertNull(LiveUdpCodec.parseRequest(27186, oversized))
                    duplex.write(config.wire("done"), deadline(), current)
                    denyAndCheck(duplex)
                    assertNull(bound.ready.productionSnapshot(System.nanoTime()))
                }
                udp.cancel()
                assertFalse(udp.current())
            } finally { udp.close() }
        } finally {
            bound.ready.retire()
            bound.listener.close()
            assertFalse(bound.listener.isOpen())
            assertNull(bound.ready.productionSnapshot(System.nanoTime()))
        }
    }

    private fun client(config: Configuration, networks: LiveAndroidNetwork, network: LiveNetworkLease,
                       current: () -> Boolean, denyAndCheck: (LiveNativeDuplex) -> Unit) {
        val selection = ready(networks.captureSelection(network.handle.id))
        val duplex = ready(LiveNativeIo.connect(selection, config.peer, config.port, deadline(), current))
        duplex.use {
            assertEquals(config.local, duplex.localAddress)
            assertEquals(config.peer, duplex.remoteAddress)
            assertEquals(config.port, duplex.remotePort)
            val udp = ready(LiveUdpRuntime.open(network, 0, config.peer to 27186, deadline()))
            try {
                val local = udp.channel.localAddress as InetSocketAddress
                assertEquals(config.local, liveIpv4(local.address))
                exclusive(network, OsConstants.SOCK_DGRAM, local.port)
                check(current())
                assertTrue(udp.send(config.wire("udp"), config.peer, 27186))
                readable(udp.channel, deadline())
                check(current())
                val reply = requireNotNull(udp.receive())
                assertEquals(config.peer, reply.sourceAddress)
                assertEquals(27186, reply.sourcePort)
                assertArrayEquals(config.wire("udp-ack"), reply.bytes)
                read(duplex, config.wire("server"), current)
                duplex.write(config.wire("client"), deadline(), current)
                read(duplex, config.wire("send-oversize"), current)
                val oversized = ByteArray(512) { 0x20 }
                config.wire("oversize").copyInto(oversized)
                assertFalse(udp.send(oversized, config.peer, 27186))
                // Deliberate bounded malformed datagram: test the real recvmsg truncation path,
                // not an injected Datagram, fake readiness probe, or live discovery request.
                check(current())
                assertEquals(512, udp.channel.write(java.nio.ByteBuffer.wrap(oversized)))
                read(duplex, config.wire("done"), current)
                denyAndCheck(duplex)
                assertFalse(udp.send(config.wire("must-not-send"), config.peer, 27186))
                udp.cancel()
                assertFalse(udp.active())
            } finally { udp.close() }
        }
        assertFalse(duplex.isOpen())
    }

    private fun exclusive(network: LiveNetworkLease, kind: Int, port: Int) {
        for (address in listOf(0L, network.assignment.address))
            for (reuse in listOf(0, 1))
                for (routeBound in listOf(false, true)) {
                    val fd = Os.socket(OsConstants.AF_INET, kind, 0)
                    try {
                        Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, OsConstants.SO_REUSEADDR, reuse)
                        Os.setsockoptInt(fd, OsConstants.SOL_SOCKET, 15, reuse)
                        if (routeBound) requireNotNull(network.platformBinding()).bindDescriptor(fd, System.nanoTime())
                        val addressBytes = if (address == 0L) ByteArray(4) else liveInet4(address).address
                        try {
                            Os.bind(fd, java.net.InetAddress.getByAddress(addressBytes), port)
                            fail("Competing bind succeeded: exclusive binding is not proven")
                        } catch (error: ErrnoException) {
                            assertEquals("Only EADDRINUSE proves this collision", OsConstants.EADDRINUSE, error.errno)
                        }
                    } finally { Os.close(fd) }
                }
    }

    private fun readable(channel: DatagramChannel, deadlineNs: Long) {
        Selector.open().use { selector ->
            channel.register(selector, SelectionKey.OP_READ)
            val remaining = deadlineNs - System.nanoTime()
            check(remaining > 0)
            val selected = selector.select((remaining + 999_999) / 1_000_000)
            check(selected == 1 && System.nanoTime() < deadlineNs) { "One-shot UDP readiness expired" }
        }
    }

    private fun read(duplex: LiveNativeDuplex, expected: ByteArray, current: () -> Boolean) {
        val bytes = ByteArray(expected.size)
        val end = deadline()
        var offset = 0
        repeat(256) {
            check(current() && System.nanoTime() < end) { "Synthetic TCP frame expired" }
            val count = duplex.read(bytes, offset, bytes.size - offset, end, current)
            check(count >= 0) { "Synthetic TCP frame ended early" }
            offset += count
            if (offset == bytes.size) {
                assertArrayEquals(expected, bytes)
                return
            }
        }
        error("Synthetic TCP read budget exhausted")
    }

    private fun status(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0,
            Bundle().apply { putString("stream", "$message\n") })
    }

    private fun deadline(milliseconds: Long = 5_000) =
        Math.addExact(System.nanoTime(), Math.multiplyExact(milliseconds, 1_000_000L))

    private fun <T> ready(result: LiveBindingResult<T>): T = when (result) {
        is LiveBindingResult.Ready -> result.value
        is LiveBindingResult.Unavailable -> error("Native prerequisite unavailable: ${result.reason}")
    }

    private fun unavailable(result: LiveBindingResult<*>): LiveUnavailableReason {
        check(result is LiveBindingResult.Unavailable) { "Expected fail-closed unavailability" }
        return result.reason
    }

    private data class Configuration(
        val server: Boolean, val interfaceName: String, val interfaceIndex: Int,
        val local: Long, val peer: Long, val base: Long, val prefix: Int,
        val port: Int, val nonce: String,
    ) {
        fun wire(stage: String) = "redraincast-native-test/1:$nonce:$stage".toByteArray(Charsets.US_ASCII)

        companion object {
            fun read(arguments: Bundle): Configuration {
                fun argument(name: String) = requireNotNull(arguments.getString("liveNative$name")) {
                    "Explicit liveNative$name is required"
                }.also { require(it.length in 1..128) }
                require(argument("Consent") == "SYNTHETIC_NETWORK_ONLY")
                require(argument("Idle") == "true" && argument("TrustedLan") == "true")
                val role = argument("Role").also { require(it in setOf("server", "client")) }
                val name = argument("Interface").also { require(it.matches(Regex("[A-Za-z0-9_.-]{1,32}"))) }
                val index = argument("InterfaceIndex").toInt().also { require(it > 0) }
                val local = ipv4(argument("LocalIpv4"))
                val peer = ipv4(argument("PeerIpv4"))
                val cidr = argument("PermittedCidr").split('/')
                require(cidr.size == 2)
                val base = ipv4(cidr[0])
                val prefix = cidr[1].toInt().also { require(it in 1..30) }
                val mask = mask(prefix)
                val broadcast = base or (0xffffffffL xor mask)
                require(base and mask == base && local != peer)
                require(listOf(local, peer).all { it and mask == base && it != base && it != broadcast })
                val port = argument("TcpPort").toInt().also { require(it in 49152..65535) }
                val nonce = argument("Nonce").also { require(it.matches(Regex("[0-9a-f]{32}"))) }
                return Configuration(role == "server", name, index, local, peer, base, prefix, port, nonce)
            }

            private fun ipv4(value: String): Long {
                val parts = value.split('.')
                require(parts.size == 4)
                val bytes = parts.map { part ->
                    part.toInt().also { require(it in 0..255 && it.toString() == part) }
                }
                require(bytes[0] in 1..223 && bytes[0] != 127 &&
                    !(bytes[0] == 169 && bytes[1] == 254))
                return bytes.fold(0L) { address, byte -> address shl 8 or byte.toLong() }
            }
        }
    }

    companion object {
        private fun mask(prefix: Int) = (0xffffffffL shl (32 - prefix)) and 0xffffffffL
    }
}
