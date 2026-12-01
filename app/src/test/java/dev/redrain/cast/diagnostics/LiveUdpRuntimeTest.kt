package dev.redrain.cast.diagnostics

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveUdpRuntimeTest {
    private class Handle : LiveNetworkHandle {
        override val identity = Any()
        override val id = 1L
        override fun bindUdp(socket: DatagramSocket) = error("No sockets in fixtures")
    }

    private class Probe : LiveListenerBindingProbe {
        override val handle = Any()
        var open = true
        var blocking = false
        var reuse = false
        var shared: Boolean? = false
        override fun localAddress() = 0x0a000002L
        override fun localPort() = 43210
        override fun isOpen() = open
        override fun isBlocking() = blocking
        override fun reuseAddress() = reuse
        override fun reusePort() = shared
    }

    private fun network(owned: () -> Boolean = { true }) = LiveNetworkLease.inspect(
        LiveNetworkFacts(Handle(), "if2", 2, true, false, true,
            listOf(LiveIpv4Fact(0x0a000002, 24)), setOf(0x0a000002)), 1, owned)!!

    private fun ready(probe: Probe = Probe(), network: LiveNetworkLease = network(),
                      role: LiveListenerRole = LiveListenerRole.RECEIVER_LANE,
                      expiry: Long = 100): ReadyLiveListener {
        val binding = (VerifiedListenerBinding.inspect(probe, network, 0) as LiveBindingResult.Ready<VerifiedListenerBinding>).value
        return ReadyLiveListener.fromBinding(binding, role, 1, 0, expiry)!!
    }

    @Test fun exclusiveOptionsAndNonblockingReadinessAreRequiredEvenForFixtureLeases() {
        for (probe in listOf(Probe().apply { reuse = true }, Probe().apply { shared = true },
            Probe().apply { shared = null }, Probe().apply { blocking = true }, Probe().apply { open = false })) {
            assertTrue(VerifiedListenerBinding.inspect(probe, network(), 0) is LiveBindingResult.Unavailable)
        }
    }

    @Test fun fixtureLeaseCannotAuthorizeProductionOrClaimAnyConsumer() {
        val receiver = ready()
        val sender = ready(role = LiveListenerRole.SENDER_COLLECTOR)
        assertEquals(LiveListenerRole.RECEIVER_LANE, receiver.snapshot(1)!!.role)
        assertEquals(LiveListenerRole.SENDER_COLLECTOR, sender.snapshot(1)!!.role)
        assertNull(receiver.productionSnapshot(1))
        assertNull(sender.productionSnapshot(1))
        assertNull(sender.claimConsumer(Any(), 1))
        assertNull(sender.claimConsumer(Any(), 2))
    }

    @Test fun enabledUdpFactoryRejectsModelNetworkBeforePlatformBinding() {
        val result = LiveUdpRuntime.open(network(), 0, deadlineNs = Long.MAX_VALUE)
        assertTrue(result is LiveBindingResult.Unavailable)
        val expected = if (LiveSummaryFeature.available) LiveUnavailableReason.NETWORK_UNOWNED
            else LiveUnavailableReason.DISABLED
        assertEquals(expected, (result as LiveBindingResult.Unavailable).reason)
    }

    @Test fun observedExpiryAndNetworkRevocationNeverReviveWithOlderCallbacks() {
        val expires = ready(expiry = 10)
        assertNotNull(expires.snapshot(9))
        assertNull(expires.snapshot(10))
        assertNull(expires.snapshot(9))
        var owned = true
        val revoked = ready(network = network { owned })
        owned = false
        assertNull(revoked.snapshot(5))
        owned = true
        assertNull(revoked.snapshot(4))
        val current = ready()
        assertNotNull(current.snapshot(8))
        assertNotNull(current.snapshot(7))
    }

    @Test fun packetInfoUsesActualDestinationAndNativeIndexButNetworkOrderIpv4() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val bytes = ByteArray(12)
            ByteBuffer.wrap(bytes).order(order).putInt(7)
            byteArrayOf(10, 0, 0, 2).copyInto(bytes, 4)
            byteArrayOf(10, 0, 0, 3).copyInto(bytes, 8)
            val info = LiveUdpPacketInfo.decode(bytes, order)!!
            assertEquals(7, info.interfaceIndex)
            assertEquals(0x0a000003L, info.destination)
            assertEquals(0x0a000002L, info.localAddress)
            val reply = info.outgoing(order)
            assertEquals(7, ByteBuffer.wrap(reply).order(order).int)
            assertArrayEquals(byteArrayOf(10, 0, 0, 3), reply.copyOfRange(4, 8))
            assertArrayEquals(ByteArray(4), reply.copyOfRange(8, 12))
        }
        assertNull(LiveUdpPacketInfo.decode(ByteArray(11)))
        assertNull(LiveUdpPacketInfo.decode(ByteArray(12)))
        assertNull(LiveUdpPacketInfo.decode(ByteArray(13)))
    }

    @Test fun completeFrameSealRetainsOnlyEarlierNonceAndProofIsRetiredWithAcceptedContext() {
        val gate = LiveOfferNegotiation()
        val ready = ready()
        val listener = ready.snapshot(0)!!
        val tuple = LiveTcpTuple(Any(), Any(), 0x0a000002, 27182, 0x0a000001, 50001, 1)
        val fence = LiveReceiverFence(tuple, listener.listener, 1, 1, listener.port, true, true, true)
        val context = gate.accept(tuple)!!
        val nonce = "0123456789abcdef0123456789abcdef"
        val pending = gate.register(tuple.remoteAddress, tuple.localAddress, tuple.remotePort,
            tuple.localPort, nonce, 0) { fence }!!
        assertTrue(gate.replyStart(pending, 1, fence))
        gate.sealCompleteHello(context)
        assertNull(gate.register(tuple.remoteAddress, tuple.localAddress, tuple.remotePort,
            tuple.localPort, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", 2) { fence })
        val hello = JSONObject().put("liveSummary", LiveUdpCodec.offer(nonce, "sender_clock"))
        val proof = gate.finishValidatedHello(context, hello.toString().toByteArray(), hello, true, 3, fence, ready)!!
        assertTrue(proof.matches(tuple.socket, tuple.owner, ready, 4))
        assertNull(proof.acknowledgement(4))
        assertNull(gate.finishValidatedHello(context, hello, true, 4, fence, ready))
        gate.retire(context)
        assertFalse(proof.matches(tuple.socket, tuple.owner, ready, 5))
    }

    @Test fun sealingWithoutPriorNoncePermanentlyForbidsRetroactiveRegistration() {
        val gate = LiveOfferNegotiation()
        val ready = ready()
        val snapshot = ready.snapshot(0)!!
        val tuple = LiveTcpTuple(Any(), Any(), snapshot.localAddress, 27182, 0x0a000001, 50001, 1)
        val fence = LiveReceiverFence(tuple, snapshot.listener, 1, 1, snapshot.port, true, true, true)
        val context = gate.accept(tuple)!!
        gate.sealCompleteHello(context)
        val nonce = "0123456789abcdef0123456789abcdef"
        assertNull(gate.register(tuple.remoteAddress, tuple.localAddress, tuple.remotePort,
            tuple.localPort, nonce, 1) { fence })
        assertNull(gate.finishValidatedHello(context, JSONObject().put("liveSummary", LiveUdpCodec.offer(nonce, "sender_clock")),
            true, 2, fence, ready))
    }
}
